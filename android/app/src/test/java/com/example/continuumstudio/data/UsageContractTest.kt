package com.example.continuumstudio.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the Usage tab parser to a snapshot captured verbatim from the live usage dashboard
 * (gpu and host blocks and Cursor's event list removed; nothing else edited), and to the shapes
 * the dashboard produces when a block is missing or a window is idle. Mirrors the Rust tests in
 * ui-iced/src/usage.rs.
 */
class UsageContractTest {
    private val live = """{"context":{"name":"Lucidix Zig system rewrite","ok":true,"percent":61.68599999999999,"session":"4d4cb0a0","updated_ms":1797381778739.0},"cursor":{"captured_at":"2026-12-16T11:31:26.864841Z","events":[],"limit":1000,"resets_at":"2027-01-12T00:00:00Z","used":168},"cursor_status":{"at":"2026-12-16T11:31:26.865468Z","state":"ok"},"providers":{"list":[{"cost_usd_monthly":20.0,"limit_unit":"requests","limit_verified":true,"pace":{"burn_rate":0.94,"cycle_day":35,"cycle_length":30,"daily_budget_left":967.0,"days_left":0,"headroom_per_day":966.06,"limit":1000,"limit_verified":true,"on_pace":true,"over_budget":false,"percent_used":3.3,"projected_total":28.29,"remaining":967,"used":33},"plan":"pro","provider":"cursor","request_limit":1000,"stale":false,"stale_since":"2026-12-16T11:31:26.864890Z","unit_label":"requests","verified_at":"2026-11-25","verified_by":"live dashboard via CDP attach to Vivaldi :9229 (CURSOR_LIMITS_VERIFIED_2026-11-25.md)","window_kind":"monthly","windows":[]},{"cost_usd_monthly":9.99,"limit_unit":null,"limit_verified":false,"pace":null,"plan":"pro","provider":"easyvoice","request_limit":null,"stale":true,"stale_since":null,"unit_label":"requests","verified_at":null,"verified_by":"plan page only; logged-in account unconfirmed","window_kind":"unlimited","windows":[]},{"cost_usd_monthly":19.99,"limit_unit":"percent","limit_verified":true,"pace":null,"plan":"google-ai-pro","provider":"gemini","request_limit":null,"stale":false,"stale_since":"2026-12-14T13:12:42.067171Z","unit_label":"percent","verified_at":"2026-11-25","verified_by":"gemini.google.com/usage","window_kind":"daily","windows":[{"cap":100,"label":"current","limit_verified":true,"measured":true,"resets_at":"21:00 daily","unit":"percent","used":0},{"cap":100,"label":"weekly","limit_verified":true,"measured":true,"resets_at":"2026-12-01T11:00:00-06:00","unit":"percent","used":3}]},{"cost_usd_monthly":80.0,"limit_unit":"credits","limit_verified":true,"pace":null,"plan":"glm-coding-pro-v3","provider":"zai","request_limit":null,"stale":false,"stale_since":"2026-12-16T11:20:14.739125Z","unit_label":"credits","verified_at":"2026-11-25","verified_by":"z.ai/manage-apikey/coding-plan/personal/usage","window_kind":"rolling_hours","windows":[{"cap":12000,"label":"5h","limit_verified":true,"measured":true,"resets_at":"rolling","unit":"credits","used":0},{"cap":60000,"label":"weekly","limit_verified":true,"measured":true,"resets_at":"2026-12-01T00:55:00Z","unit":"credits","used":22280}]}],"ok":true},"rev":3009,"server_time":"2026-12-16T11:32:44.785766Z","zai":{"captured_at":"2026-12-16T11:20:14.739034Z","five_hour":{"cap":12000,"percent":0,"resets":null,"used":0},"ok":true,"reset_quota_unused":4,"weekly":{"cap":60000,"percent":1,"resets":"2026-12-22 00:55","used":662}}}"""

    private fun view(body: String) = UsageParser.parse(body).getOrThrow()

    @Test
    fun liveSnapshotYieldsCursorZaiAndGeminiMeters() {
        val v = view(live)
        val byKey = v.meters.associateBy { it.group + "/" + it.label }
        val cursor = byKey["Cursor/Requests this cycle"]
        assertNotNull(cursor)
        assertTrue(cursor!!.detail.endsWith("/ 1,000 requests"))
        assertEquals("2027-01-12", cursor.resets)
        assertNotNull(byKey["z.ai (GLM)/5 hour window"])
        assertNotNull(byKey["z.ai (GLM)/Weekly"])
        // The provider list's own cursor/zai windows must not be drawn a second time.
        assertEquals(listOf("Requests this cycle", "Pace"), v.meters.filter { it.group == "Cursor" }.map { it.label })
        assertEquals(2, v.meters.count { it.group == "z.ai (GLM)" })
    }

    @Test
    fun idleFiveHourWindowIsAMeterAtZeroNotAMissingOne() {
        val body = """{"zai":{"ok":true,"five_hour":{"cap":12000,"percent":0,"resets":null,"used":0},"weekly":{"cap":60000,"percent":1,"resets":"2026-12-22 00:55","used":662}}}"""
        val v = view(body)
        val five = v.meters.first { it.label == "5 hour window" }
        assertEquals(0.0, five.percent, 0.0)
        assertNull(five.resets)
        assertFalse(five.stale)
        assertEquals("662 / 60,000 credits", v.meters.first { it.label == "Weekly" }.detail)
    }

    @Test
    fun failedZaiReadIsMarkedStaleNotHidden() {
        val body = """{"zai":{"ok":false,"error":"x","five_hour":{"cap":12000,"used":150},"weekly":{"cap":60000,"used":662}}}"""
        assertTrue(view(body).meters.all { it.stale })
    }

    @Test
    fun perWindowStaleFromTheTrackerIsHonoured() {
        val body = """{"providers":{"list":[{"provider":"gemini","stale":false,"windows":[
            {"cap":100,"label":"current","measured":true,"unit":"percent","used":0,"stale":false},
            {"cap":100,"label":"weekly","measured":true,"unit":"percent","used":3,"stale":true}]}]}}"""
        val ms = view(body).meters
        assertFalse(ms.first { it.label == "current" }.stale)
        assertTrue(ms.first { it.label == "weekly" }.stale)
        assertEquals("3%", ms.first { it.label == "weekly" }.detail)
    }

    @Test
    fun unmeasuredWindowsAndMissingBlocksProduceNoMetersAndNoCrash() {
        val body = """{"providers":{"list":[{"provider":"gemini","windows":[{"cap":100,"label":"x","measured":false,"unit":"percent","used":50}]}]}}"""
        assertTrue(view(body).meters.isEmpty())
        assertTrue(view("""{"server_time":"t"}""").meters.isEmpty())
        assertEquals(1, view("""{"cursor":{"used":5,"limit":1000}}""").meters.size)
    }

    @Test
    fun providerListCursorAndZaiAreNotDrawnTwice() {
        val body = """{"cursor":{"used":5,"limit":1000},"providers":{"list":[
            {"provider":"cursor","windows":[{"cap":1000,"label":"cycle","measured":true,"unit":"requests","used":5}]},
            {"provider":"zai","windows":[{"cap":12000,"label":"5h","measured":true,"unit":"credits","used":1}]},
            {"provider":"gemini","windows":[{"cap":100,"label":"current","measured":true,"unit":"percent","used":1}]}]}}"""
        val groups = view(body).meters.map { it.group }
        assertEquals(listOf("Cursor", "Gemini"), groups)
    }

    @Test
    fun percentIsClampedAndZeroCapIsZero() {
        val over = view("""{"cursor":{"used":2000,"limit":1000}}""").meters.single()
        assertEquals(100.0, over.percent, 0.0)
        val zero = view("""{"cursor":{"used":5,"limit":0}}""").meters.single()
        assertEquals(0.0, zero.percent, 0.0)
    }

    @Test
    fun contextWindowIsReadWhenPresent() {
        val v = view(live)
        assertNotNull(v.context)
        assertTrue(v.context!!.second in 0.0..100.0)
    }

    @Test
    fun garbageIsAnErrorNotAnException() {
        assertTrue(UsageParser.parse("not json").isFailure)
        assertTrue(UsageParser.parse("[1,2]").isFailure)
    }

    @Test
    fun thousandsFormatsLikeTheDesktop() {
        assertEquals("22,280", UsageParser.thousands(22280.0))
        assertEquals("999", UsageParser.thousands(999.0))
        assertEquals("1,000", UsageParser.thousands(1000.0))
        assertEquals("-1,234", UsageParser.thousands(-1234.0))
    }

    @Test
    fun usageUrlIsTheDialogHostOnTheDashboardPort() {
        assertEquals("http://100.125.242.92:8777", UsageParser.usageBaseUrl("http://100.125.242.92:8080"))
        assertEquals("http://host:8777", UsageParser.usageBaseUrl("http://host"))
        assertEquals("https://h.example:8777", UsageParser.usageBaseUrl("https://h.example:443/x"))
        assertEquals("http://127.0.0.1:8777", UsageParser.usageBaseUrl("???"))
    }

    @Test
    fun paceMeterSaysWhetherTheRateFinishesTheCycle() {
        val body = """{"cursor":{"used":630,"limit":1000},"providers":{"list":[{"provider":"cursor","pace":{"limit":1000,"projected_total":2362.5,"daily_budget_left":16.82},"windows":[]}]}}"""
        val pace = view(body).meters.first { it.label == "Pace" }
        assertEquals(100.0, pace.percent, 0.0)
        assertTrue(pace.detail, pace.detail.contains("over by 1,363"))
        assertTrue(pace.detail, pace.detail.contains("17 requests per day"))
        val fine = view("""{"providers":{"list":[{"provider":"cursor","pace":{"limit":1000,"projected_total":500.0}}]}}""").meters.single()
        assertEquals(50.0, fine.percent, 0.0)
        assertFalse(fine.detail.contains("over by"))
    }

    @Test
    fun aFailedCursorReadIsAVisibleStaleRowNotAMissingOne() {
        val m = view("""{"cursor_status":{"state":"error"}}""").meters.single()
        assertEquals("Cursor", m.group)
        assertTrue(m.stale)
        assertTrue(m.detail.contains("error"))
        // A healthy reader with no block yet adds nothing, and a present block wins.
        assertTrue(view("""{"cursor_status":{"state":"ok"}}""").meters.isEmpty())
        assertEquals(1, view("""{"cursor":{"used":5,"limit":1000},"cursor_status":{"state":"error"}}""").meters.size)
    }

    @Test
    fun hostMemoryIsAFleetMeter() {
        val m = view("""{"host":{"hostname":"Obsidian","load":[1,2,3],"mem":{"total_mb":31932,"used_pct":36.3}}}""").meters.single()
        assertEquals("Fleet: Obsidian", m.group)
        assertEquals(36.3, m.percent, 0.0)
        assertEquals("36% of RAM in use", m.detail)
    }
}
