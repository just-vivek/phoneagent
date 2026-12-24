// Copyright 2026 Vivek
// SPDX-License-Identifier: Apache-2.0

package io.github.justvivek.phoneagent

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** One install stage of the "Linux and Claude Code" step, in the order they run. */
enum class InstallPart(val step: String, val title: String, val key: String) {
    TERMUX("termux", "Termux tools", "proot"),
    DEBIAN("debian", "Debian Linux", "debian"),
    PACKAGES("packages", "Python, ADB and tools", "packages"),
    CLAUDE("claude", "Claude Code", "claude"),
}

/** What the running install part is doing, as setup.sh's "progress" reports it. */
data class InstallProgress(
    val phase: String,
    /** 0–100, or null when there's no way to tell how far along it is. */
    val percent: Int?,
    val detail: String,
    /** The latest line of output, so you can see it's still working. */
    val activity: String,
)

/** Progress of signing in from the app. */
data class SignInStatus(
    /** starting, waiting (for the browser or a code), checking, done or failed. */
    val state: String,
    /** The Claude sign-in page, once Claude Code has shown it. */
    val url: String?,
    /** The last lines Claude Code printed, shown if something goes wrong. */
    val output: String,
    val error: String?,
)

/** Something "Remove setup" can take away, in the order they run (Termux's app access last). */
enum class RemovePart(val step: String?, val title: String, val detail: String) {
    CHATS("forget-chats", "Delete PhoneAgent's chats",
        "Every chat in the app, with its attachments and Claude Code's record of it."),
    SIGN_OUT("signout", "Sign out of Claude",
        "Deletes Claude Code's saved login on this phone. You'll sign in again during setup."),
    LINUX("remove-debian", "Remove Linux and Claude Code",
        "Deletes Debian and everything in it (Claude Code, its settings, files Claude made there). " +
            "Frees about 1 GB. Reinstalling downloads about 300 MB."),
    ACCESS("disable-access", "Turn off Termux's app access",
        "Termux stops accepting commands from other apps, PhoneAgent included."),
}

/**
 * The one-time setup checklist: finds out what's already in place (through
 * Termux) and runs the missing steps. Each check and step is safe to repeat.
 */
class SetupViewModel(app: Application) : AndroidViewModel(app) {

    private val ctx: Context get() = getApplication()
    private val prefs = app.getSharedPreferences("agent", Context.MODE_PRIVATE)

    /** Whether setup was finished once; until then the app opens on the setup screen. */
    var setupDone by mutableStateOf(prefs.getBoolean("setupDone", false))
        private set

    /** Set to show the setup screen again (from Settings) after it was finished. */
    var reopened by mutableStateOf(false)
        private set

    val showSetup get() = !setupDone || reopened

    var checking by mutableStateOf(false)
        private set
    var termuxInstalled by mutableStateOf(false)
        private set
    var permissionGranted by mutableStateOf(false)
        private set

    /** null = not known yet; false = Termux refused (allow-external-apps isn't set). */
    var externalAllowed by mutableStateOf<Boolean?>(null)
        private set

    /** Why Termux couldn't be asked, shown under the "Allow PhoneAgent" step. */
    var termuxProblem by mutableStateOf<String?>(null)
        private set

    /** What setup.sh reported, e.g. "debian" -> true. */
    var status by mutableStateOf<Map<String, Boolean>>(emptyMap())
        private set

    var batteryUnrestricted by mutableStateOf(false)
        private set

    /** The install part running now, or null. */
    var installing by mutableStateOf<InstallPart?>(null)
        private set

    /** Progress of the install part running now, once Termux has reported some. */
    var progress by mutableStateOf<InstallProgress?>(null)
        private set

    /** Error from the last failed install part, with the end of its output. */
    var installError by mutableStateOf<String?>(null)
        private set

    /** The removal step running now, or null. */
    var removing by mutableStateOf<RemovePart?>(null)
        private set

    /** Outcome of the last removal: what was removed, or what failed. */
    var removeResult by mutableStateOf<String?>(null)
        private set
    var removeFailed by mutableStateOf(false)
        private set

    /** Signing in from the app is under way. */
    var signingIn by mutableStateOf(false)
        private set

    /** What sign-in is doing, as setup.sh's "signin-status" reports it. */
    var signIn by mutableStateOf<SignInStatus?>(null)
        private set

    val busy get() = checking || installing != null || removing != null || signingIn

    fun isDone(part: InstallPart) = status[part.key] == true
    val linuxReady get() = InstallPart.entries.all(::isDone)
    val signedIn get() = status["signed_in"] == true

    /** Everything PhoneAgent needs; the battery setting is recommended, not required. */
    val ready get() = termuxInstalled && permissionGranted && externalAllowed == true && linuxReady && signedIn

    fun reopen() {
        reopened = true
        refresh()
    }

    fun finish() {
        setupDone = true
        reopened = false
        prefs.edit { putBoolean("setupDone", true) }
    }

