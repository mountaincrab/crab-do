package com.mountaincrab.crabdo.agent

import com.mountaincrab.crabdo.data.local.dao.VoiceDao
import com.mountaincrab.crabdo.data.local.entity.*
import com.mountaincrab.crabdo.data.model.SyncStatus
import com.mountaincrab.crabdo.data.repository.ReminderRepository
import com.mountaincrab.crabdo.util.randomUUID
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import org.json.JSONArray
import org.json.JSONObject

class ReminderTools(
    private val head: VoiceThread,
    private val turn: String,
    private val dao: VoiceDao,
    private val reminders: ReminderRepository,
    private val confirm: suspend (String) -> Boolean
) {
    private val uid = head.userId
    private val zone = ZoneId.systemDefault()
    private val candidates = mutableMapOf<String, OneOffReminderEntity>()
    private val multiple = mutableSetOf<String>()
    private fun local(millis: Long) = Instant.ofEpochMilli(millis).atZone(zone).toLocalDateTime()
    private fun OneOffReminderEntity.time() = snoozedUntilMillis ?: scheduledAt
    private fun OneOffReminderEntity.display() =
        "“$title” · " + local(time()).format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT))

    private fun OneOffReminderEntity.details() = JSONObject()
        .put("id", id).put("title", title.take(300)).put("at", local(time()).toString())
        .put("style", reminderStyle.name).put("scheduledAt", scheduledAt)
        .put("snoozedUntil", snoozedUntilMillis)

    private fun message(id: String, text: String) =
        VoiceMessage(id, uid, head.generation, turn, "tool", text)

    suspend fun execute(request: Request, allowWrite: Boolean): Outcome {
        val op = if (allowWrite && request.name != "listReminders") "$turn-edit" else randomUUID()
        fun receipt(status: String, result: JSONObject) = ToolCall(op, uid, op, request.callId,
            request.name, request.arguments, status, result.toString())
        suspend fun reject(reason: String): Outcome {
            val id = randomUUID()
            val error = receipt("rejected", JSONObject().put("error", reason))
                .copy(operationId = id, messageId = id)
            dao.append(message(id, reason), error)
            return Outcome(error.resultJson)
        }

        val args = JSONObject(request.arguments)
        if (request.name == "listReminders") {
            val from = args.optString("from").takeIf { it.isNotBlank() }?.let { LocalDate.parse(it) }
            val through = args.optString("through").takeIf { it.isNotBlank() }?.let { LocalDate.parse(it) }
            val offset = args.optInt("offset", 0).coerceAtLeast(0)
            val matches = reminders.agentActive(uid).filter { r ->
                val day = local(r.time()).toLocalDate()
                r.title.contains(args.optString("query").trim(), ignoreCase = true) &&
                    (from == null || day >= from) && (through == null || day <= through)
            }.sortedBy { it.time() }
            val page = matches.drop(offset).take(8)
            for (row in page) {
                candidates[row.id] = row
                if (matches.size > 1) multiple += row.id
            }
            val result = JSONObject().put("total", matches.size)
                .put("reminders", JSONArray(page.map { it.details() }))
            val tool = receipt("ok", result)
            dao.append(message(op, if (matches.size == 1) "Found one active reminder" else "Found ${matches.size} active reminders"), tool)
            return Outcome(tool.resultJson)
        }
        if (!allowWrite) return reject("Only one item can be changed per request.")
        if (request.name == "cancelReminder") {
            val target = candidates[args.optString("id")] ?: return reject("Look up this reminder first.")
            if (!confirm("Cancel the reminder ${target.display()}?")) {
                reject("Cancellation declined.")
                throw kotlinx.coroutines.CancellationException()
            }
            val result = JSONObject().put("cancelled", target.details())
            return save(target, target.copy(isDeleted = true), receipt("saved", result))
        }
        val before = when (request.name) {
            "createReminder" -> null
            "updateReminder" -> candidates[args.optString("id")] ?: return reject("Look up this reminder first.")
            else -> return reject("Unsupported action.")
        }
        val title = if (args.has("title")) args.optString("title").trim() else before?.title.orEmpty()
        if (before != null && before.title.length > 300) return reject("Edit this long title in Reminders.")
        if (title.length !in 1..300) return reject("Ask for a short reminder title.")
        val at = if (args.has("at")) {
            runCatching { parseReminderTime(args.getString("at"), zone) }.getOrNull()
                ?: return reject("Ask for an unambiguous local date and time.")
        } else before?.scheduledAt ?: return reject("Ask when to send the reminder.")
        val style = if (args.has("style")) ReminderStyle.valueOf(args.getString("style"))
            else before?.reminderStyle ?: ReminderStyle.ALARM
        val next = (before ?: OneOffReminderEntity(userId = uid, title = title, scheduledAt = at))
            .copy(title = title, scheduledAt = at, reminderStyle = style,
                snoozedUntilMillis = if (args.has("at")) null else before?.snoozedUntilMillis)
        if (next.time() <= System.currentTimeMillis()) return reject("Ask for a future time.")
        if (before == next) return reject("That reminder is already set this way.")
        if (before != null && before.id in multiple &&
            !confirm("Change ${before.display()} to ${next.display()}?")) {
            reject("Change cancelled.")
            throw kotlinx.coroutines.CancellationException()
        }
        return save(before, next, receipt("saved", JSONObject().put("saved", next.details())))
    }

    suspend fun undo(original: ToolCall) {
        check(original.userId == uid && original.name == "updateReminder" && original.writtenVersion != null)
        val current = reminders.agentActive(uid).single { it.id == original.entityId }
        val saved = JSONObject(original.resultJson).getJSONObject("saved")
        check(current.agentOperationId == original.writtenVersion &&
            current.title == saved.getString("title") && current.reminderStyle.name == saved.getString("style") &&
            current.scheduledAt == saved.getLong("scheduledAt") &&
            current.snoozedUntilMillis == saved.optLong("snoozedUntil").takeIf { saved.has("snoozedUntil") })
        val old = JSONObject(requireNotNull(original.beforeJson))
        val restored = current.copy(title = old.getString("title"), scheduledAt = old.getLong("scheduledAt"),
            reminderStyle = ReminderStyle.valueOf(old.getString("style")),
            snoozedUntilMillis = if (old.has("snoozedUntil")) old.getLong("snoozedUntil") else null)
        check(restored.time() > System.currentTimeMillis())
        val op = randomUUID()
        save(current, restored, ToolCall(op, uid, op, op, "undo", "{}", "saved",
            JSONObject().put("saved", restored.details()).toString()))
    }

    private suspend fun save(before: OneOffReminderEntity?, next: OneOffReminderEntity, tool: ToolCall): Outcome {
        val change = next.copy(agentOperationId = tool.operationId, syncStatus = SyncStatus.PENDING,
            updatedAt = maxOf(System.currentTimeMillis(), (before?.updatedAt ?: 0L) + 1))
        val receipt = tool.copy(entityId = next.id, writtenVersion = tool.operationId,
            beforeJson = before?.details()?.toString())
        val label = when {
            next.isDeleted -> "Cancelled"
            before == null -> "Created"
            tool.name == "undo" -> "Restored"
            else -> "Updated"
        }
        val saved = reminders.commitAgentEdit(dao, message(tool.operationId, "$label ${next.display()}"),
            receipt, before, change)
        return Outcome(saved.resultJson, true)
    }
}
