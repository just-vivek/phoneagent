// Copyright 2026 Vivek
// SPDX-License-Identifier: Apache-2.0

package io.github.justvivek.phoneagent

import android.content.pm.PackageManager
import android.os.Bundle
import android.text.format.DateUtils
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.platform.LocalContext
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.ui.draw.clip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.justvivek.phoneagent.ui.theme.PhoneAgentTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val vm: AgentViewModel by viewModels()
    private val setup: SetupViewModel by viewModels()

    private val pickFiles =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) vm.addAttachments(uris)
        }

    private val askTermuxPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) vm.start()
            else vm.fail("PhoneAgent needs the \"Run commands in Termux\" permission to start the bridge.")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = when (vm.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            // Status-bar icons must contrast with the chosen theme, not the system's.
            LaunchedEffect(dark) {
                val bars = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
            }
            PhoneAgentTheme(darkTheme = dark) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    if (setup.showSetup) {
                        SetupScreen(
                            setup,
                            onFinished = { if (vm.state != BridgeState.READY) startBridge() },
                            onStopBridge = vm::shutdownBridge,
                            onDeleteChats = vm::deleteAllChats,
                        )
                    } else {
                        AgentScreen(
                            vm,
                            onStart = ::startBridge,
                            onAttach = { pickFiles.launch(arrayOf("*/*")) },
                            onOpenSetup = { setup.reopen() },
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Coming back from Termux, F-Droid or Settings: see what changed.
        if (setup.showSetup) setup.refresh()
    }

    private fun startBridge() {
        if (checkSelfPermission(Termux.PERMISSION) == PackageManager.PERMISSION_GRANTED) vm.start()
        else askTermuxPermission.launch(Termux.PERMISSION)
    }
}

@Composable
fun AgentScreen(vm: AgentViewModel, onStart: () -> Unit, onAttach: () -> Unit, onOpenSetup: () -> Unit) {
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet {
                HistoryPanel(vm, onDone = { scope.launch { drawerState.close() } }, onOpenSetup = onOpenSetup)
            }
        },
    ) {
        ChatScreen(vm, onStart, onMenu = { scope.launch { drawerState.open() } }, onAttach = onAttach)
    }
}

