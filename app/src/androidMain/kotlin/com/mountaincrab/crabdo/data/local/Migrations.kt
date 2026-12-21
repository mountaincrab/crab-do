package com.mountaincrab.crabdo.data.local

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

// Add a new Migration object here every time @Database version is bumped.
// Schemas are emitted to app/schemas/<dbClass>/<version>.json on each build —
// diff the JSONs to derive the SQL for a new migration.

// v5 → v6: one-off reminders no longer have an enable/disable toggle; drop the column.
private val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE one_off_reminders DROP COLUMN isEnabled")
    }
}

// v6 → v7: boards gain a per-board default column (the column shown first when
// the board is opened). Nullable — null means fall back to the first column.
private val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE boards ADD COLUMN defaultColumnId TEXT")
    }
}

// v7 → v8: a task reminder can optionally move the task into another column
// when it fires. Nullable — null means the reminder doesn't move the task.
private val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE tasks ADD COLUMN reminderTransitionColumnId TEXT")
    }
}

// v8 → v9: persist task snoozes and index the cross-board reminder lookup.
private val MIGRATION_8_9 = object : Migration(8, 9) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE tasks ADD COLUMN snoozedUntilMillis INTEGER")
        connection.execSQL("CREATE INDEX IF NOT EXISTS index_tasks_boardId_isDeleted ON tasks (boardId, isDeleted)")
    }
}

private val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE one_off_reminders ADD COLUMN agentOperationId TEXT")
        connection.execSQL("""
            CREATE TABLE voice_threads (
                userId TEXT NOT NULL PRIMARY KEY, generation INTEGER NOT NULL,
                lastSeq INTEGER NOT NULL, summary TEXT NOT NULL,
                summarizedThroughSeq INTEGER NOT NULL, updatedAt INTEGER NOT NULL
            )
        """)
        connection.execSQL("""
            CREATE TABLE voice_messages (
                messageId TEXT NOT NULL PRIMARY KEY, userId TEXT NOT NULL, generation INTEGER NOT NULL,
                turnId TEXT NOT NULL, role TEXT NOT NULL, text TEXT NOT NULL,
                createdAt INTEGER NOT NULL, seq INTEGER NOT NULL
            )
        """)
        connection.execSQL("CREATE INDEX index_voice_messages_userId_seq ON voice_messages(userId, seq)")
        connection.execSQL("""
            CREATE TABLE voice_calls (
                operationId TEXT NOT NULL PRIMARY KEY, userId TEXT NOT NULL, messageId TEXT NOT NULL,
                callId TEXT NOT NULL, name TEXT NOT NULL, argsJson TEXT NOT NULL,
                status TEXT NOT NULL, resultJson TEXT NOT NULL, entityId TEXT,
                beforeJson TEXT, writtenVersion TEXT
            )
        """)
        connection.execSQL("CREATE INDEX index_voice_calls_userId ON voice_calls(userId)")
    }
}

val ALL_MIGRATIONS: Array<Migration> = arrayOf(MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10)
