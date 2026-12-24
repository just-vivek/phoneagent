// Copyright 2026 Vivek
// SPDX-License-Identifier: Apache-2.0

package io.github.justvivek.phoneagent

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Starts the bridge inside Termux using Termux's RUN_COMMAND service.
 * Needs "allow-external-apps = true" in ~/.termux/termux.properties and the
 * RUN_COMMAND permission, which the user grants on first Start.
 */
object Termux {
    const val PACKAGE = "com.termux"
    const val PERMISSION = "com.termux.permission.RUN_COMMAND"
    private const val BASH = "/data/data/com.termux/files/usr/bin/bash"
    private const val HOME = "/data/data/com.termux/files/home"

    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    /**
     * Writes the bridge bundled in this app into Termux's home (so app updates
     * update the bridge too), then runs it inside Debian in the background.
     *
     * termux-wake-lock keeps Termux's service in the foreground while the bridge
     * runs; without it, the phone's battery manager freezes Termux as soon as it
     * leaves the screen. The lock is released when the bridge exits.
     */
    fun startBridge(context: Context, token: String) {
        val bridge = context.assets.open("bridge.py").use { it.readBytes() }
        val b64 = Base64.encodeToString(bridge, Base64.NO_WRAP)
        val script =
            // A bridge left from an earlier start (e.g. one the app lost touch with while
            // the phone had Termux frozen) would keep the port, and only it knows its token,
            // so it's ended here by name. The pattern is written so it doesn't match this
            // script's own command line ("bridge.py" and "--token" aren't adjacent here).
            "if pkill -f 'bridge[.]py --token'; then sleep 2; pkill -9 -f 'bridge[.]py --token'; fi; " +
            "if echo '$b64' | base64 -d > \"\$HOME/bridge.py\"; then " +
            "termux-wake-lock; " +
            // Debian's own home stays visible (Claude Code and its login may live there);
            // proot-distro also mounts Termux's home at its usual path, where the bridge is.
            "proot-distro login debian -- python3 \"\$HOME/bridge.py\" --token $token; " +
            "termux-wake-unlock; fi"
        context.startForegroundService(runInBackground(script))
    }

    /**
     * Stops ADB's background server and exits Termux completely, like tapping
     * Exit in Termux's notification. This also closes open Termux sessions.
     * If Termux's own "am" isn't available, its process is ended instead.
     */
    fun stopTermux(context: Context) {
        val script = "adb kill-server >/dev/null 2>&1; " +
            "termux-wake-unlock >/dev/null 2>&1; " +
            "am startservice -a com.termux.service_stop com.termux/.app.TermuxService >/dev/null 2>&1 " +
            "|| kill \$(pidof com.termux)"
        context.startForegroundService(runInBackground(script))
    }

    /** What Termux reports back after running a command. */
    data class Result(
        val stdout: String,
        val stderr: String,
        val exitCode: Int?,
        /** Termux's own error, e.g. when external apps aren't allowed; null on success. */
        val error: String?,
    ) {
        val ok get() = error == null && exitCode == 0
    }

    /**
     * Runs [script] in Termux's background and waits for Termux to report the
     * outcome (through a PendingIntent to [TermuxResultReceiver]).
     * Returns null if Termux doesn't answer within [timeoutMs].
     */
    suspend fun run(context: Context, script: String, label: String, timeoutMs: Long): Result? {
        val id = nextId.incrementAndGet()
        val answer = CompletableDeferred<Bundle>()
        pending[id] = answer
        try {
            val reply = Intent(context, TermuxResultReceiver::class.java).putExtra(EXTRA_ID, id)
            // Mutable, so Termux can add the result to it; explicit, so only this app receives it.
            val callback = PendingIntent.getBroadcast(
                context, id, reply, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            context.startForegroundService(
                runInBackground(script)
                    .putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", callback)
                    .putExtra("com.termux.RUN_COMMAND_COMMAND_LABEL", "PhoneAgent: $label"),
            )
            val bundle = withTimeoutOrNull(timeoutMs) { answer.await() } ?: return null
            val err = bundle.getInt("err", Activity.RESULT_OK)
            return Result(
                stdout = bundle.getString("stdout").orEmpty(),
                stderr = bundle.getString("stderr").orEmpty(),
                exitCode = if (bundle.containsKey("exitCode")) bundle.getInt("exitCode") else null,
                error = if (err == Activity.RESULT_OK) null
                else bundle.getString("errmsg")?.takeIf { it.isNotBlank() } ?: "Termux error $err",
            )
        } finally {
            pending.remove(id)
        }
    }

    /** Called by [TermuxResultReceiver] when Termux reports a result. */
    internal fun deliver(id: Int, result: Bundle) {
        pending.remove(id)?.complete(result)
    }

    /** Runs one step of the bundled setup.sh (copied into Termux first, so it's always current). */
    suspend fun runSetup(context: Context, step: String, timeoutMs: Long): Result? {
        val script = context.assets.open("setup.sh").use { it.readBytes() }
            .toString(Charsets.UTF_8).replace("\r\n", "\n")
        val b64 = Base64.encodeToString(script.toByteArray(), Base64.NO_WRAP)
        val path = "\$HOME/.phoneagent-setup.sh"
        // Written to a new file and moved into place: a step may be running the old
        // copy right now (e.g. while the app asks for progress), and bash reads its
        // script as it goes, so the file it has open must not change underneath it.
        return run(
            context,
            "echo '$b64' | base64 -d > \"$path.\$\$\" && mv -f \"$path.\$\$\" \"$path\" && bash \"$path\" $step",
            step, timeoutMs,
        )
    }

    /**
     * Runs [script] in a new, visible Termux session and brings Termux to the front,
     * for the steps that need you to interact (like signing in).
     */
    fun openSession(context: Context, script: String, label: String) {
        context.startForegroundService(
            runInBackground(script)
                .putExtra("com.termux.RUN_COMMAND_BACKGROUND", false)
                .putExtra("com.termux.RUN_COMMAND_SESSION_ACTION", "0") // switch to the new session
                .putExtra("com.termux.RUN_COMMAND_COMMAND_LABEL", label),
        )
        openApp(context)
    }

    /** Brings Termux to the front. */
    fun openApp(context: Context) {
        context.packageManager.getLaunchIntentForPackage(PACKAGE)?.let {
            context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    const val EXTRA_ID = "io.github.justvivek.phoneagent.TERMUX_RESULT_ID"
    private val nextId = AtomicInteger(0)
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<Bundle>>()

    // Started with startForegroundService: Android 8+ refuses to start another app's
    // background service while that app isn't running, and Termux's command service
    // moves itself to the foreground straight away (as Termux's docs recommend).
    private fun runInBackground(script: String) = Intent().apply {
        setClassName(PACKAGE, "com.termux.app.RunCommandService")
        action = "com.termux.RUN_COMMAND"
        putExtra("com.termux.RUN_COMMAND_PATH", BASH)
        putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-c", script))
        putExtra("com.termux.RUN_COMMAND_WORKDIR", HOME)
        putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
    }
}

/** Receives Termux's report for a command started with [Termux.run]. */
class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(Termux.EXTRA_ID, -1)
        val result = intent.getBundleExtra("result") ?: Bundle()
        Termux.deliver(id, result)
    }
}