/** Which heading a chat falls under in the list, by when it was last used. */
private fun dateGroup(time: Long): String {
    val day = 24L * 60 * 60 * 1000
    val startOfToday = java.util.Calendar.getInstance().apply {
        set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
        set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
    }.timeInMillis
    return when {
        time >= startOfToday -> "Today"
        time >= startOfToday - day -> "Yesterday"
        time >= startOfToday - 7 * day -> "Previous 7 days"
        time >= startOfToday - 30 * day -> "Previous 30 days"
        else -> "Older"
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HistoryPanel(vm: AgentViewModel, onDone: () -> Unit, onOpenSetup: () -> Unit) {
    var toDelete by remember { mutableStateOf<ConversationMeta?>(null) }
    var toRename by remember { mutableStateOf<ConversationMeta?>(null) }
    var menuFor by remember { mutableStateOf<String?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val q = query.trim()
    val shown = vm.conversations.filter {
        q.isEmpty() || it.title.contains(q, ignoreCase = true) || it.preview.contains(q, ignoreCase = true)
    }
    Column(Modifier.fillMaxHeight().padding(top = 16.dp)) {
        Text(
            "Chats",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        )
        // Search by title or Claude's last reply.
        TextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Search chats") },
            leadingIcon = { Icon(AppIcons.Search, contentDescription = null) },
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
            colors = TextFieldDefaults.colors(
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
                focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
            ),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        )
        if (vm.busy) {
            Text(
                "Wait for Claude to finish (or tap Stop) to switch chats.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
            )
        }
        if (shown.isEmpty()) {
            Text(
                if (q.isEmpty()) "No saved chats yet." else "No chats match \"$q\".",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(20.dp),
            )
        }
        LazyColumn(Modifier.weight(1f)) {
            shown.groupBy { dateGroup(it.updated) }.forEach { (group, chats) ->
                item(key = "group-$group") {
                    Text(
                        group,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 20.dp, top = 14.dp, bottom = 4.dp),
                    )
                }
            items(chats, key = { it.id }) { c ->
                val selected = c.id == vm.currentId
                Box {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 1.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                        )
                        // Tap to open; long-press for Rename / Delete.
                        .combinedClickable(
                            enabled = !vm.busy,
                            onClick = { vm.openConversation(c.id); onDone() },
                            onLongClick = { menuFor = c.id },
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    Text(c.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyLarge)
                    if (c.preview.isNotBlank()) {
                        Text(c.preview, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                        DropdownMenu(expanded = menuFor == c.id, onDismissRequest = { menuFor = null }) {
                            DropdownMenuItem(
                                text = { Text("Rename") },
                                leadingIcon = { Icon(AppIcons.Edit, contentDescription = null, Modifier.size(20.dp)) },
                                onClick = { menuFor = null; toRename = c },
                            )
                            DropdownMenuItem(
                                text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                                leadingIcon = {
                                    Icon(AppIcons.Delete, contentDescription = null, Modifier.size(20.dp),
                                        tint = MaterialTheme.colorScheme.error)
                                },
                                enabled = !(vm.busy && selected),
                                onClick = { menuFor = null; toDelete = c },
                            )
                        }
                    }
                }
            }
        }
        HorizontalDivider()
        // Bottom bar: Settings on the left, New chat on the right.
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { showSettings = true }
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(AppIcons.Settings, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(12.dp))
                Text("Settings", style = MaterialTheme.typography.bodyLarge)
            }
            Spacer(Modifier.weight(1f))
            Button(onClick = { vm.newChat(); onDone() }, enabled = !vm.busy) {
                Icon(AppIcons.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("New chat")
            }
        }
    }
    if (showSettings) SettingsDialog(vm, onDismiss = { showSettings = false }, onOpenSetup = { onDone(); onOpenSetup() })
    toDelete?.let { c ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Delete this chat?") },
            text = { Text("\"${c.title}\" will be removed from this phone.") },
            confirmButton = {
                TextButton(onClick = { vm.deleteConversation(c.id); toDelete = null }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancel") } },
        )
    }
    toRename?.let { c ->
        var name by remember(c.id) { mutableStateOf(c.title) }
        AlertDialog(
            onDismissRequest = { toRename = null },
            title = { Text("Rename chat") },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(60) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { vm.renameConversation(c.id, name); toRename = null },
                    enabled = name.isNotBlank(),
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { toRename = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ChatScreen(vm: AgentViewModel, onStart: () -> Unit, onMenu: () -> Unit, onAttach: () -> Unit) {
    val input = rememberTextFieldState()
    var preview by remember { mutableStateOf<AttachmentRef?>(null) }
    val context = LocalContext.current

    // Voice input: spoken words are written into the message box (not sent automatically).
    val voice = remember { VoiceInput(context) }
    DisposableEffect(Unit) { onDispose { voice.destroy() } }
    fun startVoice() {
        val before = input.text.toString().trimEnd()
        voice.start(
            onText = { text, _ -> input.setTextAndPlaceCursorAtEnd(if (before.isEmpty()) text else "$before $text") },
            onError = { android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_SHORT).show() },
        )
    }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startVoice()
        else android.widget.Toast.makeText(context, "Voice input needs microphone permission.", android.widget.Toast.LENGTH_SHORT).show()
    }
    val onMic: () -> Unit = {
        when {
            voice.listening -> voice.stop()
            context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> startVoice()
            else -> micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
        }
    }
    val open: (AttachmentRef) -> Unit = { a -> openAttachment(context, a) { preview = it } }
    preview?.let { ImagePreview(it, onDismiss = { preview = null }) }
    val listState = rememberLazyListState()
    val lastText = (vm.items.lastOrNull() as? AssistantItem)?.text?.length ?: 0

    LaunchedEffect(vm.currentId, vm.items.size, lastText) {
        if (vm.items.isNotEmpty()) listState.scrollToItem(vm.items.size - 1)
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Header(vm, onStart, onMenu)
        HorizontalDivider()
        StatusPanel(vm, onStart)
        if (vm.temporary && vm.items.isNotEmpty()) TemporaryPill(vm)
        Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (vm.items.isEmpty() && vm.temporary) {
                item { TemporaryEmptyState() }
            } else if (vm.items.isEmpty() && vm.state == BridgeState.READY) {
                item { EmptyHint() }
            }
            val visible = vm.items.filterNot { it is ToolItem && isMemoryIndex(it) }
            items(visible, key = { it.key }) { item ->
                when (item) {
                    is UserItem -> UserBubble(item, onOpen = open)
                    is AssistantItem -> AssistantText(item)
                    is ToolItem -> {
                        val memory = memoryFile(item)
                        when {
                            memory != null -> MemoryLine(item, memory)
                            isQuietRead(item) -> CompactToolLine(item)
                            else -> ToolCard(item, vm)
                        }
                    }
                    is NoteItem -> NoteLine(item)
                }
            }
            if (vm.busy && vm.items.lastOrNull() !is AssistantItem) {
                item { Working() }
            }
        }
        // Top right of the chat: the temporary-chat toggle (on an empty new chat, and throughout a
        // temporary chat), plus the Save menu once a temporary chat has messages.
        Row(
            Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (vm.state == BridgeState.READY && vm.items.isEmpty()) {
                Surface(
                    shape = CircleShape,
                    color = if (vm.temporary) MaterialTheme.colorScheme.inverseSurface
                    else MaterialTheme.colorScheme.surfaceVariant,
                    shadowElevation = if (vm.temporary) 3.dp else 0.dp,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .clickable(enabled = !vm.busy) { vm.toggleTemporary() }
                        .semantics {
                            contentDescription = if (vm.temporary) "Leave temporary chat" else "Temporary chat"
                        },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        TempChatIcon(
                            color = if (vm.temporary) MaterialTheme.colorScheme.inverseOnSurface
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            size = 22.dp,
                        )
                    }
                }
            }
        }
        }
        if (vm.items.isEmpty() && !vm.temporary && vm.state == BridgeState.READY && !vm.busy) {
            SuggestionRow(onPick = { input.setTextAndPlaceCursorAtEnd(it) })
        }
        AttachmentTray(vm, onOpen = open)
        InputBar(
            state = input,
            temporary = vm.temporary,
            enabled = vm.state == BridgeState.READY,
            busy = vm.busy,
            canSend = input.text.isNotBlank() || vm.pendingAttachments.isNotEmpty(),
            onAttach = onAttach,
            onPastedUris = { vm.addPastedUris(it) },
            listening = voice.listening,
            onMic = onMic,
            onSend = { vm.send(input.text.toString()); input.clearText() },
            onStop = { vm.cancel() },
        )
    }
}

@Composable
private fun Header(vm: AgentViewModel, onStart: () -> Unit, onMenu: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onMenu) { Icon(AppIcons.Menu, contentDescription = "Chats") }
        Column(Modifier.weight(1f).padding(start = 4.dp)) {
            Text("PhoneAgent", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(2.dp))
            val dot = when (vm.state) {
                BridgeState.READY -> Color(0xFF3DDC84)
                BridgeState.STARTING -> Color(0xFFF0A35E)
                BridgeState.ERROR -> MaterialTheme.colorScheme.error
                BridgeState.STOPPED -> MaterialTheme.colorScheme.outline
            }
            var pickModel by remember { mutableStateOf(false) }
            val ready = vm.state == BridgeState.READY
            // The model as a chip: tap it to switch models.
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.clip(CircleShape).clickable(enabled = ready && !vm.busy) { pickModel = true },
            ) {
                Row(
                    Modifier.padding(start = 8.dp, end = 6.dp, top = 3.dp, bottom = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(7.dp).background(dot, CircleShape))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        when (vm.state) {
                            BridgeState.READY -> vm.model ?: vm.modelChoice ?: "Default model"
                            BridgeState.STARTING -> "Starting…"
                            BridgeState.ERROR -> "Problem"
                            BridgeState.STOPPED -> "Stopped"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (ready) {
                        Icon(AppIcons.ArrowDown, contentDescription = "Change model", Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSecondaryContainer)
                    }
                }
            }
            if (pickModel) ModelDialog(vm, onDismiss = { pickModel = false })
        }
        if (vm.state == BridgeState.READY) {
            var confirmStop by remember { mutableStateOf(false) }
            OutlinedButton(onClick = { confirmStop = true }) { Text("Stop") }
            if (confirmStop) {
                AlertDialog(
                    onDismissRequest = { confirmStop = false },
                    title = { Text("Stop PhoneAgent?") },
                    text = {
                        Text(
                            "This stops Claude Code and closes Termux completely, " +
                                "including any Termux windows you have open. Your conversation is kept."
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = { confirmStop = false; vm.stop() }) { Text("Stop") }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmStop = false }) { Text("Cancel") }
                    },
                )
            }
        } else {
            Button(onClick = onStart, enabled = vm.state != BridgeState.STARTING) { Text("Start") }
        }
    }
}

