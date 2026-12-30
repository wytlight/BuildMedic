package io.github.wytlight.buildmedic.core

import io.github.wytlight.buildmedic.core.Reminder.Why
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class ReminderTest {
    private val now = Instant.parse("2026-12-12T10:00:00Z")
    private fun daysAgo(d: Long) = now.minus(Duration.ofDays(d))

    @Test fun `when the reminder is due`() {
        assertEquals(null, Reminder.due(now, null, null, "AI-261.1"), "never on the first run")
        assertEquals(null, Reminder.due(now, daysAgo(27), "AI-261.1", "AI-261.1"))
        assertEquals(Why.WEEKS_PASSED, Reminder.due(now, daysAgo(28), "AI-261.1", "AI-261.1"))
        assertEquals(Why.STUDIO_UPDATED, Reminder.due(now, daysAgo(1), "AI-261.1", "AI-261.2"))
        assertEquals(Why.XCODE_UPDATED, Reminder.due(now, daysAgo(1), "AI-261.1", "AI-261.1", "27.2 (27B10)", "27.3 (27C47)"))
        assertEquals(null, Reminder.due(now, daysAgo(1), "AI-261.1", "AI-261.1", null, "27.3 (27C47)"), "Xcode just seen for the first time")
        assertEquals(null, Reminder.due(now, daysAgo(1), "AI-261.1", "AI-261.1", "27.3 (27C47)", null), "Xcode removed")
    }
}
