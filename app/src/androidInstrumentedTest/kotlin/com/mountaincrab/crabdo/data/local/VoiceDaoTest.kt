package com.mountaincrab.crabdo.data.local

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.test.platform.app.InstrumentationRegistry
import com.mountaincrab.crabdo.data.local.entity.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class VoiceDaoTest {
    @Test fun retryStaleEditAndGenerationChange() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder<AppDatabase>(
            InstrumentationRegistry.getInstrumentation().targetContext
        ).setDriver(BundledSQLiteDriver()).build()
        try {
            val dao = db.voiceDao()
            val head = VoiceThread("u")
            dao.importPage(head, emptyList(), emptyList())
            val row = OneOffReminderEntity("r", "u", "Dentist", System.currentTimeMillis() + 60000)
            val message = VoiceMessage("op", "u", 0, "turn", "tool", "Created")
            val tool = ToolCall("op", "u", "op", "1", "createReminder", "{}", "saved", "{}", "r")
            repeat(2) { dao.applyEdit(message, tool, null, row) }
            assertEquals(listOf(message), dao.pending("u"))
            assertEquals(listOf(tool), dao.calls("u").first())
            assertTrue(dao.messages("another").first().isEmpty())
            db.oneOffReminderDao().upsert(row.copy(title = "Changed manually"))
            assertTrue(runCatching {
                dao.applyEdit(message.copy(messageId = "new"), tool.copy(operationId = "new", messageId = "new"),
                    row, row.copy(title = "Overwritten"))
            }.isFailure)
            assertNull(dao.call("u", "new"))
            dao.importPage(head.copy(generation = 1), emptyList(), emptyList())
            assertTrue(dao.messages("u").first().isEmpty())
            assertTrue(dao.calls("u").first().isEmpty())
            assertTrue(runCatching { dao.append(message) }.isFailure)
            assertEquals("Changed manually", db.oneOffReminderDao().getById("r")?.title)
        } finally {
            db.close()
        }
    }
}