/** Floating ⋮ shown only in a temporary chat; its one option keeps the chat. */
@Composable
private fun TempChatMenu(vm: AgentViewModel, modifier: Modifier = Modifier) {
    // Shown next to the temporary-chat toggle in the top right of the chat.
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.size(34.dp).clip(CircleShape).clickable { open = true },
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(AppIcons.MoreVert, contentDescription = "Temporary chat options",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text("Save chat") },
                leadingIcon = { Icon(AppIcons.Add, contentDescription = null, Modifier.size(20.dp)) },
                enabled = !vm.busy && vm.items.isNotEmpty(),
                onClick = { open = false; vm.saveTemporary() },
            )
        }
    }
}

/** Slim reminder shown once a temporary chat has messages. */
@Composable
private fun TemporaryPill(vm: AgentViewModel) {
    Box(Modifier.fillMaxWidth().padding(top = 8.dp, end = 12.dp), contentAlignment = Alignment.Center) {
        // The ⋮ (Save chat) sits at the end of the same line as the pill.
        TempChatMenu(vm, Modifier.align(Alignment.CenterEnd))
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.tertiaryContainer) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                TempChatIcon(color = MaterialTheme.colorScheme.onTertiaryContainer, size = 15.dp)
                Spacer(Modifier.width(6.dp))
                Text("Temporary · deleted when you leave", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onTertiaryContainer)
            }
        }
    }
}

