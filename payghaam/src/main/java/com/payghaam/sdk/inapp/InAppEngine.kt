package com.payghaam.sdk.inapp

// Port of packages/shared/src/in-app-engine.ts in the server repo. The rules
// are in conformance/in-app/README.md there and pinned by cases.json, which
// this module's tests run unchanged. Keep this a line-by-line port: the web
// and iOS engines follow the same file, and a "simplification" here is a
// behaviour only one platform has. Rule numbers refer to that README.
//
// Values from JSON are plain Kotlin: String, Number, Boolean, null, Map, List.
// org.json is deliberately not used here, so the engine runs in JVM unit tests
// where Android's org.json is a stub.

data class InAppCondition(val property: String, val operator: String, val value: Any?, val hasValue: Boolean)

data class InAppTrigger(
    val type: String,
    val seconds: Double? = null,
    val name: String? = null,
    val conditions: List<InAppCondition> = emptyList(),
    val pattern: String? = null,
)

data class InAppFrequency(
    val maxImpressions: Int? = null,
    val maxPerSession: Int? = null,
    val minIntervalSeconds: Double? = null,
)

/** Rule 5's "only when" conditions; null is no condition. */
data class InAppConditions(
    val minSessionSeconds: Double? = null,
    val minSecondsSinceLastInApp: Double? = null,
)

