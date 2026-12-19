package com.payghaam.sdk.inapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// A WebView that never became ready used to spend the message's session cap
// and a lifetime impression, so on a slow device the user lost the message
// without ever seeing it.
class InAppRenderFailedTest {
    private var clock = 1_000_000.0
    private fun msg(id: String, trigger: InAppTrigger = InAppTrigger(type = "app_open")) = InAppEngineMessage(
        id = id,
        kind = "HTML",
        triggers = listOf(trigger),
        screens = emptyList(),
        priority = 0,
        frequency = InAppFrequency(maxPerSession = 1, maxImpressions = 3),
        endsAt = null,
    )

    @Test
    fun aFailedRenderGivesTheImpressionBack() {
        val engine = InAppEngine { clock }
        engine.sync(listOf(msg("a")))
        engine.startSession()
        assertEquals("a", engine.displayed)

        engine.renderFailed()

        assertNull(engine.displayed)
        assertNull(engine.historyFor("a"))
        // Still eligible this session: the next trigger shows it.
        engine.logEvent("anything")
        engine.startSession()
        assertEquals("a", engine.displayed)
        assertEquals(1, engine.historyFor("a")?.impressions)
    }

    @Test
    fun earlierHistoryIsRestoredNotCleared() {
        val engine = InAppEngine { clock }
        engine.restoreHistory(mapOf("a" to InAppHistoryEntry(2, 5.0)))
        engine.sync(listOf(msg("a")))
        engine.startSession()
        engine.renderFailed()
        assertEquals(InAppHistoryEntry(2, 5.0), engine.historyFor("a"))
    }

    @Test
    fun theNextQueuedMessageShowsButTheFailedOneDoesNotRetryAtOnce() {
        val engine = InAppEngine { clock }
        engine.sync(listOf(msg("a"), msg("b", InAppTrigger(type = "event", name = "go"))))
        engine.startSession()
        engine.logEvent("go") // queued behind "a"
        assertEquals("a", engine.displayed)
        engine.renderFailed()
        assertEquals("b", engine.displayed)
    }

    @Test
    fun afterADismissalThereIsNothingToUndo() {
        val engine = InAppEngine { clock }
        engine.sync(listOf(msg("a")))
        engine.startSession()
        engine.dismiss()
        engine.renderFailed()
        assertEquals(1, engine.historyFor("a")?.impressions)
    }
}
