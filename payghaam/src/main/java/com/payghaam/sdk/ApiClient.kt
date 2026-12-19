package com.payghaam.sdk

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/** Thin REST client for the `/api/sdk` endpoints. */
internal class ApiClient(private val config: PayghaamConfig) {
    var identityHash: String? = null

    /** Installed by Payghaam.initialize; parks retryable failures offline. */
    var queue: OfflineQueue? = null

    private fun headers(): Map<String, String> = buildMap {
        put("Content-Type", "application/json")
        put("Authorization", "Bearer ${config.apiKey}")
        put("X-Api-Key", config.apiKey)
        identityHash?.let { put("X-Payghaam-Identity-Hash", it) }
    }

    fun identify(
        externalId: String? = null,
        anonymousId: String? = null,
        language: String? = null,
        aliases: List<Map<String, String>>? = null,
        tags: Map<String, Any?>? = null,
        deviceContext: Map<String, Any?>? = null,
    ): JSONObject = post("/users", identifyBody(externalId, anonymousId, language, aliases, tags, deviceContext, null))

    /**
     * Identify carrying every channel for this user in `subscriptions` — the
     * server upserts each one in the same transaction it uses for
     * /sdk/subscriptions. Reports [SendOutcome.QUEUED] rather than pretending a
     * parked request was sent, so a channel is only remembered as registered
     * once the server has it.
     */
    fun identifyBatch(
        externalId: String?,
        anonymousId: String?,
        language: String?,
        deviceContext: Map<String, Any?>?,
        subscriptions: List<Map<String, Any?>>,
    ): SendOutcome = sendWithOutcome(
        "POST",
        "/users",
        identifyBody(externalId, anonymousId, language, null, null, deviceContext, subscriptions),
    )

    private fun identifyBody(
        externalId: String?,
        anonymousId: String?,
        language: String?,
        aliases: List<Map<String, String>>?,
        tags: Map<String, Any?>?,
        deviceContext: Map<String, Any?>?,
        subscriptions: List<Map<String, Any?>>?,
    ): JSONObject = JSONObject().apply {
        externalId?.let { put("externalId", it) }
        anonymousId?.let { put("anonymousId", it) }
        language?.let { put("language", it) }
        aliases?.let {
            val list = JSONArray()
            it.forEach { item -> list.put(JSONObject(item)) }
            put("aliases", list)
        }
        tags?.let { put("tags", JSONObject(it)) }
        deviceContext?.forEach { (k, v) ->
            if (v != null) put(k, v)
        }
        if (!subscriptions.isNullOrEmpty()) {
            val list = JSONArray()
            subscriptions.forEach { sub -> list.put(JSONObject(sub.filterValues { it != null })) }
            put("subscriptions", list)
        }
    }

    fun track(
        name: String,
        externalId: String? = null,
        anonymousId: String? = null,
        properties: Map<String, Any?>? = null,
        deviceContext: Map<String, Any?>? = null,
    ): JSONObject = post("/events", JSONObject().apply {
        put("name", name)
        externalId?.let { put("externalId", it) }
        anonymousId?.let { put("anonymousId", it) }
        properties?.let { put("properties", JSONObject(it)) }
        deviceContext?.forEach { (k, v) ->
            if (v != null) put(k, v)
        }
    })

    fun addSubscription(
        externalId: String? = null,
        anonymousId: String? = null,
        type: SubscriptionType,
        token: String,
        deviceModel: String? = null,
        deviceOs: String? = null,
        appVersion: String? = null,
    ): JSONObject = post("/subscriptions", JSONObject().apply {
        externalId?.let { put("externalId", it) }
        anonymousId?.let { put("anonymousId", it) }
        put("type", type.wire)
        put("token", token)
        deviceModel?.let { put("deviceModel", it) }
        deviceOs?.let { put("deviceOs", it) }
        appVersion?.let { put("appVersion", it) }
    })

    fun removeSubscription(
        externalId: String? = null,
        anonymousId: String? = null,
        type: SubscriptionType,
        token: String,
    ): JSONObject = post("/subscriptions/remove", JSONObject().apply {
        externalId?.let { put("externalId", it) }
        anonymousId?.let { put("anonymousId", it) }
        put("type", type.wire)
        put("token", token)
    })

