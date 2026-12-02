package com.jarvis.mobile

import java.util.Calendar
import org.junit.Assert.*
import org.junit.Test

class LocalPlanningTest {
    private fun clock(hour: Int, minute: Int = 0) = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, minute)
    }

    @Test fun `explicit alarms and timers stay local`() {
        assertEquals(listOf("Set alarm '7am'"), LocalCommandPlanner.plan("set an alarm for 7am"))
        assertEquals(listOf("Set timer '20 minutes'"), LocalCommandPlanner.plan("set a timer for 20 minutes"))
        assertEquals(7, LocalTimeParser.resolve("seven am")?.hour)
        assertEquals(19, LocalTimeParser.resolve("7 pm")?.hour)
        assertEquals(0, LocalTimeParser.resolve("12am")?.hour)
        assertEquals(12, LocalTimeParser.resolve("noon")?.hour)
        assertEquals(1200, LocalTimeParser.resolve("20 minutes")?.seconds)
    }

    @Test fun `bare hours use the next occurrence`() {
        assertEquals(19, LocalTimeParser.resolve("7", clock(15))?.hour)
        assertEquals(7, LocalTimeParser.resolve("7", clock(21))?.hour)
        assertEquals(12, LocalTimeParser.resolve("12", clock(9))?.hour)
        assertEquals(0, LocalTimeParser.resolve("12", clock(21))?.hour)
        assertEquals(7, LocalTimeParser.resolve("7:00", clock(15))?.hour)
    }

    @Test fun `repeat days are preserved`() {
        assertEquals((Calendar.MONDAY..Calendar.FRIDAY).toList(),
            LocalTimeParser.resolve("every weekday at 6:30")?.daysOfWeek)
        assertEquals((Calendar.SUNDAY..Calendar.SATURDAY).toList(),
            LocalTimeParser.resolve("7am every day")?.daysOfWeek)
        assertEquals(listOf(Calendar.SATURDAY, Calendar.SUNDAY),
            LocalTimeParser.resolve("every weekend at 9am")?.daysOfWeek)
    }

    @Test fun `unsupported or invalid times never become a guessed local alarm`() {
        listOf("25am", "13pm", "7:90", "0 minutes", "-2 hours", "999999999999999999999 hours",
            "tomorrow at seven", "quarter past seven", "7am and text Alex").forEach {
            assertNull(it, LocalTimeParser.resolve(it))
        }
        assertNull(LocalCommandPlanner.plan("set an alarm for 7am and text Alex"))
        assertNull(LocalCommandPlanner.plan("set a timer for tomorrow at seven"))
    }

    @Test fun `compound launch commands still go through the general planner`() {
        assertEquals(listOf("Open whatsapp"), LocalCommandPlanner.plan("open the whatsapp"))
        assertNull(LocalCommandPlanner.plan("open whatsapp and send a message"))
        assertNull(LocalCommandPlanner.plan("open unknown app and do something"))
    }

    @Test fun `explicit whatsapp message uses the local workflow without altering its words`() {
        assertEquals(listOf("Open whatsapp", "Search for 'Alex'", "Click Alex",
            "Type 'Hello There' into message", "Click Send"),
            LocalCommandPlanner.plan("send a message to Alex saying Hello There on whatsapp"))
        assertNull(LocalCommandPlanner.plan("send a message to him saying hi on whatsapp"))
        assertNull(LocalCommandPlanner.plan("send a message to Alex saying hi"))
        assertEquals("Type 'Hello.' into message",
            LocalCommandPlanner.plan("open whatsapp and send a message to Alex saying Hello.")?.get(3))
    }
}
