package com.mountaincrab.crabdo.agent

import java.time.ZoneId
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class AgentLoopTest {
    private val lookup = Request("listReminders", "{}", "lookup")
    private val move = Request("updateReminder", "{}", "move")

    @Test fun lookupMoveRepeatAndReply() = runBlocking {
        val history = Conversation("Prior summary", listOf(
            Exchange(1, "earlier", "user", "What’s on tomorrow?"),
            Exchange(2, "earlier", "tool", "Found one", RecordedTool(lookup, "dentist-id")),
            Exchange(3, "earlier", "assistant", "Dentist at 10")
        ))
        val fake = AgentModel { context, input, steps, compact ->
            assertEquals(history, context)
            assertEquals("Move the dentist one", input)
            assertFalse(compact)
            when (steps.size) {
                0 -> Reply(calls = listOf(lookup))
                1 -> {
                    assertEquals(listOf("dentist-id"), steps.single().results)
                    Reply(calls = listOf(move))
                }
                2 -> Reply(calls = listOf(move))
                else -> Reply(text = "Moved")
            }
        }
        var writes = 0
        val result = AgentLoop(fake).run(history, "Move the dentist one") { call, allowed ->
            when {
                call == lookup -> Outcome("dentist-id")
                allowed -> { writes++; Outcome("ok", true) }
                else -> Outcome("rejected")
            }
        }
        assertEquals(1, writes)
        assertEquals("Moved", result)
    }

    @Test fun cannotWriteInBulkOrLoopForever() = runBlocking {
        var calls = 0
        val fake = AgentModel { _, _, _, _ -> calls++; Reply(calls = listOf(move, move)) }
        AgentLoop(fake).run(Conversation(), "Move everything") { _, allowed ->
            assertFalse(allowed)
            Outcome("rejected")
        }
        assertEquals(6, calls)
    }

    @Test fun cancelledModelNeverExecutesATool() = runBlocking {
        val fake = AgentModel { _, _, _, _ -> throw CancellationException() }
        val error = runCatching {
            AgentLoop(fake).run(Conversation(), "Hello") { _, _ -> error("Executed after cancellation") }
        }.exceptionOrNull()
        assertTrue(error is CancellationException)
    }

    @Test fun keepRecentExchangesAndDoNotSplitInterleavedTools() {
        val rows = (1..12).flatMap { n ->
            listOf("user", "tool", "assistant").mapIndexed { i, role ->
                Exchange(n * 3L + i, "$n", role, "a".repeat(1100))
            }
        }
        assertEquals(rows.take(12), summaryPrefix(rows))
        val mixed = rows.toMutableList()
        mixed[11] = rows[14]
        mixed[14] = rows[11]
        assertEquals(mixed.take(15), summaryPrefix(mixed))
        assertTrue(summaryPrefix(rows.take(3)).isEmpty())
    }

    @Test fun ordersConcurrentTurnsAndCountsReceiptsForCompaction() {
        val rows = listOf(
            Exchange(1, "first", "user", "What’s tomorrow?"),
            Exchange(2, "second", "user", "What’s today?"),
            Exchange(3, "second", "assistant", "Nothing"),
            Exchange(4, "first", "tool", "Lookup", RecordedTool(lookup, "x".repeat(36000))),
            Exchange(5, "first", "assistant", "Dentist")
        )
        assertEquals(listOf(2L, 3L, 1L, 4L, 5L), Conversation(history = rows).orderedHistory().map { it.seq })
        assertEquals(rows, summaryPrefix(rows))
    }

    @Test fun rejectsMissingAndAmbiguousDstTimes() {
        val zone = ZoneId.of("Europe/London")
        assertTrue(runCatching { parseReminderTime("2027-03-28T01:30", zone) }.isFailure)
        assertTrue(runCatching { parseReminderTime("2027-10-31T01:30", zone) }.isFailure)
        assertEquals(0L, parseReminderTime("1970-01-01T00:00", ZoneId.of("UTC")))
    }
}
