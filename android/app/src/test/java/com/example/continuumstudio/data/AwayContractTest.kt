package com.example.continuumstudio.data

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests for Away Mode.
 *
 * The payload below is captured verbatim from a real daemon build
 * (`curl -XPOST localhost:18099/api/away -d '{"active":true,"preset_id":"sleeping","minutes":480}'`,
 * 2026-12-15) and is NOT hand-written. A field-name mismatch would not crash anything: it would
 * silently leave the panel showing "off" while the daemon is answering dialogs on the owner's behalf.
 */
class AwayContractTest {

    private val json = Json { ignoreUnknownKeys = true }

    private val onPayload = """
{"success":true,"data":{"active":true,"hold_mode":false,"max_replies":200,"message":"I am asleep and cannot answer dialogs right now. Do not wait for me and do not stop. Continue working autonomously on the highest-value open item, using sensible defaults. Make reversible choices yourself, avoid destructive or irreversible actions, and record decisions and open questions in your notes so I can review them when I am back. If you are blocked on something only I can decide, park that item, move to the next one, and keep going.","preset_id":"sleeping","presets":[{"id":"sleeping","message":"I am asleep and cannot answer dialogs right now. Do not wait for me and do not stop. Continue working autonomously on the highest-value open item, using sensible defaults. Make reversible choices yourself, avoid destructive or irreversible actions, and record decisions and open questions in your notes so I can review them when I am back. If you are blocked on something only I can decide, park that item, move to the next one, and keep going.","name":"Sleeping"},{"id":"meeting","message":"I am in a meeting and cannot answer dialogs right now. Do not wait for me and do not stop. Continue working autonomously on the highest-value open item, using sensible defaults. Make reversible choices yourself, avoid destructive or irreversible actions, and record decisions and open questions in your notes so I can review them when I am back. If you are blocked on something only I can decide, park that item, move to the next one, and keep going.","name":"In a meeting"},{"id":"driving","message":"I am driving and cannot answer dialogs right now. Do not wait for me and do not stop. Continue working autonomously on the highest-value open item, using sensible defaults. Make reversible choices yourself, avoid destructive or irreversible actions, and record decisions and open questions in your notes so I can review them when I am back. If you are blocked on something only I can decide, park that item, move to the next one, and keep going.","name":"Driving"},{"id":"away","message":"I am away from my desk and cannot answer dialogs right now. Do not wait for me and do not stop. Continue working autonomously on the highest-value open item, using sensible defaults. Make reversible choices yourself, avoid destructive or irreversible actions, and record decisions and open questions in your notes so I can review them when I am back. If you are blocked on something only I can decide, park that item, move to the next one, and keep going.","name":"Away from desk"}],"recent":[],"replies":0,"seconds_left":28800,"since_unix":1797385832,"stopped_reason":null,"until_unix":1797414632},"error":null}    """.trimIndent()

    private fun snapshot(): AwaySnapshot {
        val data = json.parseToJsonElement(onPayload).let {
            (it as kotlinx.serialization.json.JsonObject)["data"]!!
        }
        return json.decodeFromJsonElement(AwaySnapshot.serializer(), data)
    }

    @Test
    fun `a real daemon payload decodes with every field the panel reads`() {
        val s = snapshot()
        assertTrue(s.active)
        assertEquals("sleeping", s.presetId)
        assertEquals(28800L, s.secondsLeft)
        assertEquals(200, s.maxReplies)
        assertEquals(0, s.replies)
        assertNull(s.stoppedReason)
        assertFalse(s.holdMode)
        assertEquals(listOf("sleeping", "meeting", "driving", "away"), s.presets.map { it.id })
        assertTrue(s.message.startsWith("I am asleep"))
        assertTrue(s.recent.isEmpty())
    }

    @Test
    fun `a success envelope is not a refusal`() {
        assertNull(awayRefusal(onPayload))
    }

    @Test
    fun `the daemon's own error text is surfaced`() {
        val body = """{"success":false,"data":null,"error":"message must not be empty"}"""
        assertEquals("message must not be empty", awayRefusal(body))
    }

    @Test
    fun `a refusal without text and a non-envelope reply both count as refusals`() {
        assertNotNull(awayRefusal("""{"success":false,"data":null,"error":null}"""))
        assertNotNull(awayRefusal("<html>502 Bad Gateway</html>"))
        assertNotNull(awayRefusal("[]"))
    }

    @Test
    fun `remaining time reads naturally`() {
        assertEquals("8h 00m", formatAwayRemaining(28800))
        assertEquals("2h 05m", formatAwayRemaining(2 * 3600 + 5 * 60))
        assertEquals("9m 30s", formatAwayRemaining(570))
        assertEquals("45s", formatAwayRemaining(45))
    }

    @Test
    fun `durations map to minutes and zero means no end time`() {
        assertEquals(0, AwayDuration.UNTIL_OFF.minutes)
        assertEquals(480, AwayDuration.HOUR_8.minutes)
    }
}