/** What an empty temporary chat shows instead of the usual hint. */
@Composable
private fun TemporaryEmptyState() {
    Column(
        Modifier.fillMaxWidth().padding(top = 96.dp, start = 24.dp, end = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        TempChatIcon(color = MaterialTheme.colorScheme.onSurfaceVariant, size = 56.dp)
        Spacer(Modifier.height(16.dp))
        Text("Temporary chat", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(
            "Not saved to your chats or Claude's memory. The chat and its attachments are deleted when you leave it.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun SettingsDialog(vm: AgentViewModel, onDismiss: () -> Unit, onOpenSetup: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Settings") },
        text = {
            Column {
                Text("Setup", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    "Check Termux, Linux, Claude Code and sign-in, and fix anything missing.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = { onDismiss(); onOpenSetup() }) { Text("Open setup") }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text("Theme", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                ThemeMode.entries.forEach { mode ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { vm.chooseTheme(mode) }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = vm.themeMode == mode, onClick = null)
                        Spacer(Modifier.width(8.dp))
                        Text(mode.label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
private fun ModelDialog(vm: AgentViewModel, onDismiss: () -> Unit) {
    LaunchedEffect(Unit) { vm.loadModels(refresh = false) }
    val selected = vm.modelChoice ?: "default"
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Model") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (vm.modelsLoading && vm.modelOptions.isEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        Text("Loading models…", style = MaterialTheme.typography.bodyMedium)
                    }
                } else if (vm.modelOptions.isEmpty()) {
                    Text(vm.modelsError ?: "Couldn't get the model list. Tap Refresh to try again.",
                        style = MaterialTheme.typography.bodyMedium)
                } else {
                    // Refreshing: keep the list visible with a thin progress bar on top.
                    if (vm.modelsLoading) {
                        LinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = 8.dp))
                    }
                    vm.modelOptions.forEach { m ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { vm.chooseModel(m); onDismiss() }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = selected == m.value, onClick = null)
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text(m.name, style = MaterialTheme.typography.bodyLarge)
                                if (m.description.isNotBlank()) {
                                    Text(m.description, style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (vm.modelsFromClaude) "The models your plan offers right now."
                        else "Model families: each always uses its newest version.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        dismissButton = {
            TextButton(onClick = { vm.loadModels(refresh = true) }, enabled = !vm.modelsLoading) { Text("Refresh") }
        },
    )
}

@Composable
private fun StatusPanel(vm: AgentViewModel, onStart: () -> Unit) {
    when (vm.state) {
        BridgeState.READY -> AdbPanel(vm)
        BridgeState.STARTING -> Row(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(12.dp))
            Text(vm.statusText, style = MaterialTheme.typography.bodyMedium)
        }
        BridgeState.STOPPED, BridgeState.ERROR -> Card(
            Modifier.fillMaxWidth().padding(12.dp),
            colors = CardDefaults.cardColors(
                containerColor = if (vm.state == BridgeState.ERROR) MaterialTheme.colorScheme.errorContainer
                else MaterialTheme.colorScheme.surfaceVariant,
            ),
        ) {
            Column(Modifier.padding(16.dp)) {
                Text(vm.statusText, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                Text(
                    "Before starting: be on Wi-Fi and turn on Wireless debugging (Developer options).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (vm.state == BridgeState.ERROR) {
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = onStart) { Text("Try again") }
                }
            }
        }
    }
}

@Composable
private fun AdbPanel(vm: AgentViewModel) {
    var port by rememberSaveable { mutableStateOf("") }
    val connected = vm.adbDevices.isNotEmpty()
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                when {
                    vm.adbChecking -> "ADB: connecting…"
                    connected -> "ADB: connected (${vm.adbDevices.joinToString()})"
                    else -> "ADB: not connected"
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (connected || vm.adbChecking) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.error,
                modifier = Modifier.weight(1f),
            )
            if (!connected && !vm.adbChecking && !vm.pairing) {
                TextButton(onClick = { vm.connectAdb(null) }) { Text("Retry") }
            }
        }
        if (vm.pairing) {
            PairingSteps(vm)
        } else if (!connected && !vm.adbChecking) {
            vm.adbMessage?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val context = LocalContext.current
            val notifyPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
                vm.startPairing() // without the notification the app's own code box (below) still works
            }
            val pair = {
                if (android.os.Build.VERSION.SDK_INT >= 33 &&
                    context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) notifyPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                else vm.startPairing()
            }
            Spacer(Modifier.height(4.dp))
            if (vm.adbNeedsPairing) {
                Button(onClick = pair) { Text("Pair") }
            } else {
                OutlinedButton(onClick = pair) { Text("Pair") }
            }
            var manual by rememberSaveable { mutableStateOf(false) }
            TextButton(onClick = { manual = !manual }, contentPadding = PaddingValues(0.dp)) {
                Text(if (manual) "Hide manual options" else "Enter the port yourself")
            }
            if (manual) {
                Text(
                    "Already paired? Enter the port shown at the top of Settings → Developer options → Wireless debugging:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = port,
                        onValueChange = { port = it.filter(Char::isDigit).take(5) },
                        placeholder = { Text("Port") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { vm.connectAdb(port) }, enabled = port.isNotEmpty()) { Text("Connect") }
                }
                Spacer(Modifier.height(8.dp))
                ManualPairing(vm)
            }
        }
    }
    HorizontalDivider()
}

