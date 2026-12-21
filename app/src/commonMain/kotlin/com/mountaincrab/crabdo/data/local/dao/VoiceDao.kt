package com.mountaincrab.crabdo.data.local.dao

import androidx.room.*
import com.mountaincrab.crabdo.data.local.entity.*
import com.mountaincrab.crabdo.util.currentTimeMillis
import kotlinx.coroutines.flow.Flow

@Dao
abstract class VoiceDao {
    @Query("SELECT * FROM voice_threads WHERE userId = :uid")
    abstract suspend fun thread(uid: String): VoiceThread?

    @Query("SELECT * FROM voice_messages WHERE userId = :uid ORDER BY seq = 0, seq, rowid")
    abstract fun messages(uid: String): Flow<List<VoiceMessage>>

    @Query("SELECT * FROM voice_messages WHERE userId = :uid AND seq = 0 ORDER BY rowid LIMIT 100")
    abstract suspend fun pending(uid: String): List<VoiceMessage>

    @Query("SELECT * FROM voice_calls WHERE userId = :uid")
    abstract fun calls(uid: String): Flow<List<ToolCall>>

    @Query("SELECT * FROM voice_calls WHERE userId = :uid AND operationId = :id")
    abstract suspend fun call(uid: String, id: String): ToolCall?

    @Query("DELETE FROM voice_calls WHERE userId = :uid")
    protected abstract suspend fun removeCalls(uid: String)

    @Query("DELETE FROM voice_messages WHERE userId = :uid")
    protected abstract suspend fun removeMessages(uid: String)

    @Upsert protected abstract suspend fun save(thread: VoiceThread)
    @Upsert protected abstract suspend fun saveMessages(messages: List<VoiceMessage>)
    @Upsert protected abstract suspend fun saveCalls(calls: List<ToolCall>)
    @Insert protected abstract suspend fun insertMessage(message: VoiceMessage)
    @Insert protected abstract suspend fun insertCall(call: ToolCall)

    @Transaction
    open suspend fun importPage(head: VoiceThread, messages: List<VoiceMessage>, calls: List<ToolCall>) {
        val current = thread(head.userId)
        if (current != null && current.generation != head.generation) {
            removeCalls(head.userId)
            removeMessages(head.userId)
        }
        save(head)
        saveMessages(messages)
        saveCalls(calls)
    }

    @Transaction
    open suspend fun append(message: VoiceMessage, tool: ToolCall? = null) {
        check(thread(message.userId)?.generation == message.generation)
        if (tool != null) {
            require(tool.userId == message.userId && tool.messageId == message.messageId &&
                tool.operationId == message.messageId && message.role == "tool")
        }
        insertMessage(message)
        if (tool != null) insertCall(tool)
    }

    @Query("SELECT * FROM one_off_reminders WHERE id = :id")
    protected abstract suspend fun reminder(id: String): OneOffReminderEntity?

    @Upsert protected abstract suspend fun writeReminder(value: OneOffReminderEntity)

    // The receipt and reminder commit together. No network or alarm calls inside Room.
    @Transaction
    open suspend fun applyEdit(
        message: VoiceMessage, tool: ToolCall,
        expected: OneOffReminderEntity?, change: OneOffReminderEntity
    ): ToolCall {
        val uid = message.userId
        require(tool.userId == uid && change.userId == uid && tool.entityId == change.id)
        call(uid, tool.operationId)?.let { return it }
        val current = reminder(change.id)
        check(current == expected && (current == null ||
            (current.userId == uid && !current.isDeleted && !current.isCompleted)))
        require((change.snoozedUntilMillis ?: change.scheduledAt) > currentTimeMillis())
        append(message, tool)
        writeReminder(change)
        return tool
    }
}
