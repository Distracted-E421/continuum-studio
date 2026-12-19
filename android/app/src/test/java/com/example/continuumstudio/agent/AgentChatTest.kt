package com.example.continuumstudio.agent

import com.example.continuumstudio.data.AgentChat
import com.example.continuumstudio.data.AgentEvent
import com.example.continuumstudio.data.ChatMessage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentChatTest {
    @Test
    fun `gateway frames parse to events`() {
        assertEquals(AgentEvent.Token("Hi"), AgentChat.parseLine("""data: {"type":"token","text":"Hi"}"""))
        assertEquals(AgentEvent.Thinking("hm"), AgentChat.parseLine("""data:{"type":"thinking","text":"hm"}"""))
        assertEquals(
            AgentEvent.ToolCall("read_file", """{"path":"x"}"""),
            AgentChat.parseLine("""data: {"type":"tool_call","name":"read_file","args":"{\"path\":\"x\"}"}"""),
        )
        assertEquals(AgentEvent.Done("deep"), AgentChat.parseLine("""data: {"type":"done","profile":"deep"}"""))
        assertEquals(AgentEvent.Error("boom"), AgentChat.parseLine("""data: {"type":"error","message":"boom"}"""))
    }

    @Test
    fun `a stream survives frames it does not understand`() {
        listOf("", ": keep-alive", "event: ping", """{"type":"token","text":"no prefix"}""", "data:", "data: not json", """data: {"type":"future_thing"}""", """data: {"no":"type"}""")
            .forEach { assertNull("'$it'", AgentChat.parseLine(it)) }
    }

    @Test
    fun `tokens accumulate into the assistant placeholder`() {
        var m = listOf(ChatMessage("user", "q"), ChatMessage("assistant", ""))
        m = AgentChat.reduce(m, AgentEvent.Thinking("a"))
        m = AgentChat.reduce(m, AgentEvent.Token("Hel"))
        m = AgentChat.reduce(m, AgentEvent.Token("lo"))
        m = AgentChat.reduce(m, AgentEvent.ToolCall("list_projects", "{}"))
        assertEquals("Hello", m.last().content)
        assertEquals("a", m.last().thinking)
        assertEquals(listOf("list_projects({})"), m.last().tools)
        assertEquals("q", m.first().content)
    }

    @Test
    fun `events never touch a user message`() {
        val m = listOf(ChatMessage("user", "q"))
        assertEquals(m, AgentChat.reduce(m, AgentEvent.Token("x")))
    }

    @Test
    fun `an error in an empty answer becomes the answer and marks it failed`() {
        val m = AgentChat.reduce(listOf(ChatMessage("assistant", "")), AgentEvent.Error("down"))
        assertEquals("down", m.last().content)
        assertTrue(m.last().failed)
    }

    @Test
    fun `an error mid answer keeps what was said`() {
        val m = AgentChat.reduce(listOf(ChatMessage("assistant", "partial")), AgentEvent.Error("cut"))
        assertTrue(m.last().content.startsWith("partial"))
        assertTrue(m.last().content.contains("cut"))
    }

    @Test
    fun `request body drops the placeholder, failed turns and thinking`() {
        val body = AgentChat.requestBody(
            listOf(
                ChatMessage("user", "first"),
                ChatMessage("assistant", "bad", failed = true),
                ChatMessage("assistant", "ok", thinking = "secret scratchpad"),
                ChatMessage("user", "second"),
                ChatMessage("assistant", ""),
            ),
            slider = 80, tools = true,
        )
        val o = Json.parseToJsonElement(body).jsonObject
        val msgs = o["messages"]!!.jsonArray.map { it.jsonObject["content"]!!.jsonPrimitive.content }
        assertEquals(listOf("first", "ok", "second"), msgs)
        assertTrue(!body.contains("secret scratchpad"))
        assertEquals("80", o["slider"]!!.jsonPrimitive.content)
    }

    @Test
    fun `request history is bounded to the newest turns`() {
        val many = (1..50).map { ChatMessage(if (it % 2 == 1) "user" else "assistant", "m$it") }
        val msgs = Json.parseToJsonElement(AgentChat.requestBody(many, 50, true)).jsonObject["messages"]!!.jsonArray
        assertEquals(AgentChat.MAX_HISTORY, msgs.size)
        assertEquals("m50", msgs.last().jsonObject["content"]!!.jsonPrimitive.content)
    }

    @Test
    fun `slider is clamped and its label matches the gateway cut points`() {
        val o = Json.parseToJsonElement(AgentChat.requestBody(listOf(ChatMessage("user", "x")), 900, false)).jsonObject
        assertEquals("100", o["slider"]!!.jsonPrimitive.content)
        assertEquals("false", o["tools"]!!.jsonPrimitive.content)
        assertEquals(listOf("Fast", "Fast", "Balanced", "Balanced", "Deep", "Deep"),
            listOf(0, 33, 34, 66, 67, 100).map(AgentChat::profileLabel))
    }

    @Test
    fun `gateway addresses are normalised or refused`() {
        assertEquals("http://100.1.2.3:8090", AgentChat.normalizeUrl(" 100.1.2.3:8090/ "))
        assertEquals("https://x.example", AgentChat.normalizeUrl("https://x.example/"))
        listOf("", "   ", "http://", "http://:8090", "a b").forEach { assertNull("'$it'", AgentChat.normalizeUrl(it)) }
    }
}
