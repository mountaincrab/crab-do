package com.mountaincrab.crabdo.data.remote

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.mountaincrab.crabdo.alarm.AlarmScheduler
import com.mountaincrab.crabdo.data.local.dao.*
import com.mountaincrab.crabdo.data.local.entity.BoardAccessEntity
import com.mountaincrab.crabdo.data.model.SyncStatus
import com.mountaincrab.crabdo.data.repository.TaskRepository
import com.mountaincrab.crabdo.preferences.UserPreferencesRepository
import kotlinx.coroutines.tasks.await
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class SyncWorker(
    context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams), KoinComponent {

    private val boardDao: BoardDao by inject()
    private val columnDao: ColumnDao by inject()
    private val taskDao: TaskDao by inject()
    private val subtaskDao: SubtaskDao by inject()
    private val oneOffReminderDao: OneOffReminderDao by inject()
    private val recurringReminderDao: RecurringReminderDao by inject()
    private val alarmScheduler: AlarmScheduler by inject()
    private val boardAccessDao: BoardAccessDao by inject()
    private val firestore: FirebaseFirestore by inject()
    private val auth: FirebaseAuth by inject()
    private val prefs: UserPreferencesRepository by inject()
    private val taskRepository: TaskRepository by inject()
    private val voiceSync: com.mountaincrab.crabdo.agent.VoiceSync by inject()

    override suspend fun doWork(): Result {
        val userId = auth.currentUser?.uid ?: return Result.failure()
        return try {
            pushPendingChanges(userId)
            pullRemoteChanges(userId)
            // Apply column transitions for task reminders that came due without
            // their alarm running here, then push the moves straight away.
            if (taskRepository.applyDueReminderTransitions()) pushPendingChanges(userId)
            voiceSync.flush(userId)
            Result.success()
        } catch (e: Exception) {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }

    private suspend fun pushPendingChanges(userId: String) {
        val userRef = firestore.collection("users").document(userId)

        boardDao.getUnsyncedBoards().forEach { board ->
            val ownerRef = firestore.collection("users").document(board.userId)
            ownerRef.collection("boards").document(board.id)
                .set(board.toFirestoreMap(), SetOptions.merge()).await()
            boardDao.markSynced(board.id)
        }
        boardDao.getDeletedUnsyncedBoards().forEach { board ->
            val ownerRef = firestore.collection("users").document(board.userId)
            ownerRef.collection("boards").document(board.id)
                .set(mapOf("isDeleted" to true, "updatedAt" to FieldValue.serverTimestamp()), SetOptions.merge()).await()
            boardDao.markSynced(board.id)
        }

        columnDao.getUnsyncedColumns().forEach { col ->
            val board = boardDao.getBoardById(col.boardId) ?: return@forEach
            val ownerRef = firestore.collection("users").document(board.userId)
            ownerRef.collection("boards").document(col.boardId)
                .collection("columns").document(col.id)
                .set(col.toFirestoreMap(), SetOptions.merge()).await()
            columnDao.markSynced(col.id)
        }

        taskDao.getUnsyncedTasks().forEach { task ->
            val board = boardDao.getBoardById(task.boardId) ?: return@forEach
            val ownerRef = firestore.collection("users").document(board.userId)
            ownerRef.collection("boards").document(task.boardId)
                .collection("tasks").document(task.id)
                .set(task.toFirestoreMap(), SetOptions.merge()).await()
            taskDao.markSynced(task.id)
        }
        taskDao.getDeletedUnsyncedTasks().forEach { task ->
            val board = boardDao.getBoardById(task.boardId) ?: return@forEach
            val ownerRef = firestore.collection("users").document(board.userId)
            ownerRef.collection("boards").document(task.boardId)
                .collection("tasks").document(task.id)
                .set(mapOf("isDeleted" to true, "updatedAt" to FieldValue.serverTimestamp()), SetOptions.merge()).await()
            taskDao.markSynced(task.id)
        }

        subtaskDao.getUnsyncedSubtasks().forEach { subtask ->
            val task = taskDao.getTaskById(subtask.taskId) ?: return@forEach
            val board = boardDao.getBoardById(task.boardId) ?: return@forEach
            val ownerRef = firestore.collection("users").document(board.userId)
            ownerRef.collection("boards").document(task.boardId)
                .collection("tasks").document(subtask.taskId)
                .collection("subtasks").document(subtask.id)
                .set(subtask.toFirestoreMap(), SetOptions.merge()).await()
            subtaskDao.markSynced(subtask.id)
        }

        oneOffReminderDao.getUnsynced().forEach { reminder ->
            userRef.collection("reminders").document(reminder.id)
                .set(reminder.toFirestoreMap(), SetOptions.merge()).await()
            oneOffReminderDao.markSynced(reminder.id, reminder.updatedAt)
        }
        oneOffReminderDao.getDeletedUnsynced().forEach { reminder ->
            userRef.collection("reminders").document(reminder.id)
                .set(mapOf("agentOperationId" to null, "isDeleted" to true, "updatedAt" to FieldValue.serverTimestamp()), SetOptions.merge()).await()
            oneOffReminderDao.markSynced(reminder.id, reminder.updatedAt)
        }

        recurringReminderDao.getUnsynced().forEach { reminder ->
            userRef.collection("recurringReminders").document(reminder.id)
                .set(reminder.toFirestoreMap(), SetOptions.merge()).await()
            recurringReminderDao.markSynced(reminder.id, reminder.updatedAt)
        }
        recurringReminderDao.getDeletedUnsynced().forEach { reminder ->
            userRef.collection("recurringReminders").document(reminder.id)
                .set(mapOf("isDeleted" to true, "updatedAt" to FieldValue.serverTimestamp()), SetOptions.merge()).await()
            recurringReminderDao.markSynced(reminder.id, reminder.updatedAt)
        }
    }

    private suspend fun pullRemoteChanges(userId: String) {
        val syncStartedAt = System.currentTimeMillis()
        val sinceTimestamp = Timestamp(prefs.getLastSyncTimestamp() / 1000, 0)
        val userRef = firestore.collection("users").document(userId)

        userRef.collection("boards")
            .whereGreaterThan("updatedAt", sinceTimestamp)
            .forEachDocumentPage { doc ->
                boardDao.upsert(doc.toBoardEntity(userId).copy(syncStatus = SyncStatus.SYNCED))
            }

        boardDao.getBoardIdsForUser(userId).forEach { boardId ->
            val boardRef = userRef.collection("boards").document(boardId)
            boardRef.collection("columns")
                .whereGreaterThan("updatedAt", sinceTimestamp)
                .forEachDocumentPage { doc ->
                    columnDao.upsert(doc.toColumnEntity().copy(syncStatus = SyncStatus.SYNCED))
                }
            boardRef.collection("tasks")
                .whereGreaterThan("updatedAt", sinceTimestamp)
                .forEachDocumentPage { taskDoc ->
                    val existingTask = taskDao.getTaskById(taskDoc.id)
                    val remoteTask = taskDoc.toTaskEntity().copy(syncStatus = SyncStatus.SYNCED)
                    if (existingTask?.syncStatus != SyncStatus.PENDING &&
                        (existingTask == null || remoteTask.updatedAt >= existingTask.updatedAt)) taskDao.upsert(remoteTask)
                    boardRef.collection("tasks").document(taskDoc.id)
                        .collection("subtasks")
                        .whereGreaterThan("updatedAt", sinceTimestamp)
                        .forEachDocumentPage { subDoc ->
                            subtaskDao.upsert(subDoc.toSubtaskEntity().copy(syncStatus = SyncStatus.SYNCED))
                        }
                }
        }

        boardAccessDao.getSharedBoardAccess(userId).forEach { access ->
            val ownerRef = firestore.collection("users").document(access.ownerUserId)
            val boardDoc = ownerRef.collection("boards").document(access.boardId).get().await()
            if (boardDoc.exists()) {
                boardDao.upsert(
                    boardDoc.toBoardEntity(access.ownerUserId).copy(
                        syncStatus = SyncStatus.SYNCED,
                        isShared = true
                    )
                )
                ownerRef.collection("boards").document(access.boardId)
                    .collection("columns").forEachDocumentPage { doc ->
                        columnDao.upsert(doc.toColumnEntity().copy(syncStatus = SyncStatus.SYNCED))
                    }
                ownerRef.collection("boards").document(access.boardId)
                    .collection("tasks").forEachDocumentPage { taskDoc ->
                        val existingTask = taskDao.getTaskById(taskDoc.id)
                        val remoteTask = taskDoc.toTaskEntity().copy(syncStatus = SyncStatus.SYNCED)
                        if (existingTask?.syncStatus != SyncStatus.PENDING &&
                            (existingTask == null || remoteTask.updatedAt >= existingTask.updatedAt)) taskDao.upsert(remoteTask)
                        ownerRef.collection("boards").document(access.boardId)
                            .collection("tasks").document(taskDoc.id)
                            .collection("subtasks").forEachDocumentPage { subDoc ->
                                subtaskDao.upsert(subDoc.toSubtaskEntity().copy(syncStatus = SyncStatus.SYNCED))
                            }
                    }
            }
        }

        val now = System.currentTimeMillis()

        userRef.collection("reminders")
            .whereGreaterThan("updatedAt", sinceTimestamp)
            .forEachDocumentPage { doc ->
                val reminder = doc.toOneOffReminderEntity(userId).copy(syncStatus = SyncStatus.SYNCED)
                val existing = oneOffReminderDao.getById(reminder.id)
                if (existing?.syncStatus == SyncStatus.PENDING || (existing != null && existing.updatedAt > reminder.updatedAt)) return@forEachDocumentPage
                oneOffReminderDao.upsert(reminder)
                val fireAt = reminder.snoozedUntilMillis?.takeIf { it > now } ?: reminder.scheduledAt
                if (!reminder.isCompleted && !reminder.isDeleted && fireAt > now) {
                    alarmScheduler.scheduleReminder(reminder.id, reminder.title, fireAt, reminder.reminderStyle.name)
                } else {
                    alarmScheduler.cancelReminder(reminder.id)
                }
            }

        userRef.collection("recurringReminders")
            .whereGreaterThan("updatedAt", sinceTimestamp)
            .forEachDocumentPage { doc ->
                val reminder = doc.toRecurringReminderEntity(userId).copy(syncStatus = SyncStatus.SYNCED)
                val existing = recurringReminderDao.getById(reminder.id)
                if (existing?.syncStatus == SyncStatus.PENDING || (existing != null && existing.updatedAt > reminder.updatedAt)) return@forEachDocumentPage
                recurringReminderDao.upsert(reminder)
                val fireAt = reminder.snoozedUntilMillis?.takeIf { it > now } ?: reminder.nextFireAt
                if (reminder.isEnabled && !reminder.isDeleted && fireAt > now) {
                    alarmScheduler.scheduleReminder(reminder.id, reminder.title, fireAt, reminder.reminderStyle.name)
                } else {
                    alarmScheduler.cancelReminder(reminder.id)
                }
            }

        prefs.setLastSyncTimestamp(syncStartedAt)
    }
}
