package com.mountaincrab.crabdo.agent

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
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
import androidx.compose.ui.platform.LocalView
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
import kotlinx.coroutines.delay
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
    val voicePauseSeconds by vm.voicePauseSeconds.collectAsStateWithLifecycle(initialValue = null)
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
    var speechAvailable by remember { mutableStateOf<Boolean?>(null) }
    val speaker = remember {
        TextToSpeech(context.applicationContext) { speechAvailable = it == TextToSpeech.SUCCESS }
    }
    val chime = remember { runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 45) }.getOrNull() }
    var playbackId by remember { mutableStateOf<String?>(null) }
    var spokenText by remember { mutableStateOf("") }
    var overlap by remember { mutableStateOf(false) }
    var queuedSpeech by remember { mutableStateOf<String?>(null) }
    var openFollowUp by remember { mutableStateOf(false) }
    var pendingMic by remember { mutableStateOf(false) }
    var followUp by remember { mutableStateOf(false) }
    val view = LocalView.current
    DisposableEffect(view, vm.voiceSessionActive) {
        val keepScreenOn = view.keepScreenOn
        if (vm.voiceSessionActive) view.keepScreenOn = true
        onDispose { view.keepScreenOn = keepScreenOn }
    }

    fun endVoiceSession() {
        queuedSpeech = null
        overlap = false
        vm.endVoiceSession()
        pendingMic = false
        openFollowUp = false
        input.stop()
    }

    fun stopPlayback() {
        playbackId = null
        openFollowUp = false
        speaker.stop()
    }

    DisposableEffect(speaker) {
        val main = Handler(Looper.getMainLooper())
        fun finish(id: String?, success: Boolean) {
            main.post {
                if (id != null && playbackId == id) {
                    playbackId = null
                    if (success) {
                        if (vm.voiceSessionActive && !input.listening && !pendingMic) openFollowUp = true
                    }
                    else {
                        endVoiceSession()
                        vm.decide(false)
                    }
                }
            }
        }
        speaker.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                main.post {
                    if (utteranceId != null && playbackId == utteranceId && vm.voiceSessionActive &&
                        vm.confirmation == null && resumed && android.os.Build.VERSION.SDK_INT >= 33) {
                        followUp = true
                        pendingMic = true
                    }
                }
            }
            override fun onDone(utteranceId: String?) = finish(utteranceId, true)
            override fun onError(utteranceId: String?) = finish(utteranceId, false)
        })
        onDispose {
            main.removeCallbacksAndMessages(null)
            speaker.shutdown()
            chime?.release()
        }
    }

    LifecycleResumeEffect(Unit) {
        resumed = true
        onPauseOrDispose {
            resumed = false
            endVoiceSession()
            stopPlayback()
            vm.decide(false)
        }
    }

    fun play(text: String, id: String) {
        spokenText = text
        playbackId = id
        if (speaker.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.ERROR) {
            playbackId = null
            endVoiceSession()
            vm.decide(false)
        }
    }

    val confirmation = vm.confirmation
    val speakConfirmation = confirmation?.takeIf { vm.voiceSessionActive }
    val replyToSpeak = vm.replyToSpeak
    LaunchedEffect(replyToSpeak?.messageId, speakConfirmation, speechAvailable, resumed) {
        if (!resumed || speechAvailable == null) return@LaunchedEffect
        if (speechAvailable == false && vm.voiceSessionActive) {
            endVoiceSession()
            input.error = "Spoken replies are unavailable on this device."
        }
        if (speechAvailable == true && speakConfirmation != null) {
            play(speakConfirmation, "confirm-${java.util.UUID.randomUUID()}")
        } else if (replyToSpeak != null) {
            if (speechAvailable == true) play(replyToSpeak.text, replyToSpeak.messageId)
            vm.markReplySpoken(replyToSpeak.messageId)
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            vm.beginVoiceSession()
            followUp = false
            pendingMic = true
        } else input.error = "Microphone access denied. You can type below."
    }

    fun listenNow() {
        if (vm.busy) return
        stopPlayback()
        keyboard?.hide()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED) {
            vm.beginVoiceSession()
            followUp = false
            pendingMic = true
        } else permission.launch(Manifest.permission.RECORD_AUDIO)
    }

    fun submit(outgoing: String, fromVoice: Boolean = false) {
        if (vm.busy || outgoing.isBlank()) return
        if (!fromVoice) endVoiceSession()
        stopPlayback()
        input.stop()
        input.error = ""
        val preserveDraft = fromVoice && draft.isNotBlank()
        if (!preserveDraft) edit(outgoing)
        vm.send(outgoing, fromVoice) {
            // The request may have crossed a rotation or the user may already be typing.
            if (!preserveDraft && prefs.getString(vm.uid, "") == outgoing) edit("")
        }
    }

    // The final database sync can still be running when the user interrupts.
    LaunchedEffect(queuedSpeech, vm.busy, resumed, vm.voiceSessionActive) {
        val next = queuedSpeech
        if (next != null && !vm.busy && resumed && vm.voiceSessionActive) {
            queuedSpeech = null
            submit(next, fromVoice = true)
        }
    }
    LaunchedEffect(input.partial, overlap) {
        if (overlap && playbackId != null && input.partial.isNotBlank() &&
            !soundsLikePlayback(input.partial, spokenText)) stopPlayback()
    }
    LaunchedEffect(openFollowUp, vm.busy, confirmation, resumed, vm.voiceSessionActive) {
        if (openFollowUp && resumed && vm.voiceSessionActive && (!vm.busy || confirmation != null)) {
            openFollowUp = false
            followUp = true
            pendingMic = true
        }
    }
    LaunchedEffect(resumed, pendingMic, voicePauseSeconds) {
        if (!resumed) return@LaunchedEffect
        if (!launched) {
            launched = true
            if (listen) {
                listenNow()
                return@LaunchedEffect
            }
            focus.requestFocus()
            keyboard?.show()
        }
        if (pendingMic && vm.voiceSessionActive) {
            // A shortcut can start listening before DataStore has loaded the saved delay.
            val pauseSeconds = voicePauseSeconds ?: return@LaunchedEffect
            pendingMic = false
            val question = vm.confirmation
            val duringReply = playbackId != null && question == null
            overlap = duringReply
            fun retryAfterPlayback() {
                overlap = false
                input.error = ""
                // If the speaker is still active, its completion callback reopens the mic.
                if (playbackId == null && vm.voiceSessionActive) openFollowUp = true
            }
            input.start(
                followUp,
                duringPlayback = { playbackId != null && question == null },
                isEcho = { duringReply && soundsLikePlayback(it, spokenText) },
                pauseMillis = pauseSeconds * 1_000L,
                confirmation = question != null,
                onFailure = {
                    if (duringReply) retryAfterPlayback()
                    else {
                        endVoiceSession()
                        if (question != null) vm.decide(false)
                    }
                }
            ) { transcript ->
                if (question != null) {
                    if (vm.confirmation == question) {
                        val answer = transcript.trim().trimEnd('.', '!', '?').lowercase()
                        val approved = answer in setOf("yes", "confirm", "go ahead")
                        if (!approved && answer !in setOf("no", "cancel")) {
                            endVoiceSession()
                            input.error = "I didn’t hear a clear yes. The change was cancelled."
                        }
                        vm.decide(approved)
                    }
                } else {
                    // A follow-up is its own utterance. Preserve any unrelated text draft.
                    stopPlayback()
                    overlap = false
                    queuedSpeech = transcript.trim().take(4000)
                }
            }
        }
    }

    LaunchedEffect(input.ready) {
        if (input.ready && followUp && !input.speechStarted && vm.voiceSessionActive) {
            chime?.startTone(ToneGenerator.TONE_PROP_BEEP, 110)
        }
    }
    LaunchedEffect(input.listening, input.ready, input.speechStarted, playbackId) {
        if (playbackId != null) return@LaunchedEffect
        if (input.listening && !input.speechStarted) {
            delay(if (input.ready) 8_000L else 12_000L)
            if (input.listening && !input.speechStarted) {
                endVoiceSession()
                vm.decide(false)
            }
        }
    }

    fun send() = submit(text)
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
                    IconButton(onClick = { endVoiceSession(); stopPlayback(); clear = true }, enabled = !vm.busy) {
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
                            ListeningStatus(input.sendAt)
                            LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 10.dp))
                            Row {
                                TextButton(onClick = { endVoiceSession(); stopPlayback(); vm.decide(false) }) { Text("Stop") }
                                TextButton(onClick = {
                                    edit(text)
                                    stopPlayback()
                                    endVoiceSession()
                                    vm.decide(false)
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
                    TextButton(onClick = { endVoiceSession(); stopPlayback(); vm.stop() }) { Text("Stop") }
                }
                if (!vm.busy && !input.listening && playbackId != null) {
                    TextButton(onClick = { endVoiceSession(); stopPlayback() }) { Text("Stop speaking") }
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
                        endVoiceSession()
                        input.error = ""
                        edit(it)
                    }, modifier = Modifier.weight(1f).focusRequester(focus), maxLines = 5,
                        placeholder = { Text(if (vm.busy) "Draft your next message" else "Message Crabban") },
                        shape = RoundedCornerShape(24.dp),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { send() }),
                        trailingIcon = {
                            IconButton(
                                enabled = input.listening || !vm.busy,
                                onClick = { if (input.listening) { endVoiceSession(); stopPlayback() } else listenNow() }
                            ) {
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
                Text("How can I help?", style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(8.dp))
                Text("Try “What’s on my Home board?” or “Remind me to call the dentist tomorrow at 9 am.”")
                Spacer(Modifier.height(12.dp))
                Text("Sent messages and relevant reminders, boards, tasks and subtasks go to Gemini. History syncs to your account. Your speech service may use the network.",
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
                }
            }
        }
    }
    confirmation?.let { question ->
        fun answer(approved: Boolean) {
            input.stop()
            pendingMic = false
            stopPlayback()
            vm.decide(approved)
        }
        AlertDialog(onDismissRequest = { answer(false) }, title = { Text("Confirm reminder") },
            text = { Text(question) },
            confirmButton = { TextButton(onClick = { answer(true) }) { Text("Change") } },
            dismissButton = { TextButton(onClick = { answer(false) }) { Text("Cancel") } })
    }
    if (clear) AlertDialog(onDismissRequest = { clear = false },
        title = { Text("Clear this conversation?") },
        text = { Text("Deletes this history on all your devices. Your reminders and tasks will stay.") },
        confirmButton = { TextButton(onClick = { clear = false; edit(""); vm.clear() }) { Text("Clear history") } },
        dismissButton = { TextButton(onClick = { clear = false }) { Text("Cancel") } })
}