    /** Checks every step again. Cheap: one quick command in Termux. */
    fun refresh() {
        if (busy) return
        termuxInstalled = Termux.isInstalled(ctx)
        permissionGranted = ctx.checkSelfPermission(Termux.PERMISSION) == PackageManager.PERMISSION_GRANTED
        batteryUnrestricted = runCatching {
            ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(Termux.PACKAGE)
        }.getOrDefault(false)
        if (!termuxInstalled || !permissionGranted) {
            externalAllowed = null
            termuxProblem = null
            return
        }
        checking = true
        viewModelScope.launch {
            val result = try {
                Termux.runSetup(ctx, "status", timeoutMs = 20_000)
            } catch (e: Exception) {
                externalAllowed = null
                termuxProblem = "Android didn't let PhoneAgent start Termux: ${e.message}"
                checking = false
                return@launch
            }
            when {
                result == null -> {
                    externalAllowed = null
                    termuxProblem = "Termux didn't answer. Open Termux once (it finishes installing itself " +
                        "the first time), then come back and tap Check again."
                }
                result.error != null -> {
                    val refused = result.error.contains("allow-external-apps", ignoreCase = true)
                    externalAllowed = if (refused) false else null
                    termuxProblem = if (refused) null else "Termux reported: ${result.error}"
                }
                else -> {
                    externalAllowed = true
                    termuxProblem = null
                    status = parseStatus(result.stdout)
                }
            }
            checking = false
        }
    }

    fun onPermissionResult(granted: Boolean) {
        permissionGranted = granted
        if (granted) refresh()
    }

    /** Installs whatever is missing, part by part, then checks everything again. */
    fun installLinux() {
        if (installing != null || removing != null) return
        installError = null
        viewModelScope.launch {
            for (part in InstallPart.entries) {
                if (isDone(part)) continue
                installing = part
                progress = null
                // Termux only reports back when the part is finished, so meanwhile ask it
                // every few seconds what the part is doing.
                val poller = launch {
                    while (isActive) {
                        delay(2_500)
                        val r = runCatching { Termux.runSetup(ctx, "progress", timeoutMs = 10_000) }.getOrNull()
                        if (r != null && r.ok) parseProgress(r.stdout)?.let { progress = it }
                    }
                }
                // Downloads can be slow; give each part plenty of time.
                val result = runCatching { Termux.runSetup(ctx, part.step, timeoutMs = 45 * 60_000L) }
                    .getOrElse { e -> Termux.Result("", "", null, e.message ?: e.toString()) }
                poller.cancel()
                progress = null
                if (result == null || !result.ok) {
                    installError = describeFailure(part, result)
                    break
                }
                status = status + (part.key to true)
            }
            installing = null
            refresh()
        }
    }

    /**
     * Removes the chosen parts, in [RemovePart] order. The bridge is stopped first
     * (Debian can't be removed while it runs); [deleteAppChats] clears the app's own
     * copy of the chats. Afterwards the setup checklist applies again.
     */
    fun remove(parts: Set<RemovePart>, stopBridge: suspend () -> Unit, deleteAppChats: () -> Unit) {
        if (busy || parts.isEmpty()) return
        removeResult = null
        removeFailed = false
        viewModelScope.launch {
            removing = parts.min()
            runCatching { stopBridge() }
            val removed = mutableListOf<RemovePart>()
            var failure: String? = null
            for (part in RemovePart.entries) {
                if (part !in parts) continue
                removing = part
                val timeout = if (part == RemovePart.LINUX) 15 * 60_000L else 2 * 60_000L
                val result = runCatching { Termux.runSetup(ctx, part.step!!, timeout) }
                    .getOrElse { e -> Termux.Result("", "", null, e.message ?: e.toString()) }
                if (result == null || !result.ok) {
                    failure = "${part.title}: " + when {
                        result == null -> "Termux didn't answer."
                        result.error != null -> result.error
                        else -> "failed (exit code ${result.exitCode}).\n\n" +
                            (result.stdout + "\n" + result.stderr).trim().lines().takeLast(10).joinToString("\n")
                    }
                    break
                }
                if (part == RemovePart.CHATS) deleteAppChats()
                removed += part
            }
            // Anything beyond the chats was part of setup, so setup is needed again.
            if (removed.any { it != RemovePart.CHATS }) {
                setupDone = false
                prefs.edit { putBoolean("setupDone", false) }
            }
            removing = null
            removeFailed = failure != null
            val names = removed.joinToString(", ") { p -> p.title.replaceFirstChar { it.lowercase() } }
            removeResult = when {
                failure == null -> "Done: $names."
                removed.isEmpty() -> failure
                else -> "Done: $names.\n\n$failure"
            }
            refresh()
        }
    }

