package dev.continuumlogic.continuumstudio.data

import java.io.File

/**
 * Conversation and document storage on disk.
 *
 * Files rather than a database: the payloads are small, the access pattern is "open one chat at a
 * time", and a plain JSON file is inspectable with `adb pull` when something goes wrong. The whole
 * point of this store is that a conversation survives the app being killed, which the previous
 * in-memory-only state did not.
 *
 * [dir] is injectable so the logic can be tested on the JVM without an Android context.
 */
class ChatStore(private val dir: File) {

    private val chatsDir = File(dir, "chats")
    private val docsDir = File(dir, "docs")

    init {
        chatsDir.mkdirs()
        docsDir.mkdirs()
    }

    // ---- conversations ----

    /**
     * Every saved conversation, newest first.
     *
     * A single unreadable file must not hide the rest of the history, so a parse failure drops
     * that one conversation and carries on. Losing one chat is recoverable; losing the list is not.
     */
    fun list(): List<ChatConversation> =
        chatsDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            .orEmpty()
            .mapNotNull { readChat(it) }
            .sortedByDescending { it.updatedAt }

    fun load(id: String): ChatConversation? {
        val f = File(chatsDir, "$id.json")
        return if (f.isFile) readChat(f) else null
    }

    private fun readChat(f: File): ChatConversation? = runCatching {
        chatJson.decodeFromString(ChatConversation.serializer(), f.readText())
    }.getOrNull()

    /**
     * Write a conversation, stamping `updatedAt`.
     *
     * Written to a temp file and renamed, so a process death mid-write leaves the previous
     * version intact instead of a truncated file that fails to parse.
     */
    fun save(chat: ChatConversation): ChatConversation {
        val stamped = chat.copy(updatedAt = System.currentTimeMillis())
        val target = File(chatsDir, "${stamped.id}.json")
        val tmp = File(chatsDir, "${stamped.id}.json.tmp")
        tmp.writeText(chatJson.encodeToString(ChatConversation.serializer(), stamped))
        if (!tmp.renameTo(target)) {
            // rename fails across filesystems and on some Android storage; fall back to a copy.
            target.writeText(tmp.readText())
            tmp.delete()
        }
        return stamped
    }

    fun delete(id: String): Boolean = File(chatsDir, "$id.json").delete()

    /**
     * The title shown in a conversation list: the first thing the user asked.
     *
     * Derived rather than stored by hand so a chat can never be saved without one.
     */
    fun titleFor(chat: ChatConversation): String =
        chat.turns.firstOrNull { it.isUser }?.text
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.take(60)
            ?.ifBlank { null }
            ?: "New chat"

    // ---- documents ----

    fun listDocs(): List<SavedDoc> =
        docsDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            .orEmpty()
            .mapNotNull { f ->
                runCatching {
                    chatJson.decodeFromString(SavedDoc.serializer(), f.readText())
                }.getOrNull()
            }
            .sortedByDescending { it.savedAt }

    fun saveDoc(doc: SavedDoc): SavedDoc {
        val target = File(docsDir, "${doc.id}.json")
        target.writeText(chatJson.encodeToString(SavedDoc.serializer(), doc))
        return doc
    }

    fun deleteDoc(id: String): Boolean = File(docsDir, "$id.json").delete()

    companion object {
        /**
         * Where history lives inside the app's private files dir.
         *
         * Deliberately NOT the cache dir: the OS clears caches under pressure, and a conversation
         * the user asked to keep must not be the first thing evicted.
         */
        const val DIR_NAME = "local_chats"
    }
}