@Composable
private fun ListeningStatus(sendAt: Long?) {
    var label by remember(sendAt) { mutableStateOf("Listening…") }
    LaunchedEffect(sendAt) {
        if (sendAt == null) return@LaunchedEffect
        // Avoid flashing a countdown between words.
        delay(500)
        while (true) {
            val remaining = sendAt - SystemClock.uptimeMillis()
            if (remaining <= 0) break
            val seconds = (remaining + 999) / 1000
            label = "Sending in ${seconds}s…"
            delay(remaining - (seconds - 1) * 1000)
        }
        label = "Finishing…"
    }
    Text(label, style = MaterialTheme.typography.titleMedium)
}

private fun String.prettyJson(): String = runCatching {
    when (trim().firstOrNull()) {
        '{' -> org.json.JSONObject(this).toString(2)
        '[' -> org.json.JSONArray(this).toString(2)
        else -> this
    }
}.getOrDefault(this)

// Reject fragments of the reply that leak through the device echo canceller.
private fun soundsLikePlayback(transcript: String, reply: String): Boolean {
    fun words(text: String) = text.lowercase().split(Regex("""[^\p{L}\p{N}]+""")).filter { it.isNotEmpty() }
    val heard = words(transcript)
    val spoken = words(reply)
    if (heard.isEmpty()) return true
    if (heard.size <= 3) return spoken.windowed(heard.size).any { it == heard }
    return heard.count { it in spoken } * 4 >= heard.size * 3
}