    fun updateTags(
        externalId: String? = null,
        anonymousId: String? = null,
        tags: Map<String, Any?>
    ): JSONObject =
        put("/tags", JSONObject().apply {
            externalId?.let { put("externalId", it) }
            anonymousId?.let { put("anonymousId", it) }
            put("tags", JSONObject(tags))
        })

    fun addAliases(
        externalId: String? = null,
        anonymousId: String? = null,
        aliases: Map<String, String>,
    ): JSONObject = post("/users", JSONObject().apply {
        externalId?.let { put("externalId", it) }
        anonymousId?.let { put("anonymousId", it) }
        val list = JSONArray()
        aliases.forEach { (k, v) ->
            list.put(JSONObject().apply {
                put("label", k)
                put("value", v)
            })
        }
        put("aliases", list)
    })

    fun removeAlias(
        externalId: String? = null,
        anonymousId: String? = null,
        label: String,
    ): JSONObject = post("/aliases/remove", JSONObject().apply {
        externalId?.let { put("externalId", it) }
        anonymousId?.let { put("anonymousId", it) }
        put("label", label)
    })

    fun optOut(
        type: SubscriptionType,
        token: String,
    ): JSONObject = post("/opt-out", JSONObject().apply {
        put("type", type.wire)
        put("token", token)
    })

    fun optIn(
        type: SubscriptionType,
        token: String,
    ): JSONObject = post("/opt-in", JSONObject().apply {
        put("type", type.wire)
        put("token", token)
    })

    fun reportReceipt(
        messageId: String,
        event: String,
        externalId: String?,
        properties: Map<String, Any?>? = null,
    ): JSONObject = post("/receipts", JSONObject().apply {
        put("messageId", messageId)
        put("event", event)
        externalId?.let { put("externalId", it) }
        properties?.let { put("properties", JSONObject(it)) }
    })

    // Fire-and-forget path: send now, or park in the offline queue on a
    // retryable failure so offline activity isn't lost.
    private fun post(path: String, body: JSONObject): JSONObject =
        sendOrQueue("POST", path, body)

    private fun put(path: String, body: JSONObject): JSONObject =
        sendOrQueue("PUT", path, body)

    private fun sendWithOutcome(method: String, path: String, body: JSONObject): SendOutcome {
        var queued = false
        sendOrQueue(method, path, body) { queued = true }
        return if (queued) SendOutcome.QUEUED else SendOutcome.SENT
    }

    private fun sendOrQueue(
        method: String,
        path: String,
        body: JSONObject,
        onQueued: () -> Unit = {},
    ): JSONObject {
        return try {
            val res = request(method, path, body)
            queue?.flush()
            res
        } catch (t: Throwable) {
            val q = queue
            if (q != null && OfflineQueue.isRetryable(t)) {
                // Silently parked by design (fire-and-forget), but that also
                // means this is the ONLY place a caller ever finds out —
                // nothing else logs or surfaces this. Filter logcat by tag
                // "Payghaam" when a call seems to vanish.
                Log.w("Payghaam", "$method ${config.apiRoot}$path failed, queued for retry: $t")
                q.enqueue(method, path, body)
                onQueued()
                JSONObject()
            } else {
                Log.e("Payghaam", "$method ${config.apiRoot}$path failed (non-retryable): $t")
                throw t
            }
        }
    }

    /**
     * The in-app message list for one user. Never queued: an offline sync has
     * nothing to replay later, and the SDK falls back to the cached list.
     */
    fun syncInApp(externalId: String?, anonymousId: String?): JSONObject {
        val body = JSONObject()
        externalId?.let { body.put("externalId", it) }
        anonymousId?.let { body.put("anonymousId", it) }
        return request("POST", "/in-app-messages/sync", body)
    }

    /** Direct request without queueing — used by OfflineQueue's drain. */
    internal fun rawRequest(method: String, path: String, body: JSONObject): JSONObject =
        request(method, path, body)

    private fun request(method: String, path: String, body: JSONObject): JSONObject {
        val url = URL("${config.apiRoot}$path")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = config.timeoutMs.toInt()
            readTimeout = config.timeoutMs.toInt()
            doOutput = true
            headers().forEach { (k, v) -> setRequestProperty(k, v) }
        }
        OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use(BufferedReader::readText) ?: ""
        if (code !in 200..299) throw PayghaamApiException(code, text)
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }
}
