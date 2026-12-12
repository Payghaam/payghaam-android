package com.payghaam.sdk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Result of handing a request to the transport. */
internal enum class SendOutcome {
    /** The server accepted it. */
    SENT,
    /** A retryable failure parked it in the offline queue; it will replay later. */
    QUEUED,
    /** Nothing was sent: not initialised, no consent, or already registered recently. */
    SKIPPED,
}

/** The user a request is for. */
internal data class Identity(
    val externalId: String?,
    val anonymousId: String,
    val language: String?,
) {
    /** The id the server resolves this identity to — what registrations are remembered under. */
    val key: String get() = externalId ?: "anon:$anonymousId"
}

/**
 * One identify request's worth of work for a single identity: device context
 * from session pings and login, plus channel registrations.
 */
internal class IdentifyBatch(val identity: Identity) {
    val deviceContext = LinkedHashMap<String, Any?>()

    /**
     * Keyed by subscription type: one email, one phone, one push token per
     * device. The latest value for a type wins, so a burst of registrations
     * collapses to what the app last asked for.
     */
    val channels = LinkedHashMap<String, Map<String, Any?>>()

    val subscriptions: List<Map<String, Any?>> get() = channels.keys.sorted().mapNotNull { channels[it] }

    fun mergeDeviceContext(context: Map<String, Any?>) {
        for ((key, value) in context) {
            if (key == "sessionStart") {
                // A session start must survive the merge: overwriting it with a
                // later non-session ping would silently drop a counted session.
                deviceContext[key] = deviceContext[key] == true || value == true
            } else {
                deviceContext[key] = value
            }
        }
    }
}

/**
 * Coalesces identify calls and channel registrations made close together into
 * one `POST /sdk/users` carrying a `subscriptions` array.
 *
 * Why: registering email, SMS and push used to be one request each, and a
 * launch fired a session ping, a login identify and a push registration on top.
 * The identify endpoint already accepts every channel in one body, so anything
 * arriving inside [windowMs] rides the same request.
 *
 * The window is fixed from the first arrival, not reset by each new one, so a
 * steady trickle of calls cannot postpone the send indefinitely.
 */
internal class IdentifyBatcher(
    private val scope: CoroutineScope,
    private val windowMs: Long = 250,
    private val send: suspend (IdentifyBatch) -> SendOutcome,
) {
    private val lock = Mutex()
    private var batch: IdentifyBatch? = null
    private var waiters = mutableListOf<CompletableDeferred<SendOutcome>>()
    private var timer: Job? = null

    suspend fun hasPending(): Boolean = lock.withLock { batch != null }

    /**
     * Stage work and wait for the request that carries it. Errors from that
     * request propagate to every caller whose work was in it, so `addEmail`
     * still throws on a 4xx exactly as it did when it was its own request.
     */
    suspend fun add(
        identity: Identity,
        deviceContext: Map<String, Any?>? = null,
        channel: Map<String, Any?>? = null,
    ): SendOutcome {
        flushIfIdentityChanged(identity)
        val waiter = CompletableDeferred<SendOutcome>()
        // Stage and register the waiter under one lock: with a gap between them,
        // the window could send the work without completing this caller.
        lock.withLock {
            stageLocked(identity, deviceContext, channel)
            waiters.add(waiter)
        }
        return waiter.await()
    }

    /** Stage work without waiting for it. Pair with [flush] to send now. */
    suspend fun stage(
        identity: Identity,
        deviceContext: Map<String, Any?>? = null,
        channel: Map<String, Any?>? = null,
    ) {
        flushIfIdentityChanged(identity)
        lock.withLock { stageLocked(identity, deviceContext, channel) }
    }

    /**
     * Never let one user's channels ride another user's request: a pending
     * batch for a different identity (logout, login) goes out first.
     */
    private suspend fun flushIfIdentityChanged(identity: Identity) {
        val differs = lock.withLock { batch?.let { it.identity != identity } ?: false }
        if (differs) runCatching { flush() }
    }

    private fun stageLocked(identity: Identity, deviceContext: Map<String, Any?>?, channel: Map<String, Any?>?) {
        val next = batch ?: IdentifyBatch(identity).also { batch = it }
        deviceContext?.let { next.mergeDeviceContext(it) }
        val type = channel?.get("type") as? String
        if (channel != null && type != null) next.channels[type] = channel
        if (timer == null) {
            timer = scope.launch {
                delay(windowMs)
                // Detach, don't cancel: flush() cancels `timer`, and this job *is*
                // the timer. Cancelling it would cancel the request flush is about
                // to make, and a cancelled request is retryable — every batch would
                // land in the offline queue. (Found in the iOS port, where URLSession
                // reports it as NSURLErrorCancelled.)
                lock.withLock { if (timer === coroutineContext[Job]) timer = null }
                runCatching { flush() }
            }
        }
    }

    /** Send whatever is pending now. Returns null when nothing was pending. */
    suspend fun flush(): SendOutcome? {
        val (current, pending) = lock.withLock {
            timer?.cancel()
            timer = null
            val current = batch ?: return null
            // Detach before sending, so work staged during the request starts a
            // fresh batch instead of being lost when this one completes.
            batch = null
            val pending = waiters
            waiters = mutableListOf()
            current to pending
        }
        return try {
            val outcome = send(current)
            pending.forEach { it.complete(outcome) }
            outcome
        } catch (t: Throwable) {
            pending.forEach { it.completeExceptionally(t) }
            throw t
        }
    }
}
