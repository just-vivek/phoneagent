// Copyright 2026 Vivek
// SPDX-License-Identifier: Apache-2.0

package io.github.justvivek.phoneagent

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class BridgeState { STOPPED, STARTING, READY, ERROR }
enum class Approval { NONE, WAITING, ALLOWED, DENIED }

sealed class ChatItem {
    abstract val key: String
}

/**
 * A file attached to a sent message. [uri] points at the original on the phone
 * (for previews), [thumb] at a small JPEG the app keeps for images.
 */
data class AttachmentRef(
    val name: String,
    val size: Long,
    val uri: String? = null,
    val thumb: String? = null,
    val mime: String? = null,
) {
    val isImage get() = mime?.startsWith("image/") == true
}

class UserItem(
    override val key: String,
    val text: String,
    val attachments: List<AttachmentRef> = emptyList(),
) : ChatItem()

/** A file picked but not sent yet. */
class PendingAttachment(val uri: android.net.Uri, val name: String, val size: Long, val mime: String?) {
    var thumb by mutableStateOf<String?>(null)
    val isImage get() = mime?.startsWith("image/") == true
}

/**
 * Decodes an image scaled so its longest side is at most [maxSide] pixels.
 * ImageDecoder also applies the photo's rotation, so pictures aren't sideways.
 */
fun decodeScaled(resolver: android.content.ContentResolver, uri: android.net.Uri, maxSide: Int): android.graphics.Bitmap? =
    runCatching {
        android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(resolver, uri)) { dec, info, _ ->
            val w = info.size.width
            val h = info.size.height
            val scale = maxSide.toFloat() / maxOf(w, h)
            if (scale < 1f) dec.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
            dec.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }.getOrNull()

class AssistantItem(override val key: String) : ChatItem() {
    var text by mutableStateOf("")
}

class ToolItem(
    override val key: String,
    val toolId: String?,
    val name: String,
    val summary: String,
) : ChatItem() {
    var permissionId by mutableStateOf<String?>(null)
    var approval by mutableStateOf(Approval.NONE)
    var result by mutableStateOf<String?>(null)
    var isError by mutableStateOf(false)
}

class NoteItem(override val key: String, val text: String, val isError: Boolean) : ChatItem()

const val MAX_ATTACHMENT = 100L * 1024 * 1024

enum class ThemeMode(val label: String) { SYSTEM("System"), LIGHT("Light"), DARK("Dark") }

/** A model Claude Code offers; [value] is what's passed to Claude Code's --model. */
data class ModelOption(val value: String, val name: String, val description: String)

class AgentViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = app.getSharedPreferences("agent", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val store = ConversationStore(app)

    var state by mutableStateOf(BridgeState.STOPPED)
        private set
    var statusText by mutableStateOf("Tap Start to launch Claude Code in Termux.")
        private set
    var busy by mutableStateOf(false)
        private set
    var model by mutableStateOf(prefs.getString("modelName", null))
        private set
    var adbDevices by mutableStateOf<List<String>>(emptyList())
        private set
    var adbMessage by mutableStateOf<String?>(null)
        private set
    var adbChecking by mutableStateOf(false)
        private set

    /** The bridge reached Wireless debugging but its ADB key isn't paired yet. */
    var adbNeedsPairing by mutableStateOf(false)
        private set

    /** Pairing is under way (waiting for the code from the notification). */
    var pairing by mutableStateOf(false)
        private set
    var pairingStatus by mutableStateOf<String?>(null)
        private set
    /** Port of the open "pair with code" screen, once found on the network. */
    var pairingPort by mutableStateOf<Int?>(null)
        private set

    /** The open conversation. */
    val items = mutableStateListOf<ChatItem>()

    /** Files picked for the next message, and upload progress text while sending. */
    val pendingAttachments = mutableStateListOf<PendingAttachment>()
    var uploadStatus by mutableStateOf<String?>(null)
        private set

    /** Saved conversations, newest first, for the history panel. */
    val conversations = mutableStateListOf<ConversationMeta>()

    var themeMode by mutableStateOf(
        runCatching { ThemeMode.valueOf(prefs.getString("theme", "SYSTEM")!!) }.getOrDefault(ThemeMode.SYSTEM)
    )
        private set

    fun chooseTheme(mode: ThemeMode) {
        themeMode = mode
        prefs.edit { putString("theme", mode.name) }
    }

    /** Chosen model (null = the plan's default) and the models Claude Code offers. */
    var modelChoice by mutableStateOf(prefs.getString("model", null))
        private set
    val modelOptions = mutableStateListOf<ModelOption>()
    var modelsLoading by mutableStateOf(false)
        private set
    var modelsFromClaude by mutableStateOf(false)
        private set
    var modelsError by mutableStateOf<String?>(null)
        private set

    var currentId by mutableStateOf("")
        private set
    private var sessionId: String? = null      // Claude Code session of the open conversation
    private var customTitle: String? = null    // set when the user renames the chat
    private var created = 0L
    private var dirty = false

    private var client: BridgeClient? = null
    private var eventsJob: Job? = null
    private var lastSeq = prefs.getLong("lastSeq", 0L)
    private var currentAssistant: AssistantItem? = null
    private var keyCounter = 0

    /** True while the open chat is temporary: never saved, wiped when it's closed. */
    var temporary by mutableStateOf(false)
        private set

    init {
        conversations.addAll(store.list())
        // A temporary chat left open when the app was killed: its local files go now,
        // its files in Debian when the bridge is next reachable (see onConnected).
        java.io.File(app.filesDir, "temp").deleteRecursively()
        val saved = prefs.getString("current", null)
        if (saved == null || !loadConversation(saved)) beginNewConversation()

        // If the bridge is still running from earlier, reattach to it.
        prefs.getString("token", null)?.let { token ->
            val c = BridgeClient(token)
            viewModelScope.launch(Dispatchers.IO) {
                val alive = runCatching { c.get("/health", 5_000).first == 200 }.getOrDefault(false)
                if (alive) withContext(Dispatchers.Main) { onConnected(c) }
            }
        }
    }

    override fun onCleared() {
        persist()
        AdbPairing.onCode = null
        AdbPairing.onStatus = null
        adbWatch?.stop()
        super.onCleared()
    }

    // ------------------------------------------------------------------ bridge lifecycle

    fun start() {
        if (state == BridgeState.STARTING || state == BridgeState.READY) return
        val ctx = getApplication<Application>()
        if (!Termux.isInstalled(ctx)) {
            fail("Termux isn't installed. Install it from F-Droid first.")
            return
        }
        val oldToken = prefs.getString("token", null)
        val token = UUID.randomUUID().toString().replace("-", "")
        prefs.edit { putString("token", token) }
        lastSeq = 0 // a new bridge numbers its events from 1
        state = BridgeState.STARTING
        statusText = "Starting Debian and Claude Code… (about 10–20 s)"
        val c = BridgeClient(token)
        viewModelScope.launch(Dispatchers.IO) {
            // A bridge left over from an earlier start would keep the port busy.
            if (oldToken != null) {
                val stopped = runCatching { BridgeClient(oldToken).post("/shutdown", readTimeoutMs = 3_000) }.isSuccess
                if (stopped) delay(2_000)
            }
            val launched = withContext(Dispatchers.Main) {
                try {
                    Termux.startBridge(ctx, token)
                    true
                } catch (e: Exception) {
                    fail("Couldn't reach Termux: ${e.message}")
                    false
                }
            }
            if (!launched) return@launch
            val deadline = System.currentTimeMillis() + 90_000
            var ok = false
            while (isActive && System.currentTimeMillis() < deadline) {
                ok = runCatching { c.get("/health", 15_000).first == 200 }.getOrDefault(false)
                if (ok) break
                delay(1_500)
            }
            withContext(Dispatchers.Main) {
                if (ok) onConnected(c)
                else fail(
                    "The bridge didn't answer. Check that Termux is allowed to run in the " +
                        "background (Settings → Apps → Termux → Battery), open Termux once, then try again."
                )
            }
        }
    }

    /** Stops Claude Code and the bridge, then exits Termux completely. */
    fun stop() {
        val c = client
        persist()
        if (temporary) {
            closeTemporary(flush = false) // wiped by the bridge below, before it shuts down
            beginNewConversation()
        }
        disconnect()
        state = BridgeState.STOPPED
        statusText = "Stopped, and Termux closed. Tap Start to launch again."
        prefs.edit { remove("token") }
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            if (c != null) {
                forgetTemps(c)
                runCatching { c.post("/shutdown", readTimeoutMs = 3_000) }
                delay(1_500) // let the bridge and Debian wind down first
            }
            withContext(Dispatchers.Main) { runCatching { Termux.stopTermux(ctx) } }
        }
    }

    fun fail(message: String) {
        disconnect()
        state = BridgeState.ERROR
        statusText = message
    }

    private fun disconnect() {
        client = null
        eventsJob?.cancel()
        eventsJob = null
        busy = false
        currentAssistant = null
    }

    /** Version of the bridge bundled in this app (from bridge.py's VERSION line). */
    private val bundledBridgeVersion: Int = runCatching {
        app.assets.open("bridge.py").bufferedReader().use { r ->
            Regex("^VERSION = (\\d+)", RegexOption.MULTILINE).find(r.readText())!!.groupValues[1].toInt()
        }
    }.getOrDefault(0)

    private fun onConnected(c: BridgeClient) {
        client = c
        state = BridgeState.READY
        statusText = "Ready"
        startEvents(c)
        watchWirelessDebugging()
        viewModelScope.launch {
            // mDNS usually answers within a few hundred ms; with its port the bridge connects at once.
            repeat(15) { if (adbHint == null) delay(100) }
            if (client === c && adbDevices.isEmpty() && !adbChecking) connectAdb(null)
        }
        // Fetch the model list in the background (while Claude is idle) so the picker opens instantly.
        viewModelScope.launch {
            delay(20_000)
            if (client === c && !busy && modelOptions.isEmpty()) loadModels(refresh = false)
        }
        // Finish wiping temporary chats that couldn't be cleaned up earlier.
        flushTempForgets(c)
        // After an app update the bridge from before may still be running: replace it.
        viewModelScope.launch(Dispatchers.IO) {
            val health = runCatching { c.get("/health").second }.getOrNull() ?: return@launch
            val running = health.optInt("version", 0)
            if (running < bundledBridgeVersion && !health.optBoolean("busy")) {
                withContext(Dispatchers.Main) {
                    if (client === c && !busy) {
                        disconnect()
                        state = BridgeState.STOPPED
                        start()
                        statusText = "PhoneAgent was updated. Restarting the bridge… (about 10–20 s)"
                    }
                }
            }
        }
        // A freshly started bridge doesn't know the model chosen earlier.
        modelChoice?.let { m ->
            viewModelScope.launch(Dispatchers.IO) { runCatching { c.post("/model", JSONObject().put("model", m)) } }
        }
    }

    // ------------------------------------------------------------------ models

    /** Asks the bridge which models Claude Code offers (slow the first time, then cached). */
    fun loadModels(refresh: Boolean) {
        val c = client ?: return
        if (modelsLoading) return
        if (modelOptions.isNotEmpty() && !refresh) return
        modelsLoading = true
        modelsError = null
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching { c.get("/models" + if (refresh) "?refresh=1" else "", 120_000) }.getOrNull()
            withContext(Dispatchers.Main) {
                modelsLoading = false
                if (result?.first == 404) {
                    modelsError = "The bridge running in Termux is an older version. Tap Stop, then Start, to load the new one."
                    return@withContext
                }
                val reply = result?.second
                val arr = reply?.optJSONArray("models") ?: run {
                    modelsError = "Couldn't get the model list. Tap Refresh to try again."
                    return@withContext
                }
                modelsFromClaude = reply.optString("source") == "claude-code"
                modelOptions.clear()
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val value = m.optString("value").ifBlank { continue }
                    modelOptions.add(ModelOption(value, m.optString("displayName").ifBlank { value }, m.optString("description")))
                }
            }
        }
    }

    /** Switches model; it takes effect from the next message, in the same conversation. */
    fun chooseModel(option: ModelOption) {
        val c = client ?: return
        if (busy) return
        val value = option.value.takeUnless { it == "default" }
        viewModelScope.launch(Dispatchers.IO) {
            val (code, reply) = runCatching { c.post("/model", JSONObject().put("model", value ?: JSONObject.NULL)) }
                .getOrElse { 0 to JSONObject().put("error", it.message ?: "Couldn't reach the bridge.") }
            withContext(Dispatchers.Main) {
                if (code == 200) {
                    modelChoice = value
                    model = option.name // shown right away; Claude reports the exact model after the next message
                    prefs.edit {
                        putString("model", value)
                        putString("modelName", if (value == null) null else option.name)
                    }
                    note("Model: ${option.name}. Used from your next message.", false)
                    persist() // keep the note even if the app is closed before the next message
                } else {
                    note(reply.optString("error", "Couldn't switch models."), true)
                }
            }
        }
    }

    private fun startEvents(c: BridgeClient) {
        eventsJob?.cancel()
        eventsJob = viewModelScope.launch(Dispatchers.IO) {
            // Conversations are saved on the phone, so after a bridge restart there is
            // nothing to replay: just continue from the bridge's current position.
            val bridgeSeq = runCatching { c.get("/health").second.optLong("seq") }.getOrDefault(0L)
            withContext(Dispatchers.Main) { if (bridgeSeq < lastSeq) lastSeq = bridgeSeq }
            var streamed = lastSeq
            while (isActive && client === c) {
                try {
                    c.streamEvents(streamed, { !isActive || client !== c }) { ev ->
                        val s = ev.optLong("seq", -1)
                        if (s > 0) streamed = s
                        main.post { handle(ev) }
                    }
                } catch (e: Exception) {
                    // Connection dropped (app in background, bridge busy...): check and reconnect.
                }
                if (!isActive || client !== c) break
                val alive = runCatching { c.get("/health", 10_000).first == 200 }.getOrDefault(false)
                if (!alive) {
                    withContext(Dispatchers.Main) {
                        if (client === c) fail("Lost the connection to the bridge. Tap Start to launch it again.")
                    }
                    break
                }
                delay(1_000)
            }
        }
    }

    // ------------------------------------------------------------------ chat actions

    fun addAttachments(uris: List<android.net.Uri>) {
        val resolver = getApplication<Application>().contentResolver
        for (uri in uris) {
            // Keep read access to the original so it can be previewed later.
            runCatching { resolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            var name = "file"
            var size = -1L
            runCatching {
                resolver.query(uri, null, null, null, null)?.use { cur ->
                    if (cur.moveToFirst()) {
                        val ni = cur.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        val si = cur.getColumnIndex(android.provider.OpenableColumns.SIZE)
                        if (ni >= 0) name = cur.getString(ni) ?: name
                        if (si >= 0 && !cur.isNull(si)) size = cur.getLong(si)
                    }
                }
            }
            if (size > MAX_ATTACHMENT) {
                note("$name is larger than 100 MB, so it can't be attached.", true)
                continue
            }
            addPending(uri, name, size, resolver.getType(uri))
        }
    }

    private fun addPending(uri: android.net.Uri, name: String, size: Long, mime: String?) {
        if (pendingAttachments.any { it.uri == uri }) return
        val p = PendingAttachment(uri, name, size, mime)
        pendingAttachments.add(p)
        if (p.isImage) {
            val dir = localFilesDir("thumbs")
            viewModelScope.launch(Dispatchers.IO) {
                val path = makeThumb(uri, dir)
                withContext(Dispatchers.Main) { p.thumb = path }
            }
        }
    }

    /**
     * Adds images or files copied to the clipboard. Each is copied into the app's
     * cache straight away, because the permission to read a copied item is temporary.
     */
    fun pasteFromClipboard() {
        val app = getApplication<Application>()
        val clip = app.getSystemService(android.content.ClipboardManager::class.java)?.primaryClip
        val uris = (0 until (clip?.itemCount ?: 0)).mapNotNull { clip!!.getItemAt(it).uri }
        if (uris.isEmpty()) {
            android.widget.Toast.makeText(app, "There's no image or file on the clipboard.", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        addPastedUris(uris)
    }

    /**
     * Adds content pasted or inserted by the keyboard. The permission to read it is
     * temporary, so each item is copied into the app's cache straight away.
     */
    fun addPastedUris(uris: List<android.net.Uri>) {
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val resolver = app.contentResolver
            for (src in uris) {
                val mime = runCatching { resolver.getType(src) }.getOrNull()
                var name = runCatching {
                    resolver.query(src, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    }
                }.getOrNull()
                if (name.isNullOrBlank()) {
                    val ext = mime?.let { android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(it) } ?: "bin"
                    name = "pasted-${System.currentTimeMillis() % 100000}.$ext"
                }
                val dir = withContext(Dispatchers.Main) { localFilesDir("pasted") }
                val copy = java.io.File(dir, "${UUID.randomUUID()}-$name")
                val ok = runCatching {
                    resolver.openInputStream(src)!!.use { input -> copy.outputStream().use { input.copyTo(it) } }
                }.isSuccess && copy.length() > 0
                withContext(Dispatchers.Main) {
                    when {
                        !ok -> android.widget.Toast.makeText(app, "Couldn't read the copied item.", android.widget.Toast.LENGTH_SHORT).show()
                        copy.length() > MAX_ATTACHMENT -> {
                            copy.delete()
                            note("$name is larger than 100 MB, so it can't be attached.", true)
                        }
                        else -> addPending(android.net.Uri.fromFile(copy), name!!, copy.length(), mime)
                    }
                }
            }
        }
    }

    /** Saves a small JPEG of an image (~30–50 KB) for thumbnails in the chat. */
    private fun makeThumb(uri: android.net.Uri, dir: java.io.File): String? {
        val app = getApplication<Application>()
        val bmp = decodeScaled(app.contentResolver, uri, 384) ?: return null
        return runCatching {
            dir.mkdirs()
            val f = java.io.File(dir, UUID.randomUUID().toString() + ".jpg")
            f.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it) }
            f.absolutePath
        }.getOrNull()
    }

    fun removeAttachment(a: PendingAttachment) {
        pendingAttachments.remove(a)
    }

    fun send(text: String) {
        val c = client ?: return
        val files = pendingAttachments.toList()
        if (text.isBlank() && files.isEmpty()) return
        busy = true
        val conv = currentId
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            // Upload attachments first: copy each into the app's cache (to know its exact
            // size), stream it to the bridge, then delete the cache copy.
            val uploaded = JSONArray()
            for ((i, a) in files.withIndex()) {
                withContext(Dispatchers.Main) { uploadStatus = "Uploading ${i + 1} of ${files.size}: ${a.name}" }
                val tmp = java.io.File(ctx.cacheDir, "upload-${System.nanoTime()}")
                val result = runCatching {
                    ctx.contentResolver.openInputStream(a.uri)!!.use { input ->
                        tmp.outputStream().use { input.copyTo(it, 256 * 1024) }
                    }
                    if (tmp.length() > MAX_ATTACHMENT) error("larger than 100 MB")
                    c.upload(conv, a.name, tmp)
                }
                tmp.delete()
                val (code, reply) = result.getOrElse { 0 to JSONObject().put("error", it.message ?: "upload failed") }
                if (code != 200) {
                    withContext(Dispatchers.Main) {
                        uploadStatus = null
                        busy = false
                        note("Couldn't attach ${a.name}: ${reply.optString("error", "upload failed")}", true)
                        persist()
                    }
                    return@launch
                }
                uploaded.put(JSONObject().put("path", reply.getString("path"))
                    .put("name", reply.optString("name", a.name)).put("size", reply.optLong("size"))
                    .put("uri", a.uri.toString())
                    .put("thumb", a.thumb ?: JSONObject.NULL)
                    .put("mime", a.mime ?: JSONObject.NULL))
            }
            withContext(Dispatchers.Main) {
                uploadStatus = null
                pendingAttachments.removeAll(files)
            }
            // The bridge resumes this conversation's Claude session (or starts a fresh one).
            val body = JSONObject().put("text", text).put("session_id", sessionId ?: JSONObject.NULL)
                .put("temporary", temporary)
                .put("attachments", uploaded)
            val (code, reply) = runCatching { c.post("/send", body) }
                .getOrElse { 0 to JSONObject().put("error", it.message ?: "Couldn't reach the bridge.") }
            if (code != 200) withContext(Dispatchers.Main) {
                busy = false
                note(reply.optString("error", "Couldn't send the message."), true)
            }
        }
    }

    fun answer(item: ToolItem, allow: Boolean) {
        val c = client ?: return
        val id = item.permissionId ?: return
        item.approval = if (allow) Approval.ALLOWED else Approval.DENIED
        dirty = true
        persist()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { c.post("/permission", JSONObject().put("id", id).put("allow", allow)) }
        }
    }

    fun cancel() {
        val c = client ?: return
        viewModelScope.launch(Dispatchers.IO) { runCatching { c.post("/cancel") } }
    }

    /** Wireless debugging's connect port, as announced on the network (mDNS). */
    private var adbHint: Int? = null
    private var adbWatch: AdbMdns? = null

    /** Like Shizuku: Android announces Wireless debugging's port over mDNS within about a
     *  second, and again whenever it changes. Connect whenever it (re)appears. */
    private fun watchWirelessDebugging() {
        if (adbWatch != null) return
        adbWatch = AdbMdns(getApplication(), AdbMdns.CONNECT, onLost = { adbHint = null }) { port ->
            adbHint = port
            if (state == BridgeState.READY && adbDevices.isEmpty() && !adbChecking && !pairing) connectAdb(null)
        }.also { it.start() }
    }

    fun connectAdb(port: String?) {
        val c = client ?: return
        adbChecking = true
        val body = JSONObject()
        port?.trim()?.toIntOrNull()?.let { body.put("port", it) }
        val hint = adbHint
        hint?.let { body.put("hint", it) }
        viewModelScope.launch(Dispatchers.IO) {
            val reply = runCatching { c.post("/adb", body, 90_000).second }.getOrNull()
            withContext(Dispatchers.Main) {
                adbChecking = false
                if (reply == null) {
                    adbMessage = "Couldn't ask the bridge about ADB."
                    return@withContext
                }
                val list = reply.optJSONArray("devices")
                adbDevices = (0 until (list?.length() ?: 0)).map { list!!.getString(it) }
                adbMessage = reply.optString("message").ifBlank { null }
                adbNeedsPairing = adbDevices.isEmpty() && reply.optBoolean("pair")
                // The port showed up (or changed) while this was running: try it.
                if (adbDevices.isEmpty() && adbHint != null && adbHint != hint && port == null) connectAdb(null)
            }
        }
    }

    /** Starts pairing: watches for the pairing screen and puts a code box in a notification. */
    fun startPairing() {
        val ctx = getApplication<Application>()
        AdbPairing.onCode = { port, code, connectPort ->
            pairAdb(port.toString(), code, connectPort ?: adbHint, viaNotification = true)
        }
        AdbPairing.onStatus = { text, waiting ->
            pairing = waiting
            pairingStatus = text.ifBlank { null }
            pairingPort = AdbPairing.pairingPort
        }
        pairing = true
        pairingPort = null
        AdbPairing.start(ctx)
        AdbPairing.openWirelessDebugging(ctx)
    }

    fun cancelPairing() {
        AdbPairing.cancel(getApplication())
        pairing = false
        pairingStatus = null
        pairingPort = null
    }

    /** Pairs through the bridge, with a port and code typed in the app or the notification. */
    fun pairAdb(port: String, code: String, connectPort: Int? = null, viaNotification: Boolean = false) {
        val ctx = getApplication<Application>()
        val c = client
        if (c == null) {
            if (viaNotification) AdbPairing.finished(ctx, false, "PhoneAgent isn't connected to the bridge. Tap Start first.")
            return
        }
        adbChecking = true
        val body = JSONObject().put("port", port.trim()).put("code", code.trim())
        (connectPort ?: adbHint)?.let { body.put("connect_port", it) }
        viewModelScope.launch(Dispatchers.IO) {
            val reply = runCatching { c.post("/adb/pair", body, 120_000).second }.getOrNull()
            withContext(Dispatchers.Main) {
                adbChecking = false
                val ok = reply?.optBoolean("ok") == true
                val message = reply?.optString("message")?.ifBlank { null }
                    ?: "Couldn't ask the bridge to pair."
                if (reply != null) {
                    val list = reply.optJSONArray("devices")
                    adbDevices = (0 until (list?.length() ?: 0)).map { list!!.getString(it) }
                }
                adbMessage = message
                if (ok) adbNeedsPairing = false
                if (viaNotification || AdbPairing.active) AdbPairing.finished(ctx, ok, message)
            }
        }
    }

    // ------------------------------------------------------------------ history

    /** Starts an empty conversation; the bridge switches to a fresh session on the next message. */
    fun newChat() {
        if (busy) return
        persist()
        if (temporary) closeTemporary()
        beginNewConversation()
    }

    /** Reopens a saved conversation; sending a message continues its Claude session. */
    fun openConversation(id: String) {
        if (busy || id == currentId) return
        persist()
        if (temporary) closeTemporary()
        loadConversation(id)
    }

    /** Opens a fresh temporary chat, or closes the current one (wiping it). */
    fun toggleTemporary() {
        if (busy) return
        if (temporary) {
            closeTemporary()
            beginNewConversation()
            return
        }
        persist()
        beginNewConversation()
        temporary = true
        recordTemp(currentId, null)
    }

    /**
     * Keeps the open temporary chat as a normal one: its thumbnails and pasted copies
     * move out of the folder that gets wiped, and it's saved to the chat list.
     */
    fun saveTemporary() {
        if (!temporary || busy) return
        val app = getApplication<Application>()
        val from = java.io.File(app.filesDir, "temp/$currentId")
        val to = java.io.File(app.filesDir, "kept/$currentId")
        if (from.exists()) {
            to.parentFile?.mkdirs()
            from.renameTo(to)
        }
        val a = from.absolutePath
        val b = to.absolutePath
        fun fix(s: String?) = s?.replace(a, b)
        for (i in items.indices) {
            val it = items[i]
            if (it is UserItem && it.attachments.isNotEmpty()) {
                items[i] = UserItem(it.key, it.text, it.attachments.map { r -> r.copy(uri = fix(r.uri), thumb = fix(r.thumb)) })
            }
        }
        val pending = pendingAttachments.map { p ->
            PendingAttachment(android.net.Uri.parse(fix(p.uri.toString())), p.name, p.size, p.mime).also { it.thumb = fix(p.thumb) }
        }
        pendingAttachments.clear()
        pendingAttachments.addAll(pending)
        temporary = false
        forgetTempRecord(currentId)
        dirty = true
        persist()
        note("Chat saved. It's now in your chats.", false)
        persist()
    }

    /** Deletes the open temporary chat right away and starts a new chat. */
    fun discardTemporary() {
        if (!temporary || busy) return
        closeTemporary()
        beginNewConversation()
    }

    private fun forgetTempRecord(id: String) {
        val left = tempRecords()
        val out = JSONArray()
        for (j in 0 until left.length()) if (left.getJSONObject(j).optString("id") != id) out.put(left.getJSONObject(j))
        prefs.edit { putString("tempPending", out.toString()) }
    }

    /** Wipes the open temporary chat: screen, local thumbnails/copies, and (via the bridge)
     *  its attachments in Debian and Claude Code's transcript. */
    private fun closeTemporary(flush: Boolean = true) {
        val id = currentId
        java.io.File(getApplication<Application>().filesDir, "temp/$id").deleteRecursively()
        pendingAttachments.clear()
        items.clear()
        temporary = false
        if (flush) client?.let { flushTempForgets(it) }
    }

    private fun tempRecords(): JSONArray =
        runCatching { JSONArray(prefs.getString("tempPending", "[]")) }.getOrDefault(JSONArray())

    /** Remembers a temporary chat until it has been wiped, even across app restarts. */
    private fun recordTemp(id: String, session: String?) {
        val arr = tempRecords()
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optString("id") != id) out.put(o)
        }
        out.put(JSONObject().put("id", id).put("session", session ?: JSONObject.NULL))
        prefs.edit { putString("tempPending", out.toString()) }
    }

    /** Asks the bridge to wipe every recorded temporary chat except the one still open. */
    private fun flushTempForgets(c: BridgeClient) {
        viewModelScope.launch(Dispatchers.IO) { forgetTemps(c) }
    }

    private suspend fun forgetTemps(c: BridgeClient) {
        val open = withContext(Dispatchers.Main) { if (temporary) currentId else null }
        val arr = withContext(Dispatchers.Main) { tempRecords() }
        run {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.optString("id")
                if (id == open) continue
                val body = JSONObject().put("conversation", id)
                    .put("session_id", if (o.isNull("session")) JSONObject.NULL else o.optString("session"))
                val ok = runCatching { c.post("/forget", body).first == 200 }.getOrDefault(false)
                if (ok) withContext(Dispatchers.Main) {
                    val left = tempRecords()
                    val out = JSONArray()
                    for (j in 0 until left.length()) if (left.getJSONObject(j).optString("id") != id) out.put(left.getJSONObject(j))
                    prefs.edit { putString("tempPending", out.toString()) }
                }
            }
        }
    }

    /** Where thumbnails and pasted copies go: a per-chat folder for temporary chats. */
    private fun localFilesDir(kind: String): java.io.File {
        val app = getApplication<Application>()
        return (if (temporary) java.io.File(app.filesDir, "temp/$currentId/$kind")
        else if (kind == "pasted") java.io.File(app.cacheDir, "pasted")
        else java.io.File(app.filesDir, kind)).apply { mkdirs() }
    }

    /** Gives a chat its own name; it is kept even as the conversation continues. */
    fun renameConversation(id: String, title: String) {
        val name = title.trim().take(60)
        if (name.isEmpty()) return
        if (id == currentId) {
            customTitle = name
            dirty = true
            persist()
            return
        }
        val o = store.load(id) ?: return
        o.put("title", name).put("titleCustom", true)
        runCatching { store.save(o) }
        val i = conversations.indexOfFirst { it.id == id }
        if (i >= 0) conversations[i] = conversations[i].copy(title = name)
    }

    fun deleteConversation(id: String) {
        if (busy && id == currentId) return
        val session = if (id == currentId) sessionId else store.load(id)?.str("session")
        deleteLocalFiles(id)
        // Its attachments and Claude Code's record of it live in Debian; remove those too
        // (if the bridge is running).
        client?.let { c ->
            viewModelScope.launch(Dispatchers.IO) {
                val body = JSONObject().put("conversation", id)
                session?.let { body.put("session_id", it) }
                runCatching { c.post("/forget", body) }
            }
        }
        conversations.removeAll { it.id == id }
        if (id == currentId) beginNewConversation()
    }

    /** Deletes what the app itself keeps for a chat: thumbnails, saved files and the chat. */
    private fun deleteLocalFiles(id: String) {
        store.load(id)?.optJSONArray("items")?.let { arr ->
            for (i in 0 until arr.length()) {
                attachmentsFrom(arr.optJSONObject(i)?.optJSONArray("attachments"))
                    .forEach { a -> a.thumb?.let { java.io.File(it).delete() } }
            }
        }
        // Files kept from a temporary chat that was saved.
        java.io.File(getApplication<Application>().filesDir, "kept/$id").deleteRecursively()
        store.delete(id)
    }

    /**
     * Deletes every chat from the app (used by Remove setup). What Debian keeps for
     * them is removed separately, by setup.sh's "forget-chats" step.
     */
    fun deleteAllChats() {
        if (temporary) closeTemporary(flush = false)
        conversations.map { it.id }.forEach(::deleteLocalFiles)
        conversations.clear()
        val app = getApplication<Application>()
        listOf("thumbs", "kept", "temp").forEach { java.io.File(app.filesDir, it).deleteRecursively() }
        java.io.File(app.cacheDir, "pasted").deleteRecursively()
        prefs.edit { remove("tempPending") }
        beginNewConversation()
    }

    /**
     * Stops the bridge but leaves Termux running (Remove setup still needs Termux).
     * Temporary chats are wiped first, as on Stop.
     */
    suspend fun shutdownBridge() {
        // A bridge may still be running even if the app lost touch with it (e.g. after an error).
        val c = client ?: prefs.getString("token", null)?.let { BridgeClient(it) }
        withContext(Dispatchers.Main) {
            persist()
            if (temporary) {
                closeTemporary(flush = false)
                beginNewConversation()
            }
            disconnect()
            state = BridgeState.STOPPED
            statusText = "Tap Start to launch Claude Code in Termux."
            prefs.edit { remove("token") }
        }
        if (c != null) withContext(Dispatchers.IO) {
            forgetTemps(c)
            val stopped = runCatching { c.post("/shutdown", readTimeoutMs = 3_000) }.isSuccess
            if (stopped) delay(2_000) // let the bridge and Debian wind down
        }
    }

    private fun beginNewConversation() {
        currentId = UUID.randomUUID().toString()
        created = System.currentTimeMillis()
        sessionId = null
        customTitle = null
        items.clear()
        currentAssistant = null
        dirty = false
        prefs.edit { putString("current", currentId) }
    }

    private fun loadConversation(id: String): Boolean {
        val o = store.load(id) ?: return false
        currentId = id
        created = o.optLong("created", System.currentTimeMillis())
        sessionId = o.str("session")
        customTitle = if (o.optBoolean("titleCustom")) o.optString("title") else null
        items.clear()
        val arr = o.optJSONArray("items") ?: JSONArray()
        for (i in 0 until arr.length()) itemFromJson(arr.getJSONObject(i))?.let { items.add(it) }
        currentAssistant = null
        dirty = false
        prefs.edit { putString("current", currentId) }
        return true
    }

    /** Saves the open conversation (if it has anything new) and the event position. */
    private fun persist() {
        prefs.edit { putLong("lastSeq", lastSeq) }
        if (temporary) return // temporary chats are never saved
        if (!dirty) return
        val firstUser = items.firstOrNull { it is UserItem } as UserItem? ?: return
        dirty = false
        val now = System.currentTimeMillis()
        val title = customTitle ?: firstUser.text.lineSequence().first().trim().take(60).ifBlank { "Chat" }
        val preview = previewText((items.lastOrNull { it is AssistantItem } as AssistantItem?)?.text.orEmpty())
        val json = JSONObject()
            .put("id", currentId)
            .put("title", title)
            .put("titleCustom", customTitle != null)
            .put("preview", preview)
            .put("session", sessionId ?: JSONObject.NULL)
            .put("created", created)
            .put("updated", now)
            .put("items", JSONArray().apply { items.forEach { put(itemToJson(it)) } })
        runCatching { store.save(json) }
        conversations.removeAll { it.id == currentId }
        conversations.add(0, ConversationMeta(currentId, title, now, preview))
    }

    private fun itemToJson(item: ChatItem): JSONObject = when (item) {
        is UserItem -> JSONObject().put("t", "user").put("text", item.text).put(
            "attachments",
            JSONArray().apply {
                item.attachments.forEach {
                    put(JSONObject().put("name", it.name).put("size", it.size)
                        .put("uri", it.uri ?: JSONObject.NULL)
                        .put("thumb", it.thumb ?: JSONObject.NULL)
                        .put("mime", it.mime ?: JSONObject.NULL))
                }
            },
        )
        is AssistantItem -> JSONObject().put("t", "assistant").put("text", item.text)
        is ToolItem -> JSONObject().put("t", "tool")
            .put("id", item.toolId ?: JSONObject.NULL)
            .put("name", item.name)
            .put("summary", item.summary)
            .put("approval", item.approval.name)
            .put("permissionId", item.permissionId ?: JSONObject.NULL)
            .put("result", item.result ?: JSONObject.NULL)
            .put("isError", item.isError)
        is NoteItem -> JSONObject().put("t", "note").put("text", item.text).put("isError", item.isError)
    }

    private fun itemFromJson(o: JSONObject): ChatItem? = when (o.optString("t")) {
        "user" -> UserItem(nextKey(), o.optString("text"), attachmentsFrom(o.optJSONArray("attachments")))
        "assistant" -> AssistantItem(nextKey()).also { it.text = o.optString("text") }
        "tool" -> ToolItem(nextKey(), o.str("id"), o.optString("name"), o.optString("summary")).also {
            it.approval = runCatching { Approval.valueOf(o.optString("approval")) }.getOrDefault(Approval.NONE)
            it.permissionId = o.str("permissionId")
            it.result = o.str("result")
            it.isError = o.optBoolean("isError")
        }
        "note" -> NoteItem(nextKey(), o.optString("text"), o.optBoolean("isError"))
        else -> null
    }

    private fun JSONObject.str(key: String): String? = if (isNull(key)) null else optString(key)

    private fun attachmentsFrom(arr: JSONArray?): List<AttachmentRef> =
        (0 until (arr?.length() ?: 0)).mapNotNull { i ->
            arr!!.optJSONObject(i)?.let {
                AttachmentRef(it.optString("name", "file"), it.optLong("size"),
                    it.str("uri"), it.str("thumb"), it.str("mime"))
            }
        }

    // ------------------------------------------------------------------ events

    private fun handle(ev: JSONObject) {
        val seq = ev.optLong("seq", -1)
        if (seq > 0) {
            if (seq <= lastSeq) return
            lastSeq = seq
        }
        val type = ev.optString("type")
        when (type) {
            "session" -> {
                sessionId = ev.optString("session_id").ifBlank { null }
                if (temporary) recordTemp(currentId, sessionId) // so its transcript gets wiped too
                model = ev.optString("model").ifBlank { null }
            }
            "user" -> {
                currentAssistant = null
                items.add(UserItem(nextKey(), ev.optString("text"), attachmentsFrom(ev.optJSONArray("attachments"))))
                busy = true
            }
            "delta" -> {
                val a = currentAssistant ?: AssistantItem(nextKey()).also {
                    currentAssistant = it
                    items.add(it)
                }
                a.text += ev.optString("text")
            }
            "tool" -> {
                currentAssistant = null
                val name = ev.optString("name")
                val input = ev.optJSONObject("input") ?: JSONObject()
                items.add(ToolItem(nextKey(), ev.optString("id").ifBlank { null }, name, summarize(name, input)))
            }
            "permission" -> {
                currentAssistant = null
                val toolUseId = ev.optString("tool_use_id").ifBlank { null }
                val existing = items.lastOrNull { it is ToolItem && toolUseId != null && it.toolId == toolUseId } as ToolItem?
                val item = existing ?: run {
                    val name = ev.optString("tool_name")
                    ToolItem(nextKey(), toolUseId, name, summarize(name, ev.optJSONObject("input") ?: JSONObject()))
                        .also { items.add(it) }
                }
                item.permissionId = ev.optString("id")
                item.approval = Approval.WAITING
            }
            "permission_done" -> {
                val id = ev.optString("id")
                (items.lastOrNull { it is ToolItem && it.permissionId == id } as ToolItem?)?.approval =
                    if (ev.optBoolean("allow")) Approval.ALLOWED else Approval.DENIED
            }
            "tool_result" -> {
                val id = ev.optString("id")
                (items.lastOrNull { it is ToolItem && it.toolId == id } as ToolItem?)?.let {
                    it.result = ev.optString("text")
                    it.isError = ev.optBoolean("is_error")
                }
            }
            "turn_done" -> {
                busy = false
                currentAssistant = null
                if (ev.optBoolean("is_error")) {
                    note(ev.optString("text").ifBlank { "Claude reported an error." }, true)
                }
            }
            "cancelled" -> {
                busy = false
                currentAssistant = null
                note("Stopped.", false)
            }
            "exited" -> {
                busy = false
                currentAssistant = null
                if (ev.optBoolean("was_busy") || ev.optInt("exit_code") != 0) {
                    val err = ev.optJSONArray("stderr")
                    val tail = (0 until (err?.length() ?: 0)).joinToString("\n") { err!!.getString(it) }
                    note("Claude Code exited (code ${ev.optInt("exit_code")}).\n$tail".trim(), true)
                }
            }
            "reset" -> currentAssistant = null
            "note" -> note(ev.optString("text"), false)
            "adb" -> { // the bridge (re)connected ADB by itself, or lost it
                val list = ev.optJSONArray("devices")
                adbDevices = (0 until (list?.length() ?: 0)).map { list!!.getString(it) }
                if (!adbChecking) {
                    adbMessage = ev.optString("message").ifBlank { null }
                    adbNeedsPairing = adbDevices.isEmpty() && ev.optBoolean("pair")
                }
                return // not part of the chat
            }
            else -> return // pings and unknown events change nothing
        }
        dirty = true
        if (type != "delta") persist() // saved after every step; streamed text is saved with the next one
    }

    private fun note(text: String, isError: Boolean) {
        currentAssistant = null
        items.add(NoteItem(nextKey(), text, isError))
        dirty = true
    }

    private fun nextKey() = "k${keyCounter++}"

    private fun summarize(name: String, input: JSONObject): String = when (name) {
        "Bash" -> input.optString("command")
        "Read", "Write", "Edit", "NotebookEdit" -> input.optString("file_path")
        "Glob", "Grep" -> input.optString("pattern")
        "WebFetch" -> input.optString("url")
        "WebSearch" -> input.optString("query")
        else -> input.toString().take(300)
    }.ifBlank { input.toString().take(300) }
}
