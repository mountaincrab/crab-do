package com.mountaincrab.crabdo.agent

import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.firebase.functions.FirebaseFunctionsException
import com.mountaincrab.crabdo.auth.AuthRepository
import com.mountaincrab.crabdo.data.local.dao.VoiceDao
import com.mountaincrab.crabdo.data.local.entity.*
import com.mountaincrab.crabdo.data.repository.ReminderRepository
import com.mountaincrab.crabdo.util.randomUUID
import com.mountaincrab.crabdo.data.repository.TaskRepository
import com.mountaincrab.crabdo.preferences.UserPreferencesRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex

class VoiceViewModel(
    private val auth: AuthRepository,
    private val dao: VoiceDao,
    private val reminders: ReminderRepository,
    private val sync: VoiceSync,
    private val tasks: TaskRepository,
    private val model: AgentModel,
    preferences: UserPreferencesRepository
) : ViewModel() {
    val voicePauseSeconds = preferences.voicePauseSeconds
    val uid = auth.currentUserId.orEmpty()
    val signedIn = auth.observeAuthState().map { uid.isNotEmpty() && it?.uid == uid }
        .stateIn(viewModelScope, SharingStarted.Eagerly, uid.isNotEmpty())
    val messages = dao.messages(uid)
    val calls = dao.calls(uid)
    val active = reminders.observeOneOffs(uid)
    var busy by mutableStateOf(false)
        private set
    var notice by mutableStateOf("")
        private set
    var replyToSpeak by mutableStateOf<VoiceMessage?>(null)
        private set
    var voiceSessionActive by mutableStateOf(false)
        private set
    var confirmation by mutableStateOf<String?>(null)
        private set
    private var decision: CompletableDeferred<Boolean>? = null
    private var job: Job? = null
    var connected by mutableStateOf(false)
        private set

    init {
        viewModelScope.launch {
            signedIn.collectLatest { valid ->
                if (!valid) {
                    stop()
                    return@collectLatest
                }
                sync.watch(uid).catch { connected = false }.collect { online ->
                    connected = online && runCatching { sync.sync(uid) }.isSuccess
                }
            }
        }
    }

    fun beginVoiceSession() { voiceSessionActive = true }
    fun endVoiceSession() { voiceSessionActive = false }
    fun stop() {
        endVoiceSession()
        job?.cancel()
    }
    fun decide(approved: Boolean) { decision?.complete(approved) }

    private suspend fun confirm(question: String): Boolean {
        val answer = CompletableDeferred<Boolean>()
        decision = answer
        confirmation = question
        return try { answer.await() } finally {
            confirmation = null
            decision = null
        }
    }

    private suspend fun history(thread: VoiceThread): Conversation {
        val tools = calls.first().associateBy { it.messageId }
        val lookupSizes = mutableMapOf<String, Int>()
        val rows = messages.first().filter { it.generation == thread.generation &&
            it.seq > thread.summarizedThroughSeq && it.seq <= thread.lastSeq }.map { m ->
            val tool = tools[m.messageId]?.let {
                // Bound unusually large paged searches without dropping the call/result pair.
                val result = if (it.name in lookupTools) {
                    val size = (lookupSizes[m.turnId] ?: 0) + it.resultJson.length
                    lookupSizes[m.turnId] = size
                    if (size > 24_000) """{"omitted":true,"reason":"Repeat lookup for current results"}"""
                    else it.resultJson
                } else it.resultJson
                RecordedTool(Request(it.name, it.argsJson, it.callId), result)
            }
            Exchange(m.seq, m.turnId, m.role, m.text, tool)
        }
        val prefix = summaryPrefix(rows)
        var summary = thread.summary
        if (prefix.isNotEmpty()) {
            summary = model.ask(Conversation(summary, prefix), "", emptyList(), true)
                .text.take(4000).also { check(it.isNotBlank()) }
            sync.summarize(thread, prefix.last().seq, summary)
        }
        return Conversation(summary, rows.drop(prefix.size))
    }

    fun clear() = start {
        sync.clear(uid)
        notice = "Conversation cleared. Your reminders are unchanged."
    }

    fun send(input: String, fromVoice: Boolean, accepted: () -> Unit) =
        turn(input.trim(), null, fromVoice && voiceSessionActive, accepted)
    fun undo(call: ToolCall) = turn("Undo the change to that reminder.", call, false) {}

    private fun turn(input: String, undo: ToolCall?, voiceSession: Boolean, accepted: () -> Unit) = start {
        if (input.length !in 1..4000) return@start
        val thread = sync.sync(uid)
        connected = true
        val context = if (undo == null) history(thread) else Conversation()
        val turn = randomUUID()
        val tools = ReminderTools(thread, turn, dao, reminders, ::confirm)
        val taskTools = TaskTools(thread, turn, dao, tasks)
        suspend fun append(role: String, text: String, speak: Boolean = role == "assistant") {
            check(auth.currentUserId == uid)
            val message = VoiceMessage(userId = uid, generation = thread.generation,
                turnId = turn, role = role, text = text)
            dao.append(message)
            if (speak) replyToSpeak = message
        }
        append("user", input)
        accepted()
        try {
            val reply = if (undo == null) {
                AgentLoop(model).run(context.copy(voiceSession = voiceSession), input, endVoiceConversation = { call ->
                    endVoiceSession()
                    runCatching {
                        org.json.JSONObject(call.arguments).opt("goodbye") as? String
                    }.getOrNull()?.trim()?.take(200)?.ifBlank { "Okay." } ?: "Okay."
                }) { request, allowWrite ->
                    check(auth.currentUserId == uid)
                    when (request.name) {
                        "listBoards", "listTasks", "createTask", "updateTask",
                        "listSubtasks", "createSubtask", "updateSubtask" -> taskTools.execute(request, allowWrite)
                        else -> tools.execute(request, allowWrite)
                    }
                }
            } else {
                tools.undo(undo)
                "Restored the previous reminder."
            }
            append("assistant", reply)
        } catch (e: Exception) {
            val speakFailure = voiceSessionActive
            endVoiceSession()
            withContext(NonCancellable) {
                if (auth.currentUserId == uid && dao.thread(uid)?.generation == thread.generation) {
                    val saved = messages.first().filter { it.turnId == turn }.mapNotNull { dao.call(uid, it.messageId) }
                        .any { it.status == "saved" }
                    val message = when {
                        saved -> "Saved locally. I couldn’t finish. Check the saved change before retrying."
                        e is CancellationException -> "Stopped without saving a change."
                        undo != null -> "Couldn't undo. Check that the reminder is unchanged and still in the future."
                        e is FirebaseFunctionsException -> when (e.code) {
                            FirebaseFunctionsException.Code.PERMISSION_DENIED -> "This account doesn’t have access to the agent."
                            FirebaseFunctionsException.Code.RESOURCE_EXHAUSTED -> "The model call limit was reached."
                            else -> "The agent service is unavailable. No change was saved."
                        }
                        else -> "I couldn’t complete that request. No change was saved."
                    }
                    append("error", message, speak = speakFailure)
                }
            }
        } finally {
            if (auth.currentUserId == uid) reminders.triggerSync()
        }
        sync.sync(uid)
    }

    fun markReplySpoken(messageId: String) {
        if (replyToSpeak?.messageId == messageId) replyToSpeak = null
    }

    private fun start(block: suspend () -> Unit) {
        if (busy || !signedIn.value) return
        if (!device.tryLock()) {
            endVoiceSession()
            notice = "Another request is running on this device."
            return
        }
        busy = true
        notice = ""
        job = viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                endVoiceSession()
                connected = false
                notice = "Couldn’t reach the agent or sync history. Check your connection and retry."
            } finally {
                busy = false
                device.unlock()
            }
        }
    }

    companion object {
        private val device = Mutex()
    }
}
