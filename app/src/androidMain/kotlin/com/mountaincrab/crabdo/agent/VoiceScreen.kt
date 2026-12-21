package com.mountaincrab.crabdo.agent

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.AddToHomeScreen
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import com.mountaincrab.crabdo.data.model.SyncStatus
import com.mountaincrab.crabdo.ui.navigation.Screen
import com.mountaincrab.crabdo.widget.pinVoice
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun VoiceActions(nav: NavController) {
    IconButton(onClick = { nav.navigate(Screen.Voice.createRoute(false)) }) {
        Icon(Icons.Default.ChatBubbleOutline, "Type to Crabban")
    }
    IconButton(onClick = { nav.navigate(Screen.Voice.createRoute(true)) }) {
        Icon(Icons.Default.Mic, "Talk to Crabban", tint = MaterialTheme.colorScheme.primary)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceScreen(listen: Boolean, back: () -> Unit, vm: VoiceViewModel = koinViewModel()) {
    val signedIn by vm.signedIn.collectAsStateWithLifecycle()
    if (!signedIn) {
        LaunchedEffect(Unit) { back() }
        return
    }
    val context = LocalContext.current
    val input = remember { VoiceInput(context) }
    val prefs = remember { context.getSharedPreferences("agent_drafts", Context.MODE_PRIVATE) }
    var draft by remember(vm.uid) { mutableStateOf(prefs.getString(vm.uid, "").orEmpty()) }
    DisposableEffect(prefs, vm.uid) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { source, key ->
            if (key == vm.uid) draft = source.getString(key, "").orEmpty()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    fun edit(text: String) {
        draft = text.take(4000)
        prefs.edit().putString(vm.uid, draft).apply()
    }
    val text = if (input.partial.isBlank()) draft else "$draft ${input.partial}".trim().take(4000)
    val messages by vm.messages.collectAsStateWithLifecycle(emptyList())
    val calls by vm.calls.collectAsStateWithLifecycle(emptyList())
    val active by vm.active.collectAsStateWithLifecycle(emptyList())
    val tools = remember(calls) { calls.associateBy { it.messageId } }
    val list = rememberLazyListState()
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var clear by remember { mutableStateOf(false) }
    var launched by rememberSaveable { mutableStateOf(false) }
    var resumed by remember { mutableStateOf(false) }
    var speakReady by remember { mutableStateOf(false) }
    val speaker = remember { TextToSpeech(context.applicationContext) { speakReady = it == TextToSpeech.SUCCESS } }
    DisposableEffect(Unit) { onDispose { speaker.shutdown() } }
    LifecycleResumeEffect(Unit) {
        resumed = true
        onPauseOrDispose {
            resumed = false
            input.stop()
            speaker.stop()
        }
    }

    var pendingMic by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) pendingMic = true else input.error = "Microphone access denied. You can type below."
    }
    fun listenNow() {
        speaker.stop()
        keyboard?.hide()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED) pendingMic = true
        else permission.launch(Manifest.permission.RECORD_AUDIO)
    }
    fun submit(outgoing: String) {
        if (vm.busy || outgoing.isBlank()) return
        input.stop()
        input.error = ""
        edit(outgoing)
        vm.send(outgoing) {
            // The request may have crossed a rotation or the user may already be typing.
            if (prefs.getString(vm.uid, "") == outgoing) edit("")
        }
    }
    LaunchedEffect(resumed, pendingMic) {
        if (!resumed) return@LaunchedEffect
        if (!launched) {
            launched = true
            if (listen) {
                listenNow()
                return@LaunchedEffect
            } else {
                focus.requestFocus()
                keyboard?.show()
            }
        }
        if (pendingMic) {
            pendingMic = false
            input.start { transcript ->
                val outgoing = "$draft $transcript".trim().take(4000)
                if (vm.busy) edit(outgoing) else submit(outgoing)
            }
        }
    }
    fun send() {
        submit(text)
    }
    LaunchedEffect(messages.lastOrNull()?.messageId, vm.busy) {
        if (messages.isNotEmpty()) list.scrollToItem(messages.lastIndex)
    }

    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                title = { Text("Ask Crabban") },
                navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    IconButton(onClick = {
                        if (!pinVoice(context)) Toast.makeText(context, "Use the Ask Crabban widget on this launcher.",
                            Toast.LENGTH_LONG).show()
                    }) { Icon(Icons.AutoMirrored.Filled.AddToHomeScreen, "Pin voice shortcut") }
                    IconButton(onClick = { input.stop(); clear = true }, enabled = !vm.busy) {
                        Icon(Icons.Default.DeleteOutline, "Clear conversation")
                    }
                }
            )
        },
        bottomBar = {
            Column(Modifier.navigationBarsPadding().padding(horizontal = 14.dp, vertical = 8.dp)) {
                if (input.listening) {
                    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.primaryContainer) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Default.GraphicEq, null, Modifier.size(36.dp))
                            Text("Listening…", style = MaterialTheme.typography.titleMedium)
                            LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 10.dp))
                            Row {
                                TextButton(onClick = { input.stop() }) { Text("Cancel") }
                                TextButton(onClick = {
                                    edit(text)
                                    input.stop()
                                    focus.requestFocus()
                                    keyboard?.show()
                                }) { Text("Edit transcript") }
                            }
                        }
                    }
                }
                if (vm.busy) Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text("Working…", Modifier.weight(1f).padding(start = 10.dp))
                    TextButton(onClick = { vm.stop() }) { Text("Stop") }
                }
                val status = input.error.ifEmpty { vm.notice }.ifEmpty {
                    when {
                        !vm.connected -> "Showing local history. Sending needs a connection."
                        messages.any { it.seq == 0L } -> "Conversation waiting to sync"
                        else -> ""
                    }
                }
                if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(bottom = 6.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(value = text, onValueChange = {
                        input.stop()
                        input.error = ""
                        edit(it)
                    }, modifier = Modifier.weight(1f).focusRequester(focus), maxLines = 5,
                        placeholder = { Text(if (vm.busy) "Draft your next message" else "Message Crabban") },
                        shape = RoundedCornerShape(24.dp),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { send() }),
                        trailingIcon = {
                            IconButton(onClick = { if (input.listening) input.stop() else listenNow() }) {
                                Icon(if (input.listening) Icons.Default.Stop else Icons.Default.Mic,
                                    if (input.listening) "Stop listening" else "Speak")
                            }
                        })
                    FilledIconButton(onClick = { send() }, enabled = text.isNotBlank() && !vm.busy) {
                        Icon(Icons.AutoMirrored.Filled.Send, "Send")
                    }
                }
            }
        }
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), state = list,
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (messages.isEmpty()) item {
                Text("What should I remember?", style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(8.dp))
                Text("Ask about one-off reminders, create one or move it. Try “Remind me to call the dentist tomorrow at 9 am.”")
                Spacer(Modifier.height(12.dp))
                Text("Sent messages and relevant reminders go to Gemini. History syncs to your account. Your speech service may use the network.",
                    style = MaterialTheme.typography.bodySmall)
            }
            items(messages, key = { it.messageId }) { m ->
                val mine = m.role == "user"
                val tool = tools[m.messageId]
                val reminder = active.find { it.id == tool?.entityId }
                Column(Modifier.fillMaxWidth(), horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
                    var toolExpanded by rememberSaveable(m.messageId) { mutableStateOf(false) }
                    Surface(shape = RoundedCornerShape(18.dp), color = when (m.role) {
                        "user" -> MaterialTheme.colorScheme.primary
                        "error" -> MaterialTheme.colorScheme.errorContainer
                        "tool" -> MaterialTheme.colorScheme.surface
                        else -> MaterialTheme.colorScheme.surfaceVariant
                    }, modifier = Modifier
                        .padding(start = if (mine) 38.dp else 0.dp, end = if (mine) 0.dp else 24.dp)
                        .then(if (m.role == "tool") Modifier.clickable { toolExpanded = !toolExpanded } else Modifier)) {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                            if (m.role == "tool") {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Used ${tool?.name ?: "tool"}", Modifier.weight(1f),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Icon(if (toolExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                        if (toolExpanded) "Hide tool details" else "Show tool details",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (toolExpanded) {
                                    Spacer(Modifier.height(8.dp))
                                    Text("Result", style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(tool?.resultJson?.prettyJson() ?: m.text,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface)
                                    if (tool != null && tool.argsJson.isNotBlank()) {
                                        Spacer(Modifier.height(8.dp))
                                        Text("Arguments", style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(tool.argsJson.prettyJson(), style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface)
                                    }
                                }
                            } else {
                                Text(m.text, style = MaterialTheme.typography.bodyLarge,
                                    color = when (m.role) {
                                        "user" -> MaterialTheme.colorScheme.onPrimary
                                        "assistant" -> Color.White
                                        else -> MaterialTheme.colorScheme.onErrorContainer
                                    })
                            }
                            if (tool?.writtenVersion != null && reminder?.agentOperationId == tool.writtenVersion) {
                                if (reminder?.syncStatus == SyncStatus.PENDING) {
                                    Text("Saved on device · waiting to sync", style = MaterialTheme.typography.labelSmall)
                                }
                                if (tool.name == "updateReminder") {
                                    TextButton(onClick = { vm.undo(tool) }, enabled = !vm.busy) { Text("Undo") }
                                }
                            }
                        }
                    }
                    if (m.role == "assistant" && speakReady) {
                        IconButton(onClick = {
                            input.stop()
                            if (speaker.isSpeaking) speaker.stop()
                            else speaker.speak(m.text, TextToSpeech.QUEUE_FLUSH, null, m.messageId)
                        }) { Icon(Icons.AutoMirrored.Filled.VolumeUp, "Read reply aloud or stop") }
                    }
                }
            }
        }
    }
    vm.confirmation?.let { question ->
        AlertDialog(onDismissRequest = { vm.decide(false) }, title = { Text("Confirm reminder") },
            text = { Text(question) },
            confirmButton = { TextButton(onClick = { vm.decide(true) }) { Text("Change") } },
            dismissButton = { TextButton(onClick = { vm.decide(false) }) { Text("Cancel") } })
    }
    if (clear) AlertDialog(onDismissRequest = { clear = false },
        title = { Text("Clear this conversation?") },
        text = { Text("Deletes this history on all your devices. Your reminders will stay.") },
        confirmButton = { TextButton(onClick = { clear = false; edit(""); vm.clear() }) { Text("Clear history") } },
        dismissButton = { TextButton(onClick = { clear = false }) { Text("Cancel") } })
}

private fun String.prettyJson(): String = runCatching {
    when (trim().firstOrNull()) {
        '{' -> org.json.JSONObject(this).toString(2)
        '[' -> org.json.JSONArray(this).toString(2)
        else -> this
    }
}.getOrDefault(this)
