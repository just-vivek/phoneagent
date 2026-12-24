// Copyright 2026 Vivek
// SPDX-License-Identifier: Apache-2.0

package io.github.justvivek.phoneagent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Pairs the bridge's ADB key with Wireless debugging, the way Android expects:
 * the user opens "Pair device with pairing code" in Settings, and that screen
 * must stay open while they type the code somewhere else. So PhoneAgent:
 *
 * 1. finds the code screen on the network (it announces itself over mDNS as
 *    `_adb-tls-pairing._tcp`, with the port to pair on), and
 * 2. shows a notification with a reply box, so the code can be typed from the
 *    notification shade without leaving Settings.
 *
 * The code then goes to the bridge (`/adb/pair`), which runs `adb pair`.
 * [AgentViewModel] sets [onCode] and gets status text through [onStatus].
 */
object AdbPairing {
    private const val CHANNEL = "adb_pairing"
    private const val NOTIFICATION_ID = 7301
    const val KEY_CODE = "pairing_code"
    const val ACTION_CODE = "io.github.justvivek.phoneagent.PAIRING_CODE"
    const val ACTION_CANCEL = "io.github.justvivek.phoneagent.PAIRING_CANCEL"
    private const val TIMEOUT_MS = 10 * 60_000L

    private val main = Handler(Looper.getMainLooper())
    private var pairingWatch: AdbMdns? = null
    private var connectWatch: AdbMdns? = null

    /** Port of the open "pair with code" screen, once found. */
    @Volatile var pairingPort: Int? = null
        private set

    /** Wireless debugging's connect port, if it showed up too (saves the bridge a search). */
    @Volatile var connectPort: Int? = null
        private set

    var active = false
        private set

    /** A code was sent to the bridge and the answer hasn't come back yet. */
    private var submitting = false

    /** Does the pairing (through the bridge) and reports back with [finished]. */
    var onCode: ((port: Int, code: String, connectPort: Int?) -> Unit)? = null

    /** Tells the app what's happening: (message, still waiting for a code). */
    var onStatus: ((String, Boolean) -> Unit)? = null

    private val timeout = Runnable {
        appContext?.let { finish(it, "Pairing timed out. Tap Pair to try again.", ok = false, retry = false) }
    }
    private var appContext: Context? = null

    fun start(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        stopDiscovery()
        active = true
        pairingPort = null
        connectPort = null
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, TIMEOUT_MS)
        waiting(ctx)
        pairingWatch = AdbMdns(ctx, AdbMdns.PAIRING, onLost = {
            // Settings closes the code screen once pairing succeeds: not a reason to start over.
            if (!submitting) {
                pairingPort = null
                if (active) waiting(ctx)
            }
        }) { port ->
            pairingPort = port
            if (active) askForCode(ctx, null)
        }.also { it.start() }
        connectWatch = AdbMdns(ctx, AdbMdns.CONNECT, onLost = {}) { port -> connectPort = port }.also { it.start() }
    }

    /** The user typed a code (in the notification, or in the app). */
    fun submit(context: Context, code: String) {
        val ctx = context.applicationContext
        val port = pairingPort
        val digits = code.filter(Char::isDigit)
        when {
            port == null -> waiting(ctx, "Open \u201cPair device with pairing code\u201d first, then enter the code.")
            digits.length != 6 -> askForCode(ctx, "The pairing code has 6 digits.")
            else -> {
                val handler = onCode
                if (handler == null) {
                    finish(ctx, "PhoneAgent isn't running. Open it, tap Start, then pair again.", ok = false, retry = false)
                } else {
                    submitting = true
                    show(ctx, "Pairing\u2026", askCode = false, alert = false)
                    onStatus?.invoke("Pairing\u2026", false)
                    handler(port, digits, connectPort)
                }
            }
        }
    }

    /** Result of a pairing attempt: done, or ask for the code again. */
    fun finished(context: Context, ok: Boolean, message: String) {
        val ctx = context.applicationContext
        submitting = false
        if (ok) finish(ctx, message, ok = true, retry = false)
        else if (active) askForCode(ctx, message)
    }

    fun cancel(context: Context) {
        finish(context.applicationContext, "Pairing cancelled.", ok = false, retry = false, quiet = true)
    }

    private fun finish(ctx: Context, message: String, ok: Boolean, retry: Boolean, quiet: Boolean = false) {
        active = false
        submitting = false
        main.removeCallbacks(timeout)
        stopDiscovery()
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (quiet) nm.cancel(NOTIFICATION_ID)
        else show(ctx, message, askCode = retry, alert = false, ongoing = false)
        if (ok) main.postDelayed({ nm.cancel(NOTIFICATION_ID) }, 8_000)
        onStatus?.invoke(if (quiet) "" else message, false)
    }

    private fun waiting(ctx: Context, extra: String? = null) {
        val text = listOfNotNull(extra, "In Wireless debugging, tap \u201cPair device with pairing code\u201d. " +
            "Keep that screen open; the code box appears here.").joinToString("\n")
        show(ctx, text, askCode = false, alert = false)
        onStatus?.invoke("Waiting for the pairing code screen\u2026", true)
    }

    private fun askForCode(ctx: Context, problem: String?) {
        val text = listOfNotNull(problem, "Tap \u201cEnter code\u201d and type the 6-digit code shown in Settings.")
            .joinToString("\n")
        show(ctx, text, askCode = true, alert = true)
        onStatus?.invoke(problem ?: "Found the pairing screen. Enter the code in PhoneAgent's notification.", true)
    }

    private fun show(ctx: Context, text: String, askCode: Boolean, alert: Boolean, ongoing: Boolean = true) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Wireless debugging pairing", NotificationManager.IMPORTANCE_HIGH)
                    .apply { description = "Lets you type the pairing code without leaving Settings." },
            )
        }
        val icon = Icon.createWithResource(ctx, R.drawable.ic_notification)
        val open = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val b = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Pair PhoneAgent with Wireless debugging")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setOnlyAlertOnce(!alert)
            .setCategory(Notification.CATEGORY_STATUS)
        if (askCode) {
            val reply = PendingIntent.getBroadcast(
                ctx, 1,
                Intent(ctx, PairingCodeReceiver::class.java).setAction(ACTION_CODE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE, // mutable: the system adds the typed code
            )
            val input = RemoteInput.Builder(KEY_CODE).setLabel("6-digit pairing code").build()
            b.addAction(Notification.Action.Builder(icon, "Enter code", reply).addRemoteInput(input).build())
        }
        if (ongoing) {
            val cancel = PendingIntent.getBroadcast(
                ctx, 2,
                Intent(ctx, PairingCodeReceiver::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_IMMUTABLE,
            )
            b.addAction(Notification.Action.Builder(icon, "Cancel", cancel).build())
        }
        runCatching { nm.notify(NOTIFICATION_ID, b.build()) } // fails quietly if notifications are off
    }

    private fun stopDiscovery() {
        pairingWatch?.stop()
        connectWatch?.stop()
        pairingWatch = null
        connectWatch = null
    }

    /** Opens Developer options, scrolled to Wireless debugging where Android supports that. */
    fun openWirelessDebugging(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }
}