    /**
     * Signs in to Claude without leaving the app: Claude Code's sign-in runs hidden in
     * Termux, and its sign-in page opens in the browser. Approving there usually finishes
     * it; if the page shows a code instead, [submitCode] passes it on.
     */
    fun startSignIn() {
        if (busy) return
        signingIn = true
        signIn = SignInStatus("starting", null, "", null)
        viewModelScope.launch {
            var opened = false
            // Termux reports only when sign-in has ended, so meanwhile ask what it's doing.
            val poller = launch {
                while (isActive) {
                    delay(1_500)
                    val r = runCatching { Termux.runSetup(ctx, "signin-status", timeoutMs = 10_000) }.getOrNull()
                    val s = r?.takeIf { it.ok }?.let { parseSignIn(it.stdout) } ?: continue
                    if (s.state == "done" || s.state == "failed") continue // the final word comes below
                    signIn = s
                    if (!opened && s.url != null) {
                        opened = true
                        openSignInPage()
                    }
                }
            }
            val result = runCatching { Termux.runSetup(ctx, "signin", timeoutMs = 16 * 60_000L) }
                .getOrElse { e -> Termux.Result("", "", null, e.message ?: e.toString()) }
            poller.cancel()
            signIn = when {
                result == null -> SignInStatus("failed", null, "", "Termux stopped answering. Try again.")
                result.error != null -> SignInStatus("failed", null, "", result.error)
                else -> parseSignIn(result.stdout)
                    ?: SignInStatus(if (result.ok) "done" else "failed", null, result.stdout.trim(),
                        if (result.ok) null else "Sign-in didn't finish (exit code ${result.exitCode}).")
            }.takeIf { it.error != "Cancelled." } // after Cancel, just offer Sign in again
            signingIn = false
            refresh()
        }
    }

    /** Opens Claude's sign-in page (again) in the browser. */
    fun openSignInPage() {
        val url = signIn?.url ?: return
        runCatching {
            ctx.startActivity(
                android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    /** Passes the code shown on the sign-in page to Claude Code. */
    fun submitCode(code: String) {
        val c = code.trim()
        if (c.isEmpty() || !signingIn) return
        // Base64, so nothing in the code can be read as part of the command.
        val b64 = android.util.Base64.encodeToString(c.toByteArray(), android.util.Base64.NO_WRAP)
        signIn = signIn?.copy(state = "checking")
        viewModelScope.launch { runCatching { Termux.runSetup(ctx, "signin-code $b64", timeoutMs = 15_000) } }
    }

    fun cancelSignIn() {
        if (!signingIn) return
        viewModelScope.launch { runCatching { Termux.runSetup(ctx, "signin-cancel", timeoutMs = 15_000) } }
    }

    private fun parseSignIn(text: String): SignInStatus? = runCatching {
        val o = org.json.JSONObject(text.trim().lines().last { it.startsWith("{") })
        fun str(k: String) = if (o.isNull(k)) null else o.optString(k).takeIf { it.isNotBlank() }
        SignInStatus(o.optString("state", "starting"), str("url"), str("output").orEmpty(), str("error"))
    }.getOrNull()

    /** Opens Claude Code in a Termux window, where its first run walks you through signing in. */
    fun signInInTermux() {
        Termux.openSession(
            ctx,
            "proot-distro login debian -- bash -c 'export PATH=\"\$HOME/.local/bin:\$PATH\"; claude'",
            "Sign in to Claude",
        )
    }

    private fun describeFailure(part: InstallPart, result: Termux.Result?): String {
        if (result == null) return "${part.title}: Termux stopped answering. Keep PhoneAgent open while it installs, then tap Install to continue."
        result.error?.let { return "${part.title}: $it" }
        val output = (result.stdout + "\n" + result.stderr).trim().lines().takeLast(15).joinToString("\n")
        val hint = when (result.exitCode) {
            137, -9 -> "\n\nAndroid stopped Termux's background work. Tap Install to continue where it stopped."
            else -> ""
        }
        return "${part.title} failed (exit code ${result.exitCode}).$hint\n\n$output"
    }

    private fun parseProgress(text: String): InstallProgress? {
        val v = text.lines().mapNotNull { line ->
            line.split("=", limit = 2).takeIf { it.size == 2 }?.let { it[0].trim() to it[1].trim() }
        }.toMap()
        val phase = v["phase"]?.takeIf { it.isNotEmpty() } ?: return null
        val done = v["done"]?.toLongOrNull()
        val total = v["total"]?.toLongOrNull()?.takeIf { it > 0 }
        val percent: Int?
        val detail: String
        when {
            done != null && total != null -> {
                percent = (done * 100 / total).toInt().coerceIn(0, 100)
                detail = "${mb(minOf(done, total))} of ${mb(total)}"
            }
            done != null -> {
                percent = null
                detail = "${mb(done)} downloaded"
            }
            else -> {
                percent = v["percent"]?.toIntOrNull()?.coerceIn(0, 100)
                detail = v["detail"].orEmpty()
            }
        }
        return InstallProgress(phase, percent, detail, v["activity"].orEmpty().takeIf { it != detail }.orEmpty())
    }

    private fun mb(bytes: Long) = "${bytes / (1024 * 1024)} MB"

    private fun parseStatus(text: String): Map<String, Boolean> =
        text.lines().mapNotNull { line ->
            val (k, v) = line.trim().split("=", limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
            k to (v == "1")
        }.toMap()
}
