// Copyright 2026 Vivek
// SPDX-License-Identifier: Apache-2.0

package io.github.justvivek.phoneagent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The command that lets other apps (PhoneAgent) run commands in Termux. */
private const val ALLOW_COMMAND =
    "mkdir -p ~/.termux && echo \"allow-external-apps = true\" >> ~/.termux/termux.properties && termux-reload-settings"

private enum class StepState { DONE, CURRENT, LATER, FAILED }

/**
 * One-time setup checklist, shown instead of the chat until PhoneAgent has
 * everything it needs. Each step explains itself and offers one button.
 */
@Composable
fun SetupScreen(
    vm: SetupViewModel,
    onFinished: () -> Unit,
    onStopBridge: suspend () -> Unit,
    onDeleteChats: () -> Unit,
) {
    val context = LocalContext.current
    val askPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        vm.onPermissionResult(it)
    }
    LaunchedEffect(Unit) { vm.refresh() }

    // Long installs: keep the screen on, so PhoneAgent stays in front and Termux keeps working.
    val view = LocalView.current
    val working = vm.installing != null || vm.removing != null
    DisposableEffect(working) {
        view.keepScreenOn = working
        onDispose { view.keepScreenOn = false }
    }

    // Where the first unfinished required step is; later steps wait for it.
    val done = listOf(
        vm.termuxInstalled,
        vm.permissionGranted,
        vm.externalAllowed == true,
        vm.linuxReady,
        vm.signedIn,
    )
    val firstOpen = done.indexOfFirst { !it }.let { if (it == -1) done.size else it }
    fun state(i: Int) = when {
        done[i] -> StepState.DONE
        i == firstOpen -> StepState.CURRENT
        else -> StepState.LATER
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Set up PhoneAgent", style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            if (vm.checking) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            TextButton(onClick = { vm.refresh() }, enabled = !vm.busy) {
                Text("Check again")
            }
        }
        Text(
            "PhoneAgent runs Claude Code inside Termux, on this phone. This one-time setup gets everything ready.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
        )
        HorizontalDivider(Modifier.padding(top = 8.dp))

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SetupStep(1, "Install Termux", state(0)) {
                if (!vm.termuxInstalled) {
                    StepText("Termux gives PhoneAgent a Linux terminal to run Claude Code in. " +
                        "Get it from F-Droid: the Play Store version is outdated and won't work.")
                    StepButtons {
                        Button(onClick = { openUrl(context, "https://f-droid.org/packages/com.termux/") }) {
                            Text("Get Termux")
                        }
                    }
                    StepText("After installing, open Termux once and wait for it to finish setting itself up.")
                } else {
                    StepText("Installed.")
                }
            }

            SetupStep(2, "Let PhoneAgent use Termux", state(1)) {
                if (!vm.permissionGranted) {
                    StepText("Android asks you to allow PhoneAgent to run commands in Termux.")
                    if (state(1) == StepState.CURRENT) StepButtons {
                        Button(onClick = { askPermission.launch(Termux.PERMISSION) }) { Text("Allow") }
                    }
                } else {
                    StepText("Allowed.")
                }
            }

            SetupStep(3, "Turn on Termux's app access", if (vm.termuxProblem != null && firstOpen == 2) StepState.FAILED else state(2)) {
                when {
                    vm.externalAllowed == true -> StepText("Turned on.")
                    state(2) == StepState.LATER -> StepText("Termux's own safety switch for being controlled by other apps.")
                    else -> {
                        StepText("Termux only accepts commands from other apps after you switch this on, in Termux " +
                            "itself. Copy this command, open Termux, paste it (long-press → Paste), press Enter, " +
                            "then come back here.")
                        CommandBox(ALLOW_COMMAND)
                        StepButtons {
                            OutlinedButton(onClick = { copy(context, ALLOW_COMMAND) }) {
                                Icon(AppIcons.Copy, contentDescription = null, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Copy")
                            }
                            Button(onClick = { Termux.openApp(context) }) { Text("Open Termux") }
                        }
                        vm.termuxProblem?.let { ErrorText(it) }
                    }
                }
            }

            SetupStep(4, "Install Linux and Claude Code", if (vm.installError != null) StepState.FAILED else state(3)) {
                if (!vm.linuxReady || vm.installing != null) {
                    StepText("Installs Debian Linux inside Termux, then Python, ADB and Claude Code. " +
                        "Downloads about 300 MB: 5–15 minutes on good Wi-Fi. Keep PhoneAgent open meanwhile. " +
                        "If Android asks whether Termux may always run in the background, tap Allow.")
                }
                InstallPart.entries.forEach { part ->
                    Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                        when {
                            vm.installing == part -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            vm.isDone(part) -> Icon(AppIcons.CheckCircle, contentDescription = "Done",
                                Modifier.size(16.dp), tint = doneColor())
                            else -> Box(Modifier.size(16.dp).border(1.5.dp,
                                MaterialTheme.colorScheme.outline, CircleShape))
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(part.title, style = MaterialTheme.typography.bodyMedium)
                        if (vm.installing == part) {
                            Text("  installing…", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (vm.installing == part) InstallProgressView(vm.progress)
                }
                vm.installError?.let { ErrorText(it, monospace = true) }
                if (!vm.linuxReady && vm.installing == null && vm.removing == null && firstOpen >= 3) StepButtons {
                    Button(onClick = { vm.installLinux() }) {
                        Text(if (vm.installError != null || InstallPart.entries.any(vm::isDone)) "Continue installing" else "Install")
                    }
                }
            }

            SetupStep(5, "Sign in to Claude", state(4)) {
                when {
                    vm.signedIn -> StepText("Signed in.")
                    state(4) == StepState.LATER -> StepText("Uses your Claude account (Pro, Max, Team or Enterprise).")
                    vm.signingIn -> SignInProgress(vm)
                    else -> {
                        StepText("Your Claude sign-in page opens in the browser. Approve there, then come back here.")
                        vm.signIn?.takeIf { it.state == "failed" }?.let { s ->
                            ErrorText(listOfNotNull(s.error, s.output.takeIf { it.isNotBlank() }).joinToString("\n\n"),
                                monospace = true)
                        }
                        StepButtons {
                            Button(onClick = { vm.startSignIn() }, enabled = !vm.busy) { Text("Sign in") }
                            TextButton(onClick = { vm.signInInTermux() }, enabled = !vm.busy) { Text("Use Termux instead") }
                        }
                    }
                }
            }

            SetupStep(6, "Let Termux run in the background", if (vm.batteryUnrestricted) StepState.DONE else StepState.CURRENT,
                optional = true) {
                val colorOs = android.os.Build.MANUFACTURER.lowercase() in setOf("oneplus", "oppo", "realme")
                if (vm.batteryUnrestricted && !colorOs) {
                    StepText("Done.")
                } else if (vm.batteryUnrestricted) {
                    // ColorOS has its own switch on top of Android's, and freezes Termux without it.
                    StepText("Android's setting is done. This phone also has its own: in Termux's settings, open " +
                        "Battery usage and turn on \u201cAllow background activity\u201d. Without it, the phone " +
                        "freezes Termux a minute after you leave it. (Needed again if Termux is reinstalled.)")
                    StepButtons {
                        OutlinedButton(onClick = { openAppSettings(context, Termux.PACKAGE) }) { Text("Open Termux settings") }
                    }
                } else {
                    StepText("Recommended. Some phones pause apps in the background to save battery, which stops " +
                        "Claude Code mid-task. In Termux's settings, open Battery and choose Unrestricted " +
                        "(or allow background activity).")
                    StepButtons {
                        OutlinedButton(onClick = { openAppSettings(context, Termux.PACKAGE) }) { Text("Open Termux settings") }
                    }
                }
            }

            Text(
                "Wireless debugging (so Claude can look into your phone) is set up from the chat screen once " +
                    "PhoneAgent is running.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (vm.termuxInstalled) RemoveSetupSection(vm, onStopBridge, onDeleteChats)
        }

        HorizontalDivider()
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (vm.ready) "All set." else "Finish the steps above.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (vm.reopened && vm.setupDone && !vm.ready) {
                TextButton(onClick = { vm.finish() }) { Text("Close") }
            }
            Button(onClick = { vm.finish(); onFinished() }, enabled = vm.ready) { Text("Start using PhoneAgent") }
        }
    }
}

