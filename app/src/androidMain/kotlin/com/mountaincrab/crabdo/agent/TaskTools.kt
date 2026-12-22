package com.mountaincrab.crabdo.agent

import com.mountaincrab.crabdo.data.local.dao.VoiceDao
import com.mountaincrab.crabdo.data.local.entity.*
import com.mountaincrab.crabdo.data.model.SyncStatus
import com.mountaincrab.crabdo.data.repository.TaskRepository
import com.mountaincrab.crabdo.util.randomUUID
import org.json.JSONArray
import org.json.JSONObject

internal class TaskTools(
    private val head: VoiceThread,
    private val turn: String,
    private val dao: VoiceDao,
    private val repository: TaskRepository
) {
    // Only IDs actually returned to the model in this turn can authorize an edit.
    private val columns = mutableMapOf<String, ColumnEntity>()
    private val tasks = mutableMapOf<String, TaskEntity>()
    private val subtasks = mutableMapOf<String, SubtaskEntity>()

    private fun TaskEntity.details() = JSONObject().put("id", id).put("boardId", boardId)
        .put("columnId", columnId).put("title", title.take(300))
        .put("description", description.take(500)).put("descriptionTruncated", description.length > 500)

    private fun SubtaskEntity.details() = JSONObject().put("id", id).put("taskId", taskId)
        .put("title", title.take(300)).put("isCompleted", isCompleted)

    suspend fun execute(request: Request, allowWrite: Boolean): Outcome {
        val uid = head.userId
        val args = JSONObject(request.arguments)
        val boards = dao.boards(uid).associateBy { it.id }
        val offset = args.optInt("offset").coerceAtLeast(0)
        fun message(id: String, label: String) = VoiceMessage(id, uid, head.generation, turn, "tool", label)
        fun receipt(id: String, status: String, result: JSONObject) =
            ToolCall(id, uid, id, request.callId, request.name, request.arguments, status, result.toString())
        suspend fun report(label: String, result: JSONObject, status: String = "ok"): Outcome {
            val id = randomUUID()
            dao.append(message(id, label), receipt(id, status, result))
            return Outcome(result.toString())
        }
        suspend fun reject(reason: String) = report(reason, JSONObject().put("error", reason), "rejected")
        suspend fun page(key: String, rows: List<JSONObject>, more: Boolean): Outcome {
            val result = JSONObject().put(key, JSONArray(rows)).put("offset", offset)
            if (more) result.put("nextOffset", offset + rows.size)
            return report("Listed $key", result)
        }

        if (request.name == "listBoards") {
            val matches = boards.values.filter { it.title.contains(args.optString("query").trim(), true) }
                .drop(offset)
            val rows = matches.take(8).map { board ->
                val fields = dao.columns(board.id).map { column ->
                    columns[column.id] = column
                    JSONObject().put("id", column.id).put("title", column.title.take(150))
                }
                JSONObject().put("id", board.id).put("title", board.title.take(150))
                    .put("defaultColumnId", board.defaultColumnId).put("columns", JSONArray(fields))
            }
            return page("boards", rows, matches.size > rows.size)
        }
        if (request.name == "listTasks") {
            val board = args.optString("boardId").ifBlank { null }
            val ids = boards.keys.filter { board == null || board == it }
            val column = args.optString("columnId").ifBlank { null }
            val matches = dao.tasks(ids, column, args.optString("query").trim(), offset)
            val byBoard = matches.map { it.boardId }.distinct().associateWith { dao.columns(it) }
            val rows = matches.take(8).map { task ->
                tasks[task.id] = task
                task.details().put("board", boards[task.boardId]?.title?.take(150))
                    .put("column", byBoard[task.boardId]?.find { it.id == task.columnId }?.title?.take(150))
            }
            return page("tasks", rows, matches.size > rows.size)
        }

        val parent = tasks[args.optString("taskId")]
        if (request.name != "createTask" && (parent == null || parent.boardId !in boards ||
                dao.task(parent.id) != parent || dao.columns(parent.boardId).none { it.id == parent.columnId })) {
            return reject("Look up the current task with listTasks first.")
        }
        if (request.name == "listSubtasks") {
            val matches = dao.checklist(requireNotNull(parent).id).drop(offset)
            val rows = matches.take(20).map {
                subtasks[it.id] = it
                it.details()
            }
            return page("subtasks", rows, matches.size > rows.size)
        }
        if (!allowWrite) return reject("Only one item can be changed per request.")
        val title = (args.opt("title") as? String)?.trim()
        if (args.has("title") && (title == null || title.length !in 1..300)) return reject("Supply a short title.")
        val op = "$turn-edit"
        val now = System.currentTimeMillis()
        if (request.name == "createTask" || request.name == "updateTask") {
            val before = if (request.name == "updateTask") requireNotNull(parent) else null
            val boardId = before?.boardId ?: args.optString("boardId")
            if (boardId !in boards) return reject("Look up the board first.")
            val destination = if (args.has("columnId")) columns[args.optString("columnId")]
                else dao.columns(boardId).find { it.id == before?.columnId }
            if (destination == null || destination.boardId != boardId) {
                return reject("Choose a column from listBoards on the same board.")
            }
            val description = if (args.has("description")) args.opt("description") as? String
                ?: return reject("Supply a description as text.") else before?.description.orEmpty()
            if (args.has("description") && description.length > 4000) return reject("Description too long.")
            val name = title ?: before?.title ?: return reject("Supply a task title.")
            val next = (before ?: TaskEntity(boardId = boardId, columnId = destination.id, title = name))
                .copy(title = name, description = description, columnId = destination.id,
                    updatedAt = now, syncStatus = SyncStatus.PENDING)
            val saved = receipt(op, "saved", JSONObject().put("saved", next.details())).copy(entityId = next.id)
            dao.commitTask(message(op, "Saved task $name"), saved, before, next, destination)
            if (before?.reminderTimeMillis != null && name != before.title) repository.scheduleTaskReminder(next)
            return Outcome(saved.resultJson, true)
        }
        if (request.name != "createSubtask" && request.name != "updateSubtask") return reject("Unsupported action.")
        val task = requireNotNull(parent)
        val before = if (request.name == "updateSubtask") {
            subtasks[args.optString("subtaskId")]?.takeIf { it.taskId == task.id }
                ?: return reject("List this task’s subtasks first.")
        } else null
        val name = title ?: before?.title ?: return reject("Supply a subtask title.")
        val completed = if (args.has("isCompleted")) args.opt("isCompleted") as? Boolean
            ?: return reject("Supply a boolean completion status.") else before?.isCompleted ?: false
        val next = (before ?: SubtaskEntity(taskId = task.id, title = name))
            .copy(title = name, isCompleted = completed, updatedAt = now, syncStatus = SyncStatus.PENDING)
        val saved = receipt(op, "saved", JSONObject().put("saved", next.details())).copy(entityId = next.id)
        dao.commitSubtask(message(op, "Saved subtask $name"), saved, task, before, next)
        return Outcome(saved.resultJson, true)
    }
}
