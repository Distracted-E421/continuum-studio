package dev.continuumlogic.continuumstudio.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The store exists so a conversation survives the app being killed. These tests check the things
 * that would silently break that promise: a write that leaves a half-file, one bad file hiding the
 * rest of the history, and a title that is empty so the list is unreadable.
 */
class ChatStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dir: java.io.File

    private fun store(): ChatStore {
        dir = tmp.newFolder()
        return ChatStore(dir)
    }

    /** Write a raw file into the store's chats dir, bypassing save(). */
    private fun writeRaw(name: String, content: String) {
        java.io.File(dir, "chats").let { d ->
            d.mkdirs()
            java.io.File(d, name).writeText(content)
        }
    }

    private fun chat(id: String = "c1", turns: List<ChatTurn> = emptyList()) =
        ChatConversation(id = id, title = "t", turns = turns)

    @Test
    fun `a saved conversation loads back with its turns`() {
        val s = store()
        val turns = listOf(
            ChatTurn(role = "user", text = "what is a monad"),
            ChatTurn(role = "assistant", text = "a burrito", model = "qwen")
        )
        s.save(chat(turns = turns))

        val loaded = s.load("c1")
        assertNotNull(loaded)
        assertEquals(2, loaded!!.turns.size)
        assertEquals("what is a monad", loaded.turns[0].text)
        assertTrue(loaded.turns[0].isUser)
        assertEquals("qwen", loaded.turns[1].model)
    }

    @Test
    fun `list is newest first`() {
        val s = store()
        val older = s.save(chat("old")).copy(updatedAt = 1_000)
        // write the old timestamp back so ordering has something to sort
        s.save(older)
        Thread.sleep(5)
        s.save(chat("new"))

        val ids = s.list().map { it.id }
        assertEquals("new", ids.first())
    }

    @Test
    fun `one corrupt file does not hide the rest of the history`() {
        val s = store()
        s.save(chat("good"))
        // A truncated file is exactly what a process death mid-write used to leave behind.
        writeRaw("bad.json", "{\"id\":\"bad\",")

        val ids = s.list().map { it.id }
        assertEquals(listOf("good"), ids)
    }

    @Test
    fun `deleting removes it from the list`() {
        val s = store()
        s.save(chat("gone"))
        assertTrue(s.delete("gone"))
        assertNull(s.load("gone"))
        assertTrue(s.list().isEmpty())
    }

    @Test
    fun `title comes from the first user turn`() {
        val s = store()
        val c = chat(
            turns = listOf(
                ChatTurn(role = "user", text = "  how   do I\nflush dns  "),
                ChatTurn(role = "assistant", text = "ipconfig")
            )
        )
        // Whitespace is collapsed: a title with newlines breaks the list row.
        assertEquals("how do I flush dns", s.titleFor(c))
    }

    @Test
    fun `a conversation with no user turn still gets a title`() {
        val s = store()
        assertEquals("New chat", s.titleFor(chat()))
    }

    @Test
    fun `a very long first prompt is truncated`() {
        val s = store()
        val long = "x".repeat(500)
        assertEquals(60, s.titleFor(chat(turns = listOf(ChatTurn("user", long)))).length)
    }

    @Test
    fun `docs round trip and delete`() {
        val s = store()
        s.saveDoc(SavedDoc(id = "d1", name = "notes", content = "hello"))
        assertEquals(1, s.listDocs().size)
        assertEquals("hello", s.listDocs().first().content)
        assertTrue(s.deleteDoc("d1"))
        assertTrue(s.listDocs().isEmpty())
    }

    @Test
    fun `unknown keys from a newer build do not break reading`() {
        val s = store()
        writeRaw(
            "fwd.json",
            """{"id":"fwd","title":"t","turns":[],"createdAt":1,"updatedAt":2,""" +
                """"somethingNew":"from a later version"}"""
        )
        assertNotNull(s.load("fwd"))
    }
}
