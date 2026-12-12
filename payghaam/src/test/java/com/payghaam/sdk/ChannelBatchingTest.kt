package com.payghaam.sdk

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections

/**
 * Batching, unchanged-value skipping and queue supersession for channel
 * registrations. Plain JVM: the batcher gets a fake transport, the registry an
 * in-memory store and a fake clock.
 */
class IdentifyBatcherTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val alice = Identity("alice", "anon-1", null)
    private val anon = Identity(null, "anon-2", null)

    private val batches: MutableList<IdentifyBatch> = Collections.synchronizedList(mutableListOf())

    @After
    fun tearDown() = scope.cancel()

    private fun batcher(windowMs: Long = 50, send: suspend (IdentifyBatch) -> SendOutcome = { SendOutcome.SENT }) =
        IdentifyBatcher(scope, windowMs) { batch ->
            batches.add(batch)
            send(batch)
        }

    private fun types(batch: IdentifyBatch) = batch.subscriptions.map { it["type"] }

    @Test
    fun emailSmsAndPushInOneWindowAreOneRequest() = runBlocking {
        val b = batcher()
        val outcomes = listOf(
            async { b.add(alice, channel = mapOf("type" to "EMAIL", "token" to "a@x.com")) },
            async { b.add(alice, channel = mapOf("type" to "SMS", "token" to "+15550001111")) },
            async { b.add(alice, channel = mapOf("type" to "ANDROID_PUSH", "token" to "tok")) },
        ).awaitAll()

        assertEquals(1, batches.size)
        assertEquals(listOf("ANDROID_PUSH", "EMAIL", "SMS"), types(batches[0]))
        assertEquals(listOf(SendOutcome.SENT, SendOutcome.SENT, SendOutcome.SENT), outcomes)
    }

    @Test
    fun latestValueForATypeWins() = runBlocking {
        val b = batcher()
        listOf(
            async { b.add(alice, channel = mapOf("type" to "EMAIL", "token" to "old@x.com")) },
            async { b.add(alice, channel = mapOf("type" to "EMAIL", "token" to "new@x.com")) },
        ).awaitAll()

        assertEquals(1, batches.size)
        assertEquals(1, batches[0].subscriptions.size)
        assertEquals("new@x.com", batches[0].subscriptions[0]["token"])
    }

    @Test
    fun sessionPingAndChannelShareARequestAndSessionStartSurvives() = runBlocking {
        val b = batcher()
        listOf(
            async { b.add(alice, deviceContext = mapOf("sessionStart" to true, "os" to "Android")) },
            // A later non-session identify must not erase the counted session.
            async { b.add(alice, deviceContext = mapOf("language" to "en")) },
            async { b.add(alice, channel = mapOf("type" to "ANDROID_PUSH", "token" to "tok")) },
        ).awaitAll()

        assertEquals(1, batches.size)
        val context = batches[0].deviceContext
        assertEquals(true, context["sessionStart"])
        assertEquals("Android", context["os"])
        assertEquals("en", context["language"])
        assertEquals(listOf("ANDROID_PUSH"), types(batches[0]))
    }

    @Test
    fun differentUserFlushesThePendingBatchFirst() = runBlocking {
        val b = batcher()
        b.stage(alice, channel = mapOf("type" to "EMAIL", "token" to "alice@x.com"))
        b.add(anon, channel = mapOf("type" to "EMAIL", "token" to "anon@x.com"))

        assertEquals(2, batches.size)
        assertEquals(alice, batches[0].identity)
        assertEquals("alice@x.com", batches[0].subscriptions[0]["token"])
        assertEquals(anon, batches[1].identity)
        assertEquals("anon@x.com", batches[1].subscriptions[0]["token"])
    }

    @Test
    fun failureReachesEveryCallerInTheBatch() = runBlocking {
        val b = batcher { throw PayghaamApiException(400, "bad") }
        val results = listOf(
            async { runCatching { b.add(alice, channel = mapOf("type" to "EMAIL", "token" to "bad")) } },
            async { runCatching { b.add(alice, channel = mapOf("type" to "SMS", "token" to "bad")) } },
        ).awaitAll()

        assertTrue(results.all { it.exceptionOrNull() is PayghaamApiException })
        assertEquals(1, batches.size)
    }

    @Test
    fun flushSendsImmediatelyAndNothingPendingIsANoop() = runBlocking {
        // A window long enough that only an explicit flush can send in time.
        val b = batcher(windowMs = 60_000)
        assertNull(b.flush())

        b.stage(alice, deviceContext = mapOf("sessionStart" to true))
        assertEquals(SendOutcome.SENT, b.flush())
        assertEquals(1, batches.size)
        assertFalse(b.hasPending())
    }

    /**
     * Regression guard: a timer that cancels itself on flush makes the request
     * run in a cancelled coroutine. On iOS that cancelled every batched request.
     */
    @Test
    fun windowFlushDoesNotRunTheRequestInACancelledJob() = runBlocking {
        var activeDuringSend: Boolean? = null
        val b = batcher(windowMs = 10) {
            activeDuringSend = currentCoroutineContext().isActive
            SendOutcome.SENT
        }
        b.add(alice, channel = mapOf("type" to "EMAIL", "token" to "a@x.com"))
        assertEquals(true, activeDuringSend)
    }

    @Test
    fun workAfterAWindowStartsANewRequest() = runBlocking {
        val b = batcher()
        b.add(alice, channel = mapOf("type" to "EMAIL", "token" to "a@x.com"))
        b.add(alice, channel = mapOf("type" to "SMS", "token" to "+1555"))
        assertEquals(2, batches.size)
    }
}

