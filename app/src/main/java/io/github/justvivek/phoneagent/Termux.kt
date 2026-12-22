// Copyright 2026 Vivek
// SPDX-License-Identifier: Apache-2.0

package io.github.justvivek.phoneagent

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Base64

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
        val script = "if echo '$b64' | base64 -d > \"\$HOME/bridge.py\"; then " +
            "termux-wake-lock; " +
            // Debian's own home stays visible (Claude Code and its login may live there);
            // proot-distro also mounts Termux's home at its usual path, where the bridge is.
            "proot-distro login debian -- python3 ${HOME}/bridge.py --token $token; " +
            "termux-wake-unlock; fi"
        context.startService(runInBackground(script))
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
        context.startService(runInBackground(script))
    }

    private fun runInBackground(script: String) = Intent().apply {
        setClassName(PACKAGE, "com.termux.app.RunCommandService")
        action = "com.termux.RUN_COMMAND"
        putExtra("com.termux.RUN_COMMAND_PATH", BASH)
        putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-c", script))
        putExtra("com.termux.RUN_COMMAND_WORKDIR", HOME)
        putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
    }
}