/** While pairing: what to do in Settings, and a code box in the app as a fallback. */
@Composable
private fun PairingSteps(vm: AgentViewModel) {
    val context = LocalContext.current
    val hint = MaterialTheme.colorScheme.onSurfaceVariant
    Text(
        "1. In Wireless debugging, tap \u201cPair device with pairing code\u201d and keep that screen open.\n" +
            "2. Pull down the notification shade and type the 6-digit code into PhoneAgent's notification.",
        style = MaterialTheme.typography.bodySmall,
        color = hint,
    )
    vm.pairingStatus?.let {
        Spacer(Modifier.height(4.dp))
        Text(it, style = MaterialTheme.typography.bodySmall)
    }
    Row {
        TextButton(onClick = { AdbPairing.openWirelessDebugging(context) }) { Text("Open Wireless debugging") }
        TextButton(onClick = vm::cancelPairing) { Text("Cancel") }
    }
    Text(
        "No notification? Use split screen with Settings and enter the code here:",
        style = MaterialTheme.typography.bodySmall,
        color = hint,
    )
    ManualPairing(vm)
}

/** Pairing port and code typed in the app (for when the notification can't be used). */
@Composable
private fun ManualPairing(vm: AgentViewModel) {
    var pairPort by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    val found = vm.pairingPort
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (found == null) {
            OutlinedTextField(
                value = pairPort,
                onValueChange = { pairPort = it.filter(Char::isDigit).take(5) },
                placeholder = { Text("Pairing port") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
        }
        OutlinedTextField(
            value = code,
            onValueChange = { code = it.filter(Char::isDigit).take(6) },
            placeholder = { Text("Code") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        val portToUse = found?.toString() ?: pairPort
        Button(
            onClick = { vm.pairAdb(portToUse, code, AdbPairing.connectPort) },
            enabled = portToUse.isNotEmpty() && code.length == 6 && !vm.adbChecking,
        ) { Text("Pair") }
    }
}

@Composable
private fun EmptyHint() {
    Column(Modifier.fillMaxWidth().padding(top = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("Ask Claude about your phone", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text(
            "Every command waits for your approval.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

/** Example questions just above the message box; tapping one fills the box to edit or send. */
@Composable
private fun SuggestionRow(onPick: (String) -> Unit) {
    val suggestions = listOf(
        "Why is my storage full?",
        "Which apps use the most battery?",
        "What's using my RAM right now?",
        "Check the camera log",
    )
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        suggestions.forEach { s ->
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.clip(RoundedCornerShape(18.dp)).clickable { onPick(s) },
            ) {
                Text(s, style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp))
            }
        }
    }
}

@Composable
private fun UserBubble(item: UserItem, onOpen: (AttachmentRef) -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        if (item.attachments.isNotEmpty()) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                item.attachments.forEach { a ->
                    AttachmentTile(a.name, a.isImage, a.thumb, 96.dp, onClick = { onOpen(a) })
                }
            }
            if (item.text.isNotBlank()) Spacer(Modifier.height(6.dp))
        }
        if (item.text.isNotBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp),
                modifier = Modifier.widthIn(max = 320.dp),
            ) {
                SelectionContainer { Text(item.text, Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) }
            }
        }
    }
}