class ChannelRegistryTest {
    private class MemoryStorage : ChannelRegistry.Storage {
        var value: String? = null
        override fun read() = value
        override fun write(value: String) {
            this.value = value
        }
    }

    private val storage = MemoryStorage()
    private var clock = 1_800_000_000_000L
    private fun registry() = ChannelRegistry(storage, 24L * 3600 * 1000) { clock }
    private fun email(token: String) = listOf(mapOf<String, Any?>("type" to "EMAIL", "token" to token))

    @Test
    fun sameValueWithinADayIsSkipped() {
        val r = registry()
        assertFalse(r.isFresh("alice", "EMAIL", "a@x.com"))
        r.markSent("alice", email("a@x.com"))
        assertTrue(r.isFresh("alice", "EMAIL", "a@x.com"))
    }

    @Test
    fun changedEmailIsSentWithinTheDay() {
        val r = registry()
        r.markSent("alice", email("a@x.com"))
        assertFalse(r.isFresh("alice", "EMAIL", "b@x.com"))
    }

    @Test
    fun switchingBackToAnEarlierEmailIsSent() {
        val r = registry()
        r.markSent("alice", email("a@x.com"))
        r.markSent("alice", email("b@x.com"))
        assertFalse(r.isFresh("alice", "EMAIL", "a@x.com"))
    }

    @Test
    fun unchangedValueIsResentAfterADay() {
        val r = registry()
        r.markSent("alice", email("a@x.com"))
        clock += 24L * 3600 * 1000
        assertFalse(r.isFresh("alice", "EMAIL", "a@x.com"))
    }

    @Test
    fun removingAChannelLetsTheSameValueBeAddedBack() {
        val r = registry()
        r.markSent("alice", email("a@x.com"))
        r.forget("alice", "EMAIL")
        assertFalse(r.isFresh("alice", "EMAIL", "a@x.com"))
    }

    @Test
    fun anotherUserIsNeverSkipped() {
        val r = registry()
        r.markSent("alice", listOf(mapOf("type" to "ANDROID_PUSH", "token" to "tok")))
        assertFalse(r.isFresh("bob", "ANDROID_PUSH", "tok"))
    }

    @Test
    fun typesAreTrackedIndependently() {
        val r = registry()
        r.markSent("alice", email("a@x.com") + listOf(mapOf("type" to "SMS", "token" to "+1555")))
        r.forget("alice", "EMAIL")
        assertTrue(r.isFresh("alice", "SMS", "+1555"))
    }

    @Test
    fun survivesARelaunch() {
        registry().markSent("alice", listOf(mapOf("type" to "SMS", "token" to "+1555")))
        assertTrue(registry().isFresh("alice", "SMS", "+1555"))
    }

    @Test
    fun corruptStorageIsTreatedAsEmpty() {
        storage.value = "{not json"
        val r = registry()
        assertFalse(r.isFresh("alice", "EMAIL", "a@x.com"))
        r.markSent("alice", email("a@x.com"))
        assertTrue(r.isFresh("alice", "EMAIL", "a@x.com"))
    }
}

class OfflineQueueSupersedeTest {
    private fun op(path: String, body: JSONObject, method: String = "POST") =
        JSONObject().put("method", method).put("path", path).put("body", body).put("queuedAt", 1L)

