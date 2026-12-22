package com.mountaincrab.crabdo.agent

import java.time.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class Request(val name: String, val arguments: String, val callId: String)
data class Step(val content: String, val results: List<String>)
data class Reply(val text: String = "", val calls: List<Request> = emptyList(), val content: String = "")
data class Outcome(val result: String, val saved: Boolean = false)
internal const val END_VOICE_CONVERSATION = "end_voice_conversation"

fun interface AgentModel {
    suspend fun ask(context: Conversation, input: String, steps: List<Step>, compact: Boolean): Reply
}

internal val lookupTools = setOf("listReminders", "listBoards", "listTasks", "listSubtasks")

class AgentLoop(private val model: AgentModel) {
    suspend fun run(
        context: Conversation, input: String,
        endVoiceConversation: (Request) -> String = { "Okay." },
        execute: suspend (Request, Boolean) -> Outcome
    ): String {
        val steps = mutableListOf<Step>()
        var saved = false
        repeat(6) {
            val reply = model.ask(context, input, steps.toList(), false)
            currentCoroutineContext().ensureActive()
            if (reply.calls.isEmpty()) return reply.text.ifBlank { "I didn't get a reply." }
            val end = reply.calls.singleOrNull()?.takeIf { it.name == END_VOICE_CONVERSATION }
            if (end != null && context.voiceSession) return endVoiceConversation(end)
            val writes = reply.calls.count { it.name !in lookupTools }
            val results = reply.calls.map { call ->
                currentCoroutineContext().ensureActive()
                val outcome = if (call.name == END_VOICE_CONVERSATION) {
                    Outcome("""{"error":"End the voice conversation in a separate call."}""")
                } else execute(call, !saved && writes == 1)
                saved = saved || outcome.saved
                outcome.result
            }
            steps += Step(reply.content, results)
        }
        return if (saved) "A change was saved. I stopped after six steps. Check the change above."
            else "I stopped after six steps without saving a change. Try a more specific request."
    }
}

data class RecordedTool(val request: Request, val result: String)

data class Exchange(
    val seq: Long, val turn: String, val role: String, val text: String,
    val tool: RecordedTool? = null
) {
    // Estimate serialized characters, including role and tool metadata.
    val size: Int get() = 32 + text.length + (tool?.let {
        64 + it.request.name.length + it.request.callId.length + it.request.arguments.length + it.result.length
    } ?: 0)
}

data class Conversation(
    val summary: String = "", val history: List<Exchange> = emptyList(),
    val voiceSession: Boolean = false
) {
    // Devices can interleave messages. Keep each request beside its own receipts and reply.
    fun orderedHistory(): List<Exchange> = history.groupBy { it.turn }.values
        .sortedBy { it.last().seq }.flatten()
}

// Keep whole exchanges together, including when messages from two devices interleave.
fun summaryPrefix(history: List<Exchange>): List<Exchange> {
    val size = history.sumOf { it.size }
    if (size < 36_000) return emptyList()
    val last = history.withIndex().associate { it.value.turn to it.index }
    val preferred = (last.size - 8).coerceAtLeast(1)
    var boundary = -1
    var end = -1
    var length = 0
    var completed = 0
    for ((index, row) in history.withIndex()) {
        length += row.size
        if (length > 80_000 || row.seq == 0L) break
        end = maxOf(end, last.getValue(row.turn))
        if (row.role == "assistant" || row.role == "error") completed++
        if (index == end && (row.role == "assistant" || row.role == "error")) {
            boundary = index
            if (completed >= preferred && length >= size - 34_000) break
        }
    }
    return history.take(boundary + 1)
}

internal fun parseReminderTime(value: String, zone: ZoneId): Long {
    require(value.length == 16)
    val time = LocalDateTime.parse(value)
    // Neither silently shift a nonexistent DST time nor guess between two offsets.
    val offset = zone.rules.getValidOffsets(time).singleOrNull() ?: throw IllegalArgumentException()
    return time.toInstant(offset).toEpochMilli()
}
