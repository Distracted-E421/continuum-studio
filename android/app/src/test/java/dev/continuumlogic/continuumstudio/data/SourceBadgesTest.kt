package dev.continuumlogic.continuumstudio.data

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceBadgesTest {

    // --- machine colours must match the daemon byte for byte -----------------------------------

    /** Expected values computed independently (bash FNV-1a, and the Rust `resolve_machine` tests). */
    @Test
    fun machineColourMatchesTheDaemonForFleetHosts() {
        assertEquals("#FFAB00", BadgeColors.machineColorHex("framework"))
        assertEquals("#00E676", BadgeColors.machineColorHex("neon"))
        assertEquals("#00B8D4", BadgeColors.machineColorHex("obsidian"))
        assertEquals("#7C4DFF", BadgeColors.machineColorHex("neon-laptop"))
        assertEquals("#40C4FF", BadgeColors.machineColorHex("t14s-gen1"))
    }

    @Test
    fun machineColourIgnoresCase() {
        assertEquals(BadgeColors.machineColorHex("Framework"), BadgeColors.machineColorHex("framework"))
    }

    // --- colour parsing ----------------------------------------------------------------------

    @Test
    fun parsesWellFormedHexAndRejectsTheRest() {
        assertEquals(0xFFFFAB00.toInt(), BadgeColors.parseHexArgb("#FFAB00"))
        assertNull(BadgeColors.parseHexArgb(null))
        assertNull(BadgeColors.parseHexArgb("FFAB00"))
        assertNull(BadgeColors.parseHexArgb("#FFAB0"))
        assertNull(BadgeColors.parseHexArgb("#GGAB00"))
        assertNull(BadgeColors.parseHexArgb("javascript:alert(1)"))
    }

    @Test
    fun textColourIsReadableOnBrightAndDarkChips() {
        assertTrue(BadgeColors.prefersDarkText(0xFFFFFF00.toInt())) // yellow
        assertTrue(BadgeColors.prefersDarkText(0xFFAEEA00.toInt())) // lime
        assertFalse(BadgeColors.prefersDarkText(0xFF1565C0.toInt())) // navy
        assertFalse(BadgeColors.prefersDarkText(0xFF000000.toInt()))
    }

    // --- the wire contract, using the payload shape a live daemon sends -----------------------

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun currentDialogCarriesAgentAndMachine() {
        val body = """
            {"id":"d1","title":"T","prompt":"P",
             "dialog_type":{"type":"choice","options":[{"value":"a","label":"A"}]},
             "timeout_ms":900000,"time_remaining_ratio":1.0,"is_paused":false,
             "machine":{"name":"framework","color":"#FFAB00"},
             "agent":{"id":"fwcanary-framework","display_name":"Firmware Canary","color":"#43A047"}}
        """.trimIndent()
        val d = json.decodeFromString<DialogDetails>(body)
        assertEquals("framework", d.machine?.name)
        assertEquals("Firmware Canary", d.agent?.displayName)
        assertEquals("#43A047", d.agent?.color)
    }

    @Test
    fun anOlderDaemonWithoutBadgesStillParses() {
        val body = """{"id":"d1","title":"T","prompt":"P","dialog_type":{"type":"confirmation"}}"""
        val d = json.decodeFromString<DialogDetails>(body)
        assertNull(d.machine)
        assertNull(d.agent)
    }

    @Test
    fun statusParsingReadsTheDaemonEnvelope() {
        val body = """{"success":true,"data":{"has_active":true,"hold_mode":false,"queue_length":2,"toast_count":0,
            "machine":{"name":"framework","color":"#FFAB00"}},"error":null}"""
        val s = StatusParsing.parse(body, "framework", "100.125.140.107:8081")!!
        assertTrue(s.reachable)
        assertEquals(3, s.waiting)
        assertEquals("framework", s.machine?.name)
    }

    @Test
    fun statusFromAnOlderDaemonHasNoMachine() {
        val body = """{"success":true,"data":{"has_active":false,"hold_mode":false,"queue_length":0,"toast_count":0},"error":null}"""
        val s = StatusParsing.parse(body, "neon", "u")!!
        assertEquals(0, s.waiting)
        assertNull(s.machine)
    }

    @Test
    fun nonStatusResponsesAreNotMistakenForAnEmptyQueue() {
        assertNull(StatusParsing.parse("<html>502</html>", "x", "u"))
        assertNull(StatusParsing.parse("""{"success":false,"data":null,"error":"nope"}""", "x", "u"))
        assertNull(StatusParsing.parse("", "x", "u"))
    }

    // --- chip choice -----------------------------------------------------------------------------

    @Test
    fun chipPrefersTheDaemonsMachineOverTheEndpointName() {
        val chip = machineChipFor(MachineBadge("framework", "#112233"), "some endpoint")!!
        assertEquals("framework", chip.label)
        assertEquals("#112233", chip.colorHex)
    }

    @Test
    fun chipFallsBackToTheEndpointNameWithAStableColour() {
        val a = machineChipFor(null, "framework")!!
        val b = machineChipFor(MachineBadge("framework", null), null)!!
        assertEquals(a.colorHex, b.colorHex)
        assertNull(machineChipFor(null, null))
        assertNull(machineChipFor(MachineBadge(" ", null), " "))
    }

    @Test
    fun chipIgnoresAMalformedDaemonColour() {
        val chip = machineChipFor(MachineBadge("framework", "red"), null)!!
        assertNotNull(BadgeColors.parseHexArgb(chip.colorHex))
    }

    // --- endpoint seeding --------------------------------------------------------------------------

    private fun ep(name: String, url: String) = ServerEndpoint(name = name, url = url)

    @Test
    fun seedingAddsMissingFleetEndpointsOnce() {
        val saved = listOf(ep("zen1", "100.102.101.72:8082"))
        val (merged, version) = EndpointSeeds.topUp(saved, 0)
        assertEquals(EndpointSeeds.CURRENT_VERSION, version)
        assertTrue(merged.any { it.url == "100.125.140.107:8081" })
        assertEquals(saved.size + EndpointSeeds.FLEET.size, merged.size)
    }

    @Test
    fun seedingDoesNotDuplicateWhatTheUserAlreadyAdded() {
        val saved = listOf(ep("my framework", "http://100.125.140.107:8081/"))
        val (merged, _) = EndpointSeeds.topUp(saved, 0)
        assertEquals(1, merged.count { it.url.contains("100.125.140.107") })
    }

    @Test
    fun seedingNeverResurrectsAnEndpointTheUserRemovedLater() {
        val saved = listOf(ep("zen1", "100.102.101.72:8082")) // user deleted framework + neon
        val (merged, version) = EndpointSeeds.topUp(saved, EndpointSeeds.CURRENT_VERSION)
        assertEquals(saved, merged)
        assertEquals(EndpointSeeds.CURRENT_VERSION, version)
    }

    @Test
    fun aFailureEnvelopeIsNotAStatusEvenWhenItCarriesData() {
        // success=false must win over a data block that happens to be present
        val body = """{"success":false,"data":{"has_active":true,"queue_length":3}}"""
        assertNull(StatusParsing.parse(body, "x", "u"))
    }

    @Test
    fun machineColourIgnoresNameCase() {
        // NOTE: with an 8-entry palette this cannot kill a mutant that drops lowercase(): FNV-1a's low
        // 3 bits depend only on the low 3 bits of each byte, and case is bit 5, so the bucket never
        // changes (equivalent mutant, verified 2026-12-16). It is a behavioural pin that would start
        // to matter if the palette size stops being a power of two <= 32.
        for (n in listOf("Framework", "NEON", "Obsidian", "T14s-Gen1", "Neon-Laptop", "EVIE", "Zen1", "UGREEN-NAS")) {
            assertEquals(n, BadgeColors.machineColorHex(n.lowercase()), BadgeColors.machineColorHex(n))
        }
    }
}