/**
 * Watches the local network (mDNS) for one of Wireless debugging's services on
 * this phone: [CONNECT] (the port to connect to, there while Wireless debugging
 * is on) or [PAIRING] (there while the "pair with code" screen is open). Android
 * answers within about a second, and again whenever the port changes. Callbacks
 * run on the main thread.
 */
class AdbMdns(
    context: Context,
    private val type: String,
    private val onLost: () -> Unit,
    private val onFound: (port: Int) -> Unit,
) {
    companion object {
        const val CONNECT = "_adb-tls-connect._tcp"
        const val PAIRING = "_adb-tls-pairing._tcp"
    }

    private val nsd = context.applicationContext.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var foundName: String? = null
    private var foundPort = 0
    @Volatile private var running = false

    private val listener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) {}
        override fun onDiscoveryStopped(serviceType: String) {}
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        override fun onServiceFound(info: NsdServiceInfo) = resolve(info)
        override fun onServiceLost(info: NsdServiceInfo) {
            main.post {
                if (running && info.serviceName == foundName) {
                    foundName = null
                    foundPort = 0
                    onLost()
                }
            }
        }
    }

    fun start() {
        if (running) return
        running = true
        runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { running = false }
    }

    fun stop() {
        if (!running) return
        running = false
        runCatching { nsd.stopServiceDiscovery(listener) }
        synchronized(queue) { queue.clear() }
        foundName = null
        foundPort = 0
    }

    /** NsdManager resolves one service at a time on older Android, so queue them. */
    private fun resolve(info: NsdServiceInfo) {
        synchronized(queue) {
            queue.addLast(info)
            if (resolving) return
            resolving = true
        }
        resolveNext()
    }

    @Suppress("DEPRECATION")
    private fun resolveNext() {
        val info = synchronized(queue) {
            queue.removeFirstOrNull() ?: run { resolving = false; return }
        }
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = resolveNext()
            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                // Other phones on the Wi-Fi announce theirs too: only take this phone's.
                if (isThisPhone(serviceInfo.host)) {
                    val port = serviceInfo.port
                    main.post {
                        // Android reports the same service several times: pass on only changes.
                        if (running && (foundName != serviceInfo.serviceName || foundPort != port)) {
                            foundName = serviceInfo.serviceName
                            foundPort = port
                            onFound(port)
                        }
                    }
                }
                resolveNext()
            }
        }
        runCatching { nsd.resolveService(info, listener) }.onFailure { resolveNext() }
    }

    private fun isThisPhone(host: InetAddress?): Boolean {
        if (host == null) return false
        if (host.isLoopbackAddress) return true
        return runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .any { it.address.contentEquals(host.address) }
        }.getOrDefault(false)
    }
}

/** Receives the code typed into the pairing notification (or its Cancel button). */
class PairingCodeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            AdbPairing.ACTION_CANCEL -> AdbPairing.cancel(context)
            AdbPairing.ACTION_CODE -> {
                val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(AdbPairing.KEY_CODE)?.toString()
                AdbPairing.submit(context, code.orEmpty())
            }
        }
    }
}
