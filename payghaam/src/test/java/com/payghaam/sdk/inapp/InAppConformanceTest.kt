package com.payghaam.sdk.inapp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * Runs conformance/in-app/cases.json (copied unchanged from the server repo
 * into test resources) against this SDK's engine. The reference engine, iOS
 * and web run the same file; a failing case is a rule this platform
 * implements differently, never a case to edit locally.
 */
class InAppConformanceTest {
    private val root = JSONObject(
        requireNotNull(javaClass.classLoader?.getResource("in-app-cases.json")) { "in-app-cases.json missing" }.readText(),
    )
    private val epochMs = Instant.parse(root.getString("epoch")).toEpochMilli().toDouble()
    private val defaults = InAppJson.toMap(root.getJSONObject("messageDefaults"))
    private fun toMs(seconds: Double) = epochMs + seconds * 1000

    private fun message(raw: Map<String, Any?>): InAppEngineMessage {
        val merged = defaults + raw
        val endsAt = (merged["endsAt"] as? Number)?.let { toMs(it.toDouble()) }
        return requireNotNull(InAppEngineMessage.parse(merged, endsAt))
    }

    private fun messages(arr: JSONArray?): List<InAppEngineMessage> =
        InAppJson.toList(arr ?: JSONArray()).filterIsInstance<Map<String, Any?>>().map(::message)

    @Test
    fun everyConformanceCase() {
        assertEquals(1, root.getInt("version"))
        val cases = root.getJSONArray("cases")
        // Guards against a resource path that silently reads nothing.
        assertTrue(cases.length() > 30)

        val failures = mutableListOf<String>()
        for (ci in 0 until cases.length()) {
            val c = cases.getJSONObject(ci)
            val name = c.getString("name")
            var now = epochMs
            val engine = InAppEngine { now }
            c.optJSONObject("history")?.let { h ->
                engine.restoreHistory(h.keys().asSequence().associateWith { id ->
                    val e = h.getJSONObject(id)
                    InAppHistoryEntry(
                        e.getInt("impressions"),
                        if (e.isNull("lastShownAt")) null else toMs(e.getDouble("lastShownAt")),
                    )
                })
            }
            engine.sync(messages(c.getJSONArray("messages")))

            val steps = c.getJSONArray("steps")
            for (i in 0 until steps.length()) {
                val step = steps.getJSONObject(i)
                val at = step.getDouble("at")
                now = toMs(at)
                val action = step.getString("action")
                when (action) {
                    "session_start" -> engine.startSession()
                    "event" -> engine.logEvent(
                        step.optString("name"),
                        step.optJSONObject("properties")?.let(InAppJson::toMap) ?: emptyMap(),
                    )
                    "screen" -> engine.setScreen(if (step.isNull("name")) null else step.optString("name"))
                    "page" -> engine.setPage(step.optString("path"))
                    "tick" -> engine.tick()
                    "dismiss" -> engine.dismiss()
                    "pause" -> engine.pause()
                    "resume" -> engine.resume()
                    "push_permission" -> engine.setPushPermission(step["granted"] as? Boolean ?: false)
                    "sync" -> engine.sync(messages(step.optJSONArray("messages")))
                    else -> { failures += "$name: unknown action $action in step $i"; continue }
                }
                val expect = step.optJSONObject("expect") ?: continue
                val where = "$name — step $i ($action at ${at}s)"
                val wanted = if (expect.isNull("displayed")) null else expect.getString("displayed")
                if (engine.displayed != wanted) failures += "$where: displayed ${engine.displayed}, expected $wanted"
                expect.optJSONArray("queue")?.let { q ->
                    val queue = (0 until q.length()).map { q.getString(it) }
                    if (engine.queued() != queue) failures += "$where: queue ${engine.queued()}, expected $queue"
                }
            }
        }
        assertTrue("\n" + failures.joinToString("\n"), failures.isEmpty())
    }
}
