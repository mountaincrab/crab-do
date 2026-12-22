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

    @Query("""
        SELECT b.* FROM boards b WHERE b.isDeleted = 0 AND (b.userId = :uid OR EXISTS (
            SELECT 1 FROM board_access a WHERE a.boardId = b.id AND a.userId = :uid
            AND a.ownerUserId = b.userId AND a.role = 'editor'))
        ORDER BY b.createdAt, b.id
    """)
    abstract suspend fun boards(uid: String): List<BoardEntity>

    @Query("SELECT * FROM columns WHERE boardId = :boardId AND isDeleted = 0 ORDER BY `order`, id")
    abstract suspend fun columns(boardId: String): List<ColumnEntity>

    @Query("""
        SELECT t.* FROM tasks t JOIN columns c ON t.columnId = c.id AND t.boardId = c.boardId
        WHERE t.boardId IN (:boards) AND t.isDeleted = 0 AND c.isDeleted = 0
        AND (:columnId IS NULL OR c.id = :columnId)
        AND instr(lower(t.title), lower(:query)) > 0
        ORDER BY t.boardId, c.`order`, c.id, t.`order`, t.id LIMIT 9 OFFSET :offset
    """)
    abstract suspend fun tasks(boards: List<String>, columnId: String?, query: String, offset: Int): List<TaskEntity>

    @Query("SELECT * FROM tasks WHERE id = :id")
    abstract suspend fun task(id: String): TaskEntity?

    @Query("SELECT * FROM subtasks WHERE taskId = :id AND isDeleted = 0 ORDER BY `order`")
    abstract suspend fun checklist(id: String): List<SubtaskEntity>

    @Query("SELECT MIN(`order`) FROM tasks WHERE columnId = :id AND isDeleted = 0")
    protected abstract suspend fun firstOrder(id: String): Double?

    @Upsert protected abstract suspend fun saveTask(task: TaskEntity)
    @Upsert protected abstract suspend fun saveSubtask(subtask: SubtaskEntity)

    @Transaction
    open suspend fun commitTask(
        message: VoiceMessage, receipt: ToolCall, before: TaskEntity?, next: TaskEntity, destination: ColumnEntity
    ) {
        check(boards(message.userId).any { it.id == next.boardId })
        val active = columns(next.boardId)
        check(destination in active && destination.id == next.columnId)
        check(task(next.id) == before && (before == null || active.any { it.id == before.columnId }))
        val order = if (before?.columnId == next.columnId) next.order else firstOrder(next.columnId)?.minus(1.0) ?: 1.0
        saveTask(next.copy(order = order))
        append(message, receipt)
    }

    @Transaction
    open suspend fun commitSubtask(
        message: VoiceMessage, receipt: ToolCall, parent: TaskEntity, before: SubtaskEntity?, next: SubtaskEntity
    ) {
        check(boards(message.userId).any { it.id == parent.boardId })
        check(task(parent.id) == parent && parent.id == next.taskId && !parent.isDeleted)
        check(columns(parent.boardId).any { it.id == parent.columnId })
        val rows = checklist(parent.id)
        check(rows.find { it.id == next.id } == before)
        saveSubtask(if (before == null) next.copy(order = (rows.lastOrNull()?.order ?: 0.0) + 1) else next)
        append(message, receipt)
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
        require(change.isDeleted || (change.snoozedUntilMillis ?: change.scheduledAt) > currentTimeMillis())
        append(message, tool)
        writeReminder(change)
        return tool
    }
}