/**
 * Sign-in under way: waits for Claude Code's sign-in page, then for you to approve it
 * in the browser. If the page shows a code instead of finishing, it's pasted here.
 */
@Composable
private fun SignInProgress(vm: SetupViewModel) {
    val s = vm.signIn
    var code by rememberSaveable { mutableStateOf("") }
    Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(10.dp))
        Text(
            when (s?.state) {
                "waiting" -> "Waiting for you to approve in the browser…"
                "checking" -> "Finishing sign-in…"
                else -> "Opening Claude's sign-in page…"
            },
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    if (s?.url != null) {
        StepText("Approved? It finishes by itself. If the page shows a code instead, paste it here:")
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = code,
                onValueChange = { code = it.trim() },
                placeholder = { Text("Code from the sign-in page") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Button(onClick = { vm.submitCode(code); code = "" }, enabled = code.isNotBlank()) { Text("Submit") }
        }
    }
    StepButtons {
        if (s?.url != null) OutlinedButton(onClick = { vm.openSignInPage() }) { Text("Open the page again") }
        TextButton(onClick = { vm.cancelSignIn() }) { Text("Cancel") }
    }
}

/**
 * Progress of the install part that's running: what it's doing, a bar (exact when
 * Termux can tell how far along it is, moving otherwise) and its latest output.
 */