/** What the engine needs to decide; content travels separately. */
data class InAppEngineMessage(
    val id: String,
    val kind: String,
    val triggers: List<InAppTrigger>,
    val screens: List<String>,
    val priority: Int,
    val frequency: InAppFrequency,
    /** Milliseconds since the Unix epoch, or null. */
    val endsAt: Double?,
    val conditions: InAppConditions = InAppConditions(),
    /** The design asks for push permission; rule 5 skips it once push is allowed. */
    val asksPushPermission: Boolean = false,
) {
    companion object {
        /**
         * Reads the sync wire shape. [endsAtMs] is passed in because the server
         * sends an ISO string and the conformance cases send seconds from an epoch.
         */
        fun parse(raw: Map<String, Any?>, endsAtMs: Double?): InAppEngineMessage? {
            val id = raw["id"] as? String ?: return null
            val kind = raw["kind"] as? String ?: return null
            val triggers = (raw["triggers"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().map { t ->
                val conditions = (t["where"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().map { c ->
                    InAppCondition(
                        property = c["property"] as? String ?: "",
                        operator = c["operator"] as? String ?: "",
                        value = c["value"],
                        hasValue = c.containsKey("value"),
                    )
                }
                InAppTrigger(
                    type = t["type"] as? String ?: "",
                    seconds = (t["seconds"] as? Number)?.toDouble(),
                    name = t["name"] as? String,
                    conditions = conditions,
                    pattern = t["pattern"] as? String,
                )
            }
            val f = raw["frequency"] as? Map<*, *> ?: emptyMap<String, Any?>()
            return InAppEngineMessage(
                id = id,
                kind = kind,
                triggers = triggers,
                screens = (raw["screens"] as? List<*>).orEmpty().filterIsInstance<String>(),
                priority = (raw["priority"] as? Number)?.toInt() ?: 0,
                frequency = InAppFrequency(
                    maxImpressions = (f["maxImpressions"] as? Number)?.toInt(),
                    maxPerSession = (f["maxPerSession"] as? Number)?.toInt(),
                    minIntervalSeconds = (f["minIntervalSeconds"] as? Number)?.toDouble(),
                ),
                endsAt = endsAtMs,
                conditions = (raw["conditions"] as? Map<*, *>).let { c ->
                    InAppConditions(
                        minSessionSeconds = (c?.get("minSessionSeconds") as? Number)?.toDouble(),
                        minSecondsSinceLastInApp = (c?.get("minSecondsSinceLastInApp") as? Number)?.toDouble(),
                    )
                },
                asksPushPermission = raw["asksPushPermission"] as? Boolean ?: false,
            )
        }
    }
}

data class InAppHistoryEntry(val impressions: Int, /** Milliseconds since the Unix epoch. */ val lastShownAt: Double?)

object InAppRules {
    private val KNOWN_KINDS = setOf("HTML", "SELF_HANDLED")
    private val KNOWN_TRIGGERS = setOf("app_open", "session_duration", "event", "page_url")
    private val KNOWN_OPERATORS = setOf("eq", "neq", "gt", "gte", "lt", "lte", "contains", "exists")

    /** Rule 1: a message the engine cannot fully understand is never shown. */
    fun isUsable(message: InAppEngineMessage): Boolean {
        if (message.kind !in KNOWN_KINDS) return false
        return message.triggers.all { t ->
            t.type in KNOWN_TRIGGERS && t.conditions.all { it.operator in KNOWN_OPERATORS }
        }
    }

    /**
     * JavaScript strict equality over JSON values: `5` and `"5"` differ, `5`
     * and `5.0` are the same number, `true` is not `1`. Kotlin's `==` gets the
     * number case wrong (Int 5 != Double 5.0), hence this.
     */
    fun jsonEquals(a: Any?, b: Any?): Boolean = when {
        a == null || b == null -> a == null && b == null
        a is Boolean || b is Boolean -> a is Boolean && b is Boolean && a == b
        a is Number && b is Number -> a.toDouble() == b.toDouble()
        a is String && b is String -> a == b
        // Objects and arrays compare by identity in JavaScript; a value parsed
        // from JSON is never the same object as the condition's, so never equal.
        else -> false
    }

    /** Rule 4: one property condition against an event's properties. */
    fun conditionHolds(condition: InAppCondition, properties: Map<String, Any?>): Boolean {
        var actual: Any? = properties
        for (key in condition.property.split(".")) {
            val map = actual as? Map<*, *> ?: return false
            actual = map[key]
        }
        if (actual == null) return false
        val expected = if (condition.hasValue) condition.value else null
        return when (condition.operator) {
            "exists" -> true
            "eq" -> condition.hasValue && jsonEquals(actual, expected)
            "neq" -> !(condition.hasValue && jsonEquals(actual, expected))
            "gt", "gte", "lt", "lte" -> {
                if (actual !is Number || actual is Boolean || expected !is Number) return false
                val a = actual.toDouble()
                val e = expected.toDouble()
                when (condition.operator) {
                    "gt" -> a > e
                    "gte" -> a >= e
                    "lt" -> a < e
                    else -> a <= e
                }
            }
            "contains" -> actual is String && expected is String && actual.contains(expected)
            else -> false
        }
    }

    /** Rule 3: a page path against a `page_url` pattern. `*` is the only wildcard. */
    fun pageMatches(pattern: String, path: String): Boolean {
        val bare = path.split('?', '#')[0]
        // Matched by hand rather than through a Regex built from the pattern, so
        // no character an author typed can mean anything but itself.
        val parts = pattern.split("*")
        if (parts.size == 1) return bare == pattern
        val first = parts.first()
        val last = parts.last()
        if (!bare.startsWith(first) || bare.length < first.length + last.length) return false
        if (!bare.endsWith(last)) return false
        var pos = first.length
        val end = bare.length - last.length
        for (middle in parts.subList(1, parts.size - 1)) {
            val found = bare.indexOf(middle, pos)
            if (found == -1 || found + middle.length > end) return false
            pos = found + middle.length
        }
        return true
    }
}

private sealed class Fired(val type: String) {
    object AppOpen : Fired("app_open")
    class SessionDuration(val elapsedSeconds: Double) : Fired("session_duration")
    class Event(val name: String, val properties: Map<String, Any?>) : Fired("event")
    class PageUrl(val path: String) : Fired("page_url")
}

/** [now] returns milliseconds since the Unix epoch. */
class InAppEngine(private val now: () -> Double) {
    var messages: List<InAppEngineMessage> = emptyList()
        private set
    private val history = mutableMapOf<String, InAppHistoryEntry>()
    private var sessionCounts = mutableMapOf<String, Int>()
    private var sessionStartedAt: Double? = null
    private var durationFired = mutableSetOf<String>()
    private var queue = mutableListOf<String>()
    private var screen: String? = null
    private var paused = false
    private var pushGranted = false
    var displayed: String? = null
        private set

    /** What [show] changed, so [renderFailed] can put it back. */
    private var undoShow: Triple<String, InAppHistoryEntry?, Int?>? = null

    /** Restore stored history, as the SDK does at launch. */
    fun restoreHistory(entries: Map<String, InAppHistoryEntry>) {
        history.putAll(entries)
    }

    /** Everything shown so far, for the SDK to persist. Not in the reference engine. */
    fun exportHistory(): Map<String, InAppHistoryEntry> = history.toMap()

    /** Rule 10. */
    fun sync(messages: List<InAppEngineMessage>) {
        this.messages = messages.filter(InAppRules::isUsable)
        val ids = this.messages.map { it.id }.toSet()
        queue = queue.filter { it in ids }.toMutableList()
    }

    /** Rule 2. */
    fun startSession() {
        sessionCounts = mutableMapOf()
        queue = mutableListOf()
        sessionStartedAt = now()
        durationFired = mutableSetOf()
        fire(Fired.AppOpen)
    }

    fun logEvent(name: String, properties: Map<String, Any?> = emptyMap()) {
        fire(Fired.Event(name, properties))
    }

    fun setScreen(name: String?) {
        screen = name
    }

    /** Whether the app may show push notifications; the SDK reports changes. */
    fun setPushPermission(granted: Boolean) {
        pushGranted = granted
    }

    fun setPage(path: String) {
        fire(Fired.PageUrl(path))
    }

    /** Check `session_duration` triggers; the SDK calls this from a timer. */
    fun tick() {
        val started = sessionStartedAt ?: return
        fire(Fired.SessionDuration((now() - started) / 1000))
    }

    fun dismiss() {
        displayed = null
        undoShow = null
        if (!paused) drain()
    }

    /**
     * The message on screen never reached the user: its page failed to load or
     * did not become ready in time. Not in the reference engine, which counts an
     * impression when it decides to show (rule 7) and knows nothing of
     * rendering. Without this, a slow WebView spent the message's session cap
     * and a lifetime impression on something nobody saw.
     *
     * The failed message is left out of this drain, so a page that always fails
     * is retried at its next trigger rather than in a tight loop.
     */
    fun renderFailed() {
        val (id, entry, count) = undoShow ?: return
        if (displayed != id) return
        if (entry == null) history.remove(id) else history[id] = entry
        if (count == null) sessionCounts.remove(id) else sessionCounts[id] = count
        displayed = null
        undoShow = null
        queue.remove(id)
        if (!paused) drain()
    }

    fun pause() {
        paused = true
    }

    fun resume() {
        paused = false
        if (displayed == null) drain()
    }

    fun queued(): List<String> = queue.toList()

    fun historyFor(id: String): InAppHistoryEntry? = history[id]

    private fun fire(fired: Fired) {
        val matched = messages.filter { triggeredBy(it, fired) }
        // Rule 3: a duration fires once per session for every message it matched,
        // winner or not. Marking only the winner would let the losers fire on the
        // next tick and queue behind it, chaining messages one trigger produced.
        if (fired is Fired.SessionDuration) matched.forEach { durationFired.add(it.id) }
        // Rule 6: the first eligible match in synced order wins; the rest are dropped.
        val winner = matched.firstOrNull { eligible(it) } ?: return
        // Rule 7.
        if (displayed == null && !paused) {
            show(winner)
        } else if (displayed != winner.id && winner.id !in queue) {
            queue.add(winner.id)
        }
    }

    private fun triggeredBy(message: InAppEngineMessage, fired: Fired): Boolean =
        message.triggers.any { t ->
            if (t.type != fired.type) return@any false
            when (fired) {
                is Fired.AppOpen -> true
                is Fired.SessionDuration ->
                    t.seconds != null && fired.elapsedSeconds >= t.seconds && message.id !in durationFired
                is Fired.Event ->
                    t.name == fired.name && t.conditions.all { InAppRules.conditionHolds(it, fired.properties) }
                is Fired.PageUrl -> t.pattern != null && InAppRules.pageMatches(t.pattern, fired.path)
            }
        }

    /** Rule 5. */
    private fun eligible(message: InAppEngineMessage): Boolean {
        val now = now()
        if (message.endsAt != null && now >= message.endsAt) return false
        if (message.screens.isNotEmpty() && (screen == null || screen !in message.screens)) return false
        val h = history[message.id]
        val f = message.frequency
        if (f.maxImpressions != null && (h?.impressions ?: 0) >= f.maxImpressions) return false
        if (f.maxPerSession != null && (sessionCounts[message.id] ?: 0) >= f.maxPerSession) return false
        val last = h?.lastShownAt
        if (f.minIntervalSeconds != null && last != null && now - last < f.minIntervalSeconds * 1000) return false
        val c = message.conditions
        if (c.minSessionSeconds != null) {
            val started = sessionStartedAt ?: return false
            if (now - started < c.minSessionSeconds * 1000) return false
        }
        if (c.minSecondsSinceLastInApp != null) {
            // A message still on screen counts as shown now; otherwise a
            // long-open one uses up the gap and the next opens back to back.
            if (displayed != null) return false
            // From history, so the gap holds across an app restart.
            val lastAny = history.values.mapNotNull { it.lastShownAt }.maxOrNull()
            if (lastAny != null && now - lastAny < c.minSecondsSinceLastInApp * 1000) return false
        }
        if (message.asksPushPermission && pushGranted) return false
        return true
    }

    private fun show(message: InAppEngineMessage) {
        undoShow = Triple(message.id, history[message.id], sessionCounts[message.id])
        displayed = message.id
        val h = history[message.id] ?: InAppHistoryEntry(0, null)
        history[message.id] = InAppHistoryEntry(h.impressions + 1, now())
        sessionCounts[message.id] = (sessionCounts[message.id] ?: 0) + 1
    }

    /** Rule 8. */
    private fun drain() {
        val stillEligible = messages.filter { it.id in queue && eligible(it) }
        queue = stillEligible.drop(1).map { it.id }.toMutableList()
        stillEligible.firstOrNull()?.let { show(it) }
    }
}
