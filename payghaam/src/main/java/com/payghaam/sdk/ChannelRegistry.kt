package com.payghaam.sdk

import org.json.JSONObject

/**
 * Remembers which channel values this install last delivered to the server, so
 * an unchanged email, phone or token is not re-registered on every call.
 *
 * Why: apps call `addEmail` / `registerPushToken` on every launch, and each call
 * was its own request — and, while offline, its own queued op. One device
 * replayed 14 identical subscription POSTs within a second of reconnecting.
 *
 * Only the latest value per type is kept, so a changed value is never skipped:
 * A → B sends B, and A → B → A sends A again. Entries expire after
 * [refreshIntervalMs], so a channel deleted server-side (dashboard, retention)
 * comes back within a day rather than never.
 *
 * Only the current identity's entries are stored. Switching users re-sends each
 * channel once, which is what links it to the new user.
 */
internal class ChannelRegistry(
    private val storage: Storage,
    private val refreshIntervalMs: Long = 24L * 3600 * 1000,
    private val now: () -> Long = System::currentTimeMillis,
) {
    interface Storage {
        fun read(): String?
        fun write(value: String)
    }

    /**
     * True when exactly this value was delivered for this identity and type
     * within [refreshIntervalMs] — the only case a registration is skipped.
     */
    @Synchronized
    fun isFresh(identity: String, type: String, token: String): Boolean {
        val store = load() ?: return false
        if (store.optString("identity") != identity) return false
        val entry = store.optJSONObject("entries")?.optJSONObject(type) ?: return false
        return entry.optString("token") == token && now() - entry.optLong("sentAt") < refreshIntervalMs
    }

    @Synchronized
    fun markSent(identity: String, subscriptions: List<Map<String, Any?>>) {
        val store = load()?.takeIf { it.optString("identity") == identity }
            ?: JSONObject().put("identity", identity).put("entries", JSONObject())
        val entries = store.getJSONObject("entries")
        val at = now()
        for (sub in subscriptions) {
            val type = sub["type"] as? String ?: continue
            val token = sub["token"] as? String ?: continue
            entries.put(type, JSONObject().put("token", token).put("sentAt", at))
        }
        storage.write(store.toString())
    }

    /**
     * After a channel is removed, adding it back must reach the server even if
     * it is the same value that was registered a minute ago.
     */
    @Synchronized
    fun forget(identity: String, type: String) {
        val store = load() ?: return
        if (store.optString("identity") != identity) return
        store.optJSONObject("entries")?.remove(type)
        storage.write(store.toString())
    }

    private fun load(): JSONObject? {
        val raw = storage.read() ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }
}