@Composable
private fun InstallProgressView(progress: InstallProgress?) {
    Column(Modifier.fillMaxWidth().padding(start = 26.dp, top = 2.dp, bottom = 6.dp)) {
        val percent = progress?.percent
        if (percent != null) {
            val shown by animateFloatAsState(percent / 100f, label = "install progress")
            LinearProgressIndicator(progress = { shown }, modifier = Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        val small = MaterialTheme.typography.bodySmall
        val dim = MaterialTheme.colorScheme.onSurfaceVariant
        if (progress == null) {
            Text("Starting…", style = small, color = dim, modifier = Modifier.padding(top = 4.dp))
            return@Column
        }
        Row(Modifier.padding(top = 4.dp)) {
            Text(progress.phase, style = small, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            if (percent != null) Text("$percent%", style = small, fontWeight = FontWeight.Medium)
        }
        if (progress.detail.isNotBlank()) {
            Text(progress.detail, style = small, color = dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (progress.activity.isNotBlank()) {
            Text(progress.activity, style = small, color = dim, fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * Undoes setup, part by part: for a clean start, or before uninstalling.
 * Collapsed until opened; nothing is removed without a confirmation that lists it.
 */
@Composable
private fun RemoveSetupSection(vm: SetupViewModel, onStopBridge: suspend () -> Unit, onDeleteChats: () -> Unit) {
    val context = LocalContext.current
    var open by rememberSaveable { mutableStateOf(false) }
    var chosen by remember { mutableStateOf(setOf(RemovePart.SIGN_OUT.name, RemovePart.LINUX.name)) }
    var confirming by remember { mutableStateOf(false) }
    // Removing Linux takes Claude Code's login with it, so signing out is part of it.
    val parts = chosen.map(RemovePart::valueOf).toSet()
        .let { if (RemovePart.LINUX in it) it + RemovePart.SIGN_OUT else it }

    HorizontalDivider(Modifier.padding(top = 8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Remove setup", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text("Undo what setup installed, to start over or before uninstalling.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = { open = !open }, enabled = vm.removing == null) { Text(if (open) "Hide" else "Show") }
    }
    if (!open && vm.removing == null && vm.removeResult == null) return

    Surface(
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(16.dp)),
    ) {
        Column(Modifier.padding(14.dp)) {
            RemovePart.entries.forEach { part ->
                val implied = part == RemovePart.SIGN_OUT && RemovePart.LINUX in parts
                Row(Modifier.padding(vertical = 2.dp)) {
                    Checkbox(
                        checked = part in parts,
                        onCheckedChange = { on -> chosen = if (on) chosen + part.name else chosen - part.name },
                        enabled = !implied && vm.removing == null,
                    )
                    Column(Modifier.weight(1f).padding(top = 12.dp)) {
                        Text(part.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text(if (implied) "Included in removing Linux." else part.detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            StepText("Termux itself, its packages and your wireless debugging pairing stay.")

            when {
                vm.removing != null -> Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("${vm.removing!!.title}…", style = MaterialTheme.typography.bodyMedium)
                }
                vm.externalAllowed != true -> StepText(
                    "PhoneAgent needs Termux's app access (step 3) to remove anything inside Termux.")
                else -> StepButtons {
                    Button(
                        onClick = { confirming = true },
                        enabled = parts.isNotEmpty() && !vm.busy,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                    ) { Text("Remove…") }
                }
            }
            vm.removeResult?.let {
                if (vm.removeFailed) ErrorText(it, monospace = true)
                else Text(it, style = MaterialTheme.typography.bodySmall, color = doneColor(),
                    modifier = Modifier.padding(top = 8.dp))
            }

            HorizontalDivider(Modifier.padding(vertical = 12.dp))
            Text("Uninstall Termux", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            StepText("Deletes everything in Termux, including the wireless debugging pairing. Do this from " +
                "Android's app settings: open them, then tap Uninstall.")
            StepButtons {
                OutlinedButton(onClick = { openAppSettings(context, Termux.PACKAGE) }, enabled = vm.removing == null) {
                    Text("Open Termux's app settings")
                }
            }
        }
    }

    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("Remove these?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    RemovePart.entries.filter { it in parts }.forEach { Text("• ${it.title}: ${it.detail}") }
                    Spacer(Modifier.height(4.dp))
                    Text("This can't be undone." +
                        if (parts.any { it != RemovePart.CHATS }) " PhoneAgent stops, and you'll go through setup again." else "",
                        fontWeight = FontWeight.Medium)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirming = false
                    vm.remove(parts, onStopBridge, onDeleteChats)
                }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("Cancel") } },
        )
    }
}

private fun openAppSettings(context: android.content.Context, pkg: String) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

@Composable
private fun SetupStep(
    number: Int,
    title: String,
    state: StepState,
    optional: Boolean = false,
    content: @Composable () -> Unit,
) {
    val active = state == StepState.CURRENT || state == StepState.FAILED
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (active) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent,
        modifier = Modifier.fillMaxWidth().then(
            if (active) Modifier else Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(16.dp))
        ),
    ) {
        Row(Modifier.padding(14.dp)) {
            StepBadge(number, state)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (state == StepState.LATER) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.onSurface,
                )
                if (optional) {
                    Text("Optional", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(4.dp))
                content()
            }
        }
    }
}

@Composable
private fun StepBadge(number: Int, state: StepState) {
    when (state) {
        StepState.DONE -> Icon(AppIcons.CheckCircle, contentDescription = "Done", Modifier.size(26.dp), tint = doneColor())
        StepState.FAILED -> Icon(AppIcons.ErrorCircle, contentDescription = "Needs attention", Modifier.size(26.dp),
            tint = MaterialTheme.colorScheme.error)
        else -> {
            val current = state == StepState.CURRENT
            Box(
                Modifier.size(26.dp).background(
                    if (current) MaterialTheme.colorScheme.primary else Color.Transparent, CircleShape,
                ).then(if (current) Modifier else Modifier.border(1.5.dp, MaterialTheme.colorScheme.outline, CircleShape)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "$number",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (current) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun StepText(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 2.dp))
}

@Composable
private fun StepButtons(content: @Composable () -> Unit) {
    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}

@Composable
private fun CommandBox(command: String) {
    SelectionContainer {
        Text(
            command,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            modifier = Modifier
                .padding(top = 8.dp)
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(10.dp))
                .padding(10.dp),
        )
    }
}

@Composable
private fun ErrorText(text: String, monospace: Boolean = false) {
    SelectionContainer {
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = if (monospace) FontFamily.Monospace else null,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun doneColor(): Color =
    if (MaterialTheme.colorScheme.background.red < 0.5f) Color(0xFF81C995) else Color(0xFF1E8E3E)

private fun openUrl(context: android.content.Context, url: String) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

private fun copy(context: android.content.Context, text: String) {
    context.getSystemService(ClipboardManager::class.java)
        .setPrimaryClip(ClipData.newPlainText("Termux command", text))
    Toast.makeText(context, "Copied. Paste it in Termux.", Toast.LENGTH_SHORT).show()
}
