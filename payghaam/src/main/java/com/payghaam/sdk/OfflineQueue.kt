package com.payghaam.sdk

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * Persistent offline queue for fire-and-forget SDK calls (events, tags,
 * receipts, subscriptions). Calls that fail with a retryable error (network,
 * timeout, 5xx) are parked in Jetpack DataStore and drained FIFO on the next
 * app-foreground / successful send — offline activity is no longer lost.
 */
internal class OfflineQueue(
    context: Context,
    private val store: PayghaamStore,
    private val sender: (method: String, path: String, body: JSONObject) -> Unit,
) {
    constructor(
        context: Context,
        sender: (method: String, path: String, body: JSONObject) -> Unit,
    ) : this(context, PayghaamStore(context), sender)

    private val scope = CoroutineScope(Dispatchers.IO)

    @Volatile
    private var flushing = false

    companion object {
        private const val MAX_QUEUE = 200
        private const val MAX_AGE_MS = 7L * 24 * 3600 * 1000

        // ── Channel supersession ─────────────────────────────────────────────
        //
        // Every launch that failed to reach the server used to park another copy
        // of the same subscription, and the drain replays them back to back: one
        // device sent 14 identical registrations within a second of reconnecting.
        // A newer registration of a channel makes every older queued one for the
        // same user redundant, so it replaces them instead of joining them.

        /** The user an op is for and the channel types it registers. */
        internal data class ChannelOp(
            val externalId: String?,
            val anonymousId: String?,
            val types: Set<String>,
        ) {
            fun sameUser(other: ChannelOp): Boolean = when {
                externalId != null && other.externalId != null -> externalId == other.externalId
                anonymousId != null && other.anonymousId != null -> anonymousId == other.anonymousId
                else -> false
            }
        }

        /**
         * Null when the op registers no channel. Recognises the identify body's
         * `subscriptions`, the standalone `/subscriptions` route, and the legacy
         * `/users/{externalId}/subscriptions` route — queues persisted by SDK
         * versions before 0.1.8 still hold those, and they replay after an upgrade.
         */
        internal fun channelOp(method: String, path: String, body: JSONObject): ChannelOp? {
            if (method != "POST") return null
            val externalId = body.optString("externalId").takeIf { it.isNotEmpty() }
            val anonymousId = body.optString("anonymousId").takeIf { it.isNotEmpty() }
            val route = if (path.startsWith("/")) path else "/$path"
            if (route == "/users") {
                val subs = body.optJSONArray("subscriptions") ?: return null
                val types = (0 until subs.length())
                    .mapNotNull { subs.optJSONObject(it)?.optString("type")?.takeIf(String::isNotEmpty) }
                    .toSet()
                return if (types.isEmpty()) null else ChannelOp(externalId, anonymousId, types)
            }
            val type = body.optString("type").takeIf { it.isNotEmpty() } ?: return null
            if (route == "/subscriptions") return ChannelOp(externalId, anonymousId, setOf(type))
            val parts = route.trim('/').split('/')
            if (parts.size == 3 && parts[0] == "users" && parts[2] == "subscriptions") {
                val id = runCatching { java.net.URLDecoder.decode(parts[1], "UTF-8") }.getOrDefault(parts[1])
                return ChannelOp(id, null, setOf(type))
            }
            return null
        }

        /**
         * Fields an identify body can carry besides the user and its channels. An
         * op whose channels were all superseded is dropped only when it carries
         * none of these — a session ping or alias link still has to replay.
         */
        private val IDENTITY_ONLY_KEYS = setOf("externalId", "anonymousId", "userId", "language", "subscriptions")

        /**
         * [ops] with every channel the new op registers removed from older ops for
         * the same user. Pure, so it can be tested without DataStore.
         */
        internal fun supersede(
            ops: List<JSONObject>,
            method: String,
            path: String,
            body: JSONObject,
        ): MutableList<JSONObject> {
            val incoming = channelOp(method, path, body) ?: return ops.toMutableList()
            return ops.mapNotNull { op ->
                val oldBody = op.optJSONObject("body") ?: return@mapNotNull op
                val opPath = op.optString("path")
                val existing = channelOp(op.optString("method"), opPath, oldBody)
                if (existing == null || !existing.sameUser(incoming)) return@mapNotNull op

                val route = if (opPath.startsWith("/")) opPath else "/$opPath"
                if (route != "/users") {
                    // Standalone or legacy route: one channel per op.
                    return@mapNotNull if (incoming.types.containsAll(existing.types)) null else op
                }
                val copy = JSONObject(oldBody.toString())
                val subs = copy.getJSONArray("subscriptions")
                val kept = org.json.JSONArray()
                for (i in 0 until subs.length()) {
                    val sub = subs.optJSONObject(i)
                    if (sub == null || sub.optString("type") !in incoming.types) kept.put(sub)
                }
                if (kept.length() == 0) {
                    copy.remove("subscriptions")
                    val carriesMore = copy.keys().asSequence().any { it !in IDENTITY_ONLY_KEYS }
                    if (!carriesMore) return@mapNotNull null
                } else {
                    copy.put("subscriptions", kept)
                }
                JSONObject(op.toString()).put("body", copy)
            }.toMutableList()
        }

        /** 4xx (except 408/429) will never be accepted; everything else retries. */
        fun isRetryable(t: Throwable): Boolean = when (t) {
            is PayghaamApiException ->
                t.statusCode == 408 || t.statusCode == 429 || t.statusCode >= 500
            is IOException -> true
            else -> true
        }
    }

    @Synchronized
    private fun load(): MutableList<JSONObject> {
        val raw = store.getQueueRawSync() ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            val cutoff = System.currentTimeMillis() - MAX_AGE_MS
            MutableList(arr.length()) { arr.getJSONObject(it) }
                .filter { it.optLong("queuedAt") > cutoff }
                .toMutableList()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    @Synchronized
    private fun save(ops: List<JSONObject>) {
        val arr = JSONArray()
        ops.forEach { arr.put(it) }
        val raw = arr.toString()
        scope.launch {
            store.setQueueRaw(raw)
        }
    }

    @Synchronized
    fun enqueue(method: String, path: String, body: JSONObject) {
        val ops = supersede(load(), method, path, body)
        ops.add(
            JSONObject()
                .put("method", method)
                .put("path", path)
                .put("body", body)
                .put("queuedAt", System.currentTimeMillis()),
        )
        while (ops.size > MAX_QUEUE) ops.removeAt(0)
        save(ops)
        Log.w("Payghaam", "queued $method $path (queue depth now ${ops.size})")
    }

    /**
     * Drain FIFO. Stops at the first retryable failure (still offline); drops
     * ops the server permanently rejects. Safe to call repeatedly.
     */
    fun flush() {
        if (flushing) return
        flushing = true
        try {
            while (true) {
                val ops = load()
                val op = ops.firstOrNull() ?: return
                val method = op.getString("method")
                val path = op.getString("path")
                try {
                    sender(method, path, op.getJSONObject("body"))
                    Log.i("Payghaam", "drained queued $method $path")
                } catch (t: Throwable) {
                    if (isRetryable(t)) {
                        Log.w("Payghaam", "still offline, keeping queued $method $path: $t")
                        return // still offline — retry later
                    }
                    Log.e("Payghaam", "dropping permanently-rejected $method $path: $t")
                    // permanently rejected: fall through and drop
                }
                val after = load()
                if (after.isNotEmpty()) after.removeAt(0)
                save(after)
            }
        } finally {
            flushing = false
        }
    }
}
