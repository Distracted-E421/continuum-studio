package com.example.continuumstudio.service.tts

/**
 * Which dialogs have already been read aloud automatically, shared by every surface that can do it.
 *
 * Two surfaces auto-read a dialog: the screen's ViewModel and the notification service. With the
 * app in the foreground both receive the same dialog. The player stops whatever is playing when a
 * new script starts, so the second surface did not stay quiet, it cut the first one off and began
 * again from the top. Whichever surface claims the dialog first is the one that speaks.
 *
 * This is only for automatic reads. A deliberate replay (the user pressing play) must not go
 * through it, or replay would do nothing.
 *
 * Pure Kotlin so it is testable on the JVM.
 */
object AutoReadLedger {
    private const val MAX_TRACKED = 64
    private val claimed = LinkedHashSet<String>()

    /** True the first time [dialogId] is claimed, false for every later claim. */
    @Synchronized
    fun claim(dialogId: String): Boolean = claimInto(claimed, dialogId)

    @Synchronized
    fun clearForTest() = claimed.clear()

    internal fun claimInto(set: LinkedHashSet<String>, dialogId: String): Boolean {
        if (dialogId.isBlank()) return true // nothing to key on; do not suppress
        if (!set.add(dialogId)) return false
        while (set.size > MAX_TRACKED) set.remove(set.first())
        return true
    }
}