@Composable
private fun AttachmentTray(vm: AgentViewModel, onOpen: (AttachmentRef) -> Unit) {
    if (vm.pendingAttachments.isEmpty() && vm.uploadStatus == null) return
    HorizontalDivider()
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        vm.uploadStatus?.let {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 6.dp)) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            vm.pendingAttachments.forEach { a ->
                Box {
                    AttachmentTile(a.name, a.isImage, a.thumb, 64.dp, onClick = {
                        onOpen(AttachmentRef(a.name, a.size, a.uri.toString(), a.thumb, a.mime))
                    })
                    if (vm.uploadStatus == null) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.inverseSurface,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(2.dp)
                                .size(20.dp)
                                .clickable { vm.removeAttachment(a) },
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(AppIcons.Close, contentDescription = "Remove", Modifier.size(14.dp),
                                    tint = MaterialTheme.colorScheme.inverseOnSurface)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** A square tile: the image's thumbnail, or the file's extension for other files. */
@Composable
private fun AttachmentTile(name: String, isImage: Boolean, thumb: String?, size: Dp, onClick: () -> Unit) {
    val bitmap by produceState<android.graphics.Bitmap?>(null, thumb) {
        value = thumb?.let { withContext(Dispatchers.IO) { android.graphics.BitmapFactory.decodeFile(it) } }
    }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.size(size).clickable(onClick = onClick),
    ) {
        val b = bitmap
        if (isImage && b != null) {
            Image(b.asImageBitmap(), contentDescription = name, contentScale = ContentScale.Crop)
        } else {
            Column(
                Modifier.padding(6.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(if (isImage) AppIcons.Image else AppIcons.Document, contentDescription = null,
                    Modifier.size(if (size > 80.dp) 28.dp else 20.dp), tint = MaterialTheme.colorScheme.primary)
                Text(
                    name.substringAfterLast('.', "FILE").uppercase().take(5),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (size > 80.dp) {
                    Text(name, style = MaterialTheme.typography.labelSmall, maxLines = 2,
                        overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                }
            }
        }
    }
}

/** Full-screen image preview; tap anywhere to close. */
@Composable
private fun ImagePreview(a: AttachmentRef, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val bitmap by produceState<android.graphics.Bitmap?>(null, a) {
        value = withContext(Dispatchers.IO) {
            a.uri?.let { decodeScaled(context.contentResolver, Uri.parse(it), 2048) }
                ?: a.thumb?.let { android.graphics.BitmapFactory.decodeFile(it) }
        }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            Modifier.fillMaxSize().background(Color.Black).clickable(onClick = onDismiss),
            contentAlignment = Alignment.Center,
        ) {
            val b = bitmap
            if (b != null) {
                Image(b.asImageBitmap(), contentDescription = a.name, contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize())
            } else {
                CircularProgressIndicator()
            }
            Text(a.name, color = Color.White, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.align(Alignment.BottomCenter).padding(24.dp))
        }
    }
}

/** Images open in the full-screen preview; other files in the phone's viewer app. */
private fun openAttachment(context: android.content.Context, a: AttachmentRef, showImage: (AttachmentRef) -> Unit) {
    if (a.isImage) {
        showImage(a)
        return
    }
    val uri = a.uri ?: return
    try {
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(Uri.parse(uri), a.mime ?: "*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        )
    } catch (e: Exception) {
        android.widget.Toast.makeText(context, "No app on this phone can open ${a.name}", android.widget.Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun AssistantText(item: AssistantItem) {
    MarkdownText(item.text, modifier = Modifier.padding(horizontal = 4.dp))
}

@Composable
private fun ToolCard(item: ToolItem, vm: AgentViewModel) {
    var expanded by rememberSaveable(item.key) { mutableStateOf(false) }
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    when (item.name) {
                        "Write", "Edit", "NotebookEdit" -> AppIcons.Edit
                        "WebSearch", "WebFetch" -> AppIcons.Search
                        else -> AppIcons.Terminal
                    },
                    contentDescription = null,
                    Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    when (item.name) {
                        "Bash" -> "Run command"
                        "Write" -> "Write file"
                        "Edit" -> "Edit file"
                        "WebFetch" -> "Open web page"
                        "WebSearch" -> "Search the web"
                        else -> item.name
                    },
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                val light = MaterialTheme.colorScheme.background.luminance() > 0.5f
                val (label, color) = when (item.approval) {
                    Approval.WAITING -> "Waiting for you" to (if (light) Color(0xFFA15200) else Color(0xFFF0A35E))
                    Approval.ALLOWED -> "Allowed" to (if (light) Color(0xFF1B7A3A) else Color(0xFF3DDC84))
                    Approval.DENIED -> "Denied" to MaterialTheme.colorScheme.error
                    Approval.NONE -> "" to Color.Unspecified
                }
                if (label.isNotEmpty()) {
                    Surface(shape = CircleShape, color = color.copy(alpha = 0.15f)) {
                        Text(label, style = MaterialTheme.typography.labelSmall, color = color,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp))
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            // The command itself, in its own inset block.
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.background.copy(alpha = 0.6f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    item.summary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    maxLines = 8,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(10.dp),
                )
            }
            if (item.approval == Approval.WAITING) {
                Spacer(Modifier.height(12.dp))
                Row {
                    OutlinedButton(
                        onClick = { vm.answer(item, false) },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.weight(1f),
                    ) { Text("Deny") }
                    Spacer(Modifier.width(10.dp))
                    Button(onClick = { vm.answer(item, true) }, modifier = Modifier.weight(1f)) { Text("Allow") }
                }
            }
            item.result?.let { result ->
                Spacer(Modifier.height(8.dp))
                HorizontalDivider()
                Spacer(Modifier.height(6.dp))
                val lines = result.lines()
                val long = lines.size > 6 || result.length > 400
                Text(
                    if (expanded || !long) result else lines.take(6).joinToString("\n").take(400) + " …",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    color = if (item.isError) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clickable(enabled = long) { expanded = !expanded },
                )
                if (long) {
                    Text(
                        if (expanded) "Show less" else "Show all",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 4.dp).clickable { expanded = !expanded },
                    )
                }
            }
        }
    }
}

/**
 * Claude Code keeps its long-term memory as small notes under
 * ~/.claude/projects/<project>/memory/. Returns the note's file name when this
 * tool call only reads or writes such a note, so it can be shown as one quiet
 * line. Anything waiting for approval always gets the full card.
 */
private fun memoryFile(item: ToolItem): String? {
    if (item.name !in setOf("Read", "Write", "Edit")) return null
    if (item.approval == Approval.WAITING) return null
    val path = item.summary
    if (!path.contains("/.claude/") || !path.contains("/memory/")) return null
    return path.substringAfterLast('/')
}

/** MEMORY.md is just the index of notes: bookkeeping, not worth showing. */
private fun isMemoryIndex(item: ToolItem) = memoryFile(item)?.equals("MEMORY.md", ignoreCase = true) == true

@Composable
private fun MemoryLine(item: ToolItem, file: String) {
    val topic = file.removeSuffix(".md").replace('-', ' ').replace('_', ' ')
    val text = when {
        item.name == "Read" && item.isError -> "Checked memory: $topic"
        item.name == "Read" -> "Recalled from memory: $topic"
        item.isError -> "Couldn't save to memory: $topic"
        else -> "Saved to memory: $topic"
    }
    ActivityLine(AppIcons.Memory, text, isError = false)
}

/** A small icon and one line of grey text: Claude's quiet background steps. */
@Composable
private fun ActivityLine(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String,
    isError: Boolean,
    modifier: Modifier = Modifier,
) {
    val color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Row(modifier.padding(horizontal = 4.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, Modifier.size(16.dp), tint = color)
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, color = color, maxLines = 1,
            overflow = TextOverflow.Ellipsis)
    }
}

/** Tools that only look at things; shown as one line unless they need approval. */
private fun isQuietRead(item: ToolItem) =
    item.name in setOf("Read", "Glob", "Grep", "LS") && item.approval != Approval.WAITING

/** One quiet line for a read or search; tap it to see the full path and the result. */
@Composable
private fun CompactToolLine(item: ToolItem) {
    var expanded by rememberSaveable(item.key) { mutableStateOf(false) }
    val file = item.summary.substringAfterLast('/')
    val (icon, label) = when {
        item.name == "Read" && item.summary.contains("/attachments/") -> AppIcons.Image to "Looked at your attachment: $file"
        item.name == "Read" -> AppIcons.Document to "Read file: $file"
        else -> AppIcons.Search to "Searched for: ${item.summary}"
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable { expanded = !expanded },
    ) {
        ActivityLine(icon, label + if (item.isError) "  (failed)" else "", isError = item.isError)
        if (expanded) {
            Text(
                item.summary + (item.result?.takeIf { it.isNotBlank() }?.let { "\n\n" + it.take(2000) } ?: ""),
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, start = 22.dp),
            )
        }
    }
}

@Composable
private fun NoteLine(item: NoteItem) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = if (item.isError) MaterialTheme.colorScheme.errorContainer
            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
        ) {
            Text(
                item.text,
                style = MaterialTheme.typography.labelMedium,
                color = if (item.isError) MaterialTheme.colorScheme.onErrorContainer
                else MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun Working() {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(4.dp)) {
        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(8.dp))
        Text("Claude is working…", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun InputBar(
    state: TextFieldState,
    temporary: Boolean,
    enabled: Boolean,
    busy: Boolean,
    canSend: Boolean,
    onAttach: () -> Unit,
    onPastedUris: (List<Uri>) -> Unit,
    listening: Boolean,
    onMic: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    // One rounded composer: attach on the left, the text, a round send/stop button on the right.
    Surface(
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Row(
            Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            IconButton(onClick = onAttach, enabled = enabled && !busy) {
                Icon(AppIcons.Attach, contentDescription = "Attach files",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextField(
                state = state,
                enabled = enabled,
                placeholder = {
                    Text(
                        when {
                            !enabled -> "Start the bridge first"
                            temporary -> "Temporary chat…"
                            else -> "Message Claude…"
                        }
                    )
                },
                lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 6),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    disabledContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    disabledIndicatorColor = Color.Transparent,
                ),
                // Accept images and files pasted or inserted from the keyboard (e.g. Gboard's clipboard).
                modifier = Modifier.weight(1f).contentReceiver { content ->
                    val uris = mutableListOf<Uri>()
                    val rest = content.consume { item -> item.uri?.let { uris.add(it); true } ?: false }
                    if (uris.isNotEmpty()) onPastedUris(uris)
                    rest
                },
            )
            if (!busy) {
                // Mic: lit up while listening; tap again to stop.
                IconButton(
                    onClick = onMic,
                    enabled = enabled,
                    colors = if (listening) IconButtonDefaults.iconButtonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ) else IconButtonDefaults.iconButtonColors(
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                    modifier = Modifier.padding(vertical = 4.dp),
                ) {
                    Icon(AppIcons.Mic, contentDescription = if (listening) "Stop listening" else "Speak")
                }
            }
            if (busy) {
                FilledIconButton(onClick = onStop, modifier = Modifier.padding(4.dp)) {
                    Icon(AppIcons.Stop, contentDescription = "Stop Claude", Modifier.size(18.dp))
                }
            } else {
                FilledIconButton(onClick = onSend, enabled = enabled && canSend, modifier = Modifier.padding(4.dp)) {
                    Icon(AppIcons.Send, contentDescription = "Send", Modifier.size(20.dp))
                }
            }
        }
    }
}