    private fun subs(vararg pairs: Pair<String, String>) = JSONArray().apply {
        pairs.forEach { (type, token) -> put(JSONObject().put("type", type).put("token", token)) }
    }

    /**
     * The incident: every failed launch parked another copy of the same
     * registration, and reconnecting replayed all of them at once.
     */
    @Test
    fun repeatedRegistrationsCollapseToOne() {
        val registration = JSONObject().put("externalId", "alice").put("type", "ANDROID_PUSH").put("token", "tok")
        var ops = mutableListOf<JSONObject>()
        repeat(14) {
            ops = OfflineQueue.supersede(ops, "POST", "/subscriptions", registration)
            ops.add(op("/subscriptions", registration))
        }
        assertEquals(1, ops.size)
    }

    @Test
    fun legacyPathOpsFromOldSdkVersionsAreSuperseded() {
        val legacy = op("/users/alice%40x.com/subscriptions", JSONObject().put("type", "ANDROID_PUSH").put("token", "old"))
        val result = OfflineQueue.supersede(
            listOf(legacy, legacy),
            "POST",
            "/users",
            JSONObject().put("externalId", "alice@x.com").put("subscriptions", subs("ANDROID_PUSH" to "new")),
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun queuedSessionPingKeepsReplayingWithoutItsSupersededChannel() {
        val ping = op(
            "/users",
            JSONObject().put("externalId", "alice").put("sessionStart", true)
                .put("subscriptions", subs("ANDROID_PUSH" to "tok", "EMAIL" to "a@x.com")),
        )
        val result = OfflineQueue.supersede(
            listOf(ping),
            "POST",
            "/users",
            JSONObject().put("externalId", "alice").put("subscriptions", subs("ANDROID_PUSH" to "tok")),
        )

        assertEquals(1, result.size)
        val kept = result[0].getJSONObject("body")
        assertTrue(kept.getBoolean("sessionStart"))
        val remaining = kept.getJSONArray("subscriptions")
        assertEquals(1, remaining.length())
        assertEquals("EMAIL", remaining.getJSONObject(0).getString("type"))
        // The original queued op is not mutated in place.
        assertEquals(2, ping.getJSONObject("body").getJSONArray("subscriptions").length())
    }

    @Test
    fun channelOnlyIdentifyIsDroppedOnceEmpty() {
        val channelOnly = op(
            "/users",
            JSONObject().put("externalId", "alice").put("anonymousId", "anon-1").put("language", "en")
                .put("subscriptions", subs("EMAIL" to "old@x.com")),
        )
        val result = OfflineQueue.supersede(
            listOf(channelOnly),
            "POST",
            "/users",
            JSONObject().put("externalId", "alice").put("subscriptions", subs("EMAIL" to "new@x.com")),
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun anotherUsersAndOtherTypesAreUntouched() {
        val bob = op("/subscriptions", JSONObject().put("externalId", "bob").put("type", "EMAIL").put("token", "b"))
        val sms = op("/subscriptions", JSONObject().put("externalId", "alice").put("type", "SMS").put("token", "+1"))
        val result = OfflineQueue.supersede(
            listOf(bob, sms),
            "POST",
            "/subscriptions",
            JSONObject().put("externalId", "alice").put("type", "EMAIL").put("token", "a"),
        )
        assertEquals(2, result.size)
    }

    @Test
    fun anonymousRegistrationIsSupersededByTheLoginThatLinksIt() {
        val anonymous = op("/subscriptions", JSONObject().put("anonymousId", "anon-1").put("type", "ANDROID_PUSH").put("token", "tok"))
        val result = OfflineQueue.supersede(
            listOf(anonymous),
            "POST",
            "/users",
            JSONObject().put("externalId", "alice").put("anonymousId", "anon-1")
                .put("subscriptions", subs("ANDROID_PUSH" to "tok")),
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun nonChannelOpsAreNeverTouched() {
        val events = op("/events", JSONObject().put("externalId", "alice").put("name", "purchase"))
        val tags = op("/tags", JSONObject().put("externalId", "alice").put("tags", JSONObject()), method = "PUT")
        val removal = op("/subscriptions/remove", JSONObject().put("externalId", "alice").put("type", "EMAIL").put("token", "a"))
        val result = OfflineQueue.supersede(
            listOf(events, tags, removal),
            "POST",
            "/subscriptions",
            JSONObject().put("externalId", "alice").put("type", "EMAIL").put("token", "a"),
        )
        assertEquals(3, result.size)
    }
}
