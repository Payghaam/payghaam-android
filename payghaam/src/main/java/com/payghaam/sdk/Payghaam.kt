package com.payghaam.sdk

import com.payghaam.sdk.inapp.PayghaamInApp

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * Payghaam Android SDK — identify users, register FCM tokens, tags, and events.
 *
 * ```kotlin
 * Payghaam.initialize(
 *     applicationContext,
 *     PayghaamConfig(appId = "...", apiKey = "ek_client_...", baseUrl = "https://api.host"),
 * )
 * Payghaam.login("user-123")
 * Payghaam.requestPushPermission(activity)
 * Payghaam.trackEvent("purchase", mapOf("sku" to "x"))
 * ```
 */
object Payghaam {
    private lateinit var appContext: Context
    private lateinit var store: PayghaamStore
    private lateinit var config: PayghaamConfig
    private lateinit var api: ApiClient
    private lateinit var channelRegistry: ChannelRegistry
    private lateinit var identifyBatcher: IdentifyBatcher

    private var externalId: String? = null
    private var anonymousId: String = ""
    private var languageOverride: String? = null
    private var consentGiven = true
    private val sessions = SessionTracker()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var startedActivities = 0
    private val pendingTags = mutableMapOf<String, Any?>()
    private var tagDebounceJob: Job? = null
    private val tagLock = Any()

    /**
     * Invoked when the user taps a notification, with the full push payload —
     * your custom `data` keys plus Payghaam's own `ek_*` keys.
     *
     * Set this to route taps yourself:
     * ```kotlin
     * Payghaam.onNotificationOpened = { payload ->
     *     payload["targetId"]?.let { openOffer(it) }
     * }
     * ```
     * If you leave it null, the SDK opens `ek_url` (the campaign's deep link)
     * itself. Registering a handler suppresses that — routing becomes yours,
     * including the deep link, which you can read from `payload["ek_url"]`.
     *
     * A tap that lands before you set this is buffered and replayed on assignment,
     * so a cold start from a notification is never dropped.
     */
    var onNotificationOpened: ((Map<String, String>) -> Unit)? = null
        set(value) {
            field = value
            if (value == null) return
            val buffered = pendingOpened ?: return
            pendingOpened = null
            value(buffered)
        }

    private var pendingOpened: Map<String, String>? = null
    private var currentToken: String? = null

    val isInitialized: Boolean
        get() = this::config.isInitialized

    private var inAppInstance: PayghaamInApp? = null

    /** In-app messages. Available once [initialize] (or a wrapper's setup) has run. */
    val inApp: PayghaamInApp
        get() = checkNotNull(inAppInstance) { "Payghaam.initialize must be called before using inApp" }

    private val canSend: Boolean
        get() = isInitialized && (!config.requireConsent || consentGiven)

    /** Call once from [Application.onCreate] or your main Activity. */
    fun initialize(context: Context, cfg: PayghaamConfig) {
        setupCore(context, cfg)
        registerForegroundTracking(appContext)
        createInApp(autoSessions = true)
    }

    /**
     * Once per process. Wrappers get one without automatic sessions: they own
     * session timing and call [bridgeStartInAppSession].
     */
    private fun createInApp(autoSessions: Boolean) {
        if (inAppInstance != null) return
        inAppInstance = PayghaamInApp(
            appContext,
            PayghaamInApp.Host(
                sync = {
                    check(canSend) { "not initialised or no consent" }
                    api.syncInApp(externalId, anonymousId)
                },
                track = { name, properties ->
                    if (canSend) scope.launch { runCatching { api.track(name, externalId, anonymousId, properties) } }
                },
                addTag = { key, value -> scope.launch { runCatching { addTag(key, value) } } },
                removeTag = { key -> scope.launch { runCatching { removeTag(key) } } },
                trackEvent = { name, properties -> scope.launch { runCatching { trackEvent(name, properties) } } },
                identityKey = { externalId?.let { "ext:$it" } ?: "anon:$anonymousId" },
            ),
            autoSessions,
        )
    }

    /**
     * The state [initialize] sets up, minus activity-lifecycle registration and
     * automatic tap/deep-link dispatch. Used directly by [persistBridgeConfig] and
     * [restoreIfNeeded]: wrapper SDKs (Flutter, React Native) already have their own
     * platform-idiomatic tap handling and foreground/session tracking on the Dart/JS
     * side, so registering this class's copy too would double-dispatch taps and
     * double-report device-context pings.
     */
    private fun setupCore(context: Context, cfg: PayghaamConfig) {
        appContext = context.applicationContext
        store = PayghaamStore(appContext)
        // Before `config`: assigning it is what makes `canSend` true, and FCM's
        // onNewToken can call registerPushToken from another thread at cold start.
        // Created after it, these lateinits could be read before they exist.
        channelRegistry = ChannelRegistry(store.channelRegistryStorage())
        identifyBatcher = IdentifyBatcher(scope) { batch -> sendIdentify(batch) }
        config = cfg
        api = ApiClient(cfg)
        api.queue = OfflineQueue(appContext, store) { method, path, body ->
            api.rawRequest(method, path, body)
        }
        consentGiven = !cfg.requireConsent
        currentToken = currentToken ?: store.getStringSync(PayghaamStore.KEY_PUSH_TOKEN)
        externalId = store.getExternalIdSync()
        anonymousId = store.getAnonymousIdSync()
        languageOverride = store.getLanguageSync()
        PushDeliveryBridge.externalIdProvider = { externalId }
        PushDeliveryBridge.apiClientProvider = { if (canSend) api else null }
    }

    private fun registerForegroundTracking(context: Context) {
        val app = context.applicationContext as? Application ?: return
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                startedActivities++
                if (startedActivities == 1) onForeground()
                // Covers the warm path: a singleTop activity gets the tap through
                // onNewIntent, and only sees it here if the app called setIntent().
                handleNotificationIntent(activity.intent)
                // Resume is the earliest point at which the host app's onCreate body
                // has finished, so it is the first moment we can trust that a null
                // onNotificationOpened really means "no handler" rather than "not
                // registered yet". Deciding any earlier would auto-open deep links
                // out from under apps that do their own routing.
                flushPendingOpened()
            }

            override fun onActivityPaused(activity: Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
            }

            override fun onActivityCreated(a: Activity, b: android.os.Bundle?) {
                // Cold start from a notification tap.
                handleNotificationIntent(a.intent)
            }
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: android.os.Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }

    private fun pushPermissionLabel(): String? = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU -> "granted"
        ContextCompat.checkSelfPermission(
            appContext, Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED -> "granted"
        else -> "denied"
    }

    private suspend fun pingDeviceContext(sessionStart: Boolean = false) {
        if (!canSend) return
        try {
            val countSession = sessionStart && sessions.noteForeground()
            identifyBatcher.add(
                currentIdentity(),
                deviceContext = DeviceContext.collect(
                    appContext,
                    sessionStart = countSession,
                    pushPermission = pushPermissionLabel(),
                    languageOverride = languageOverride,
                ),
            )
        } catch (_: Exception) {
            // Best-effort device profile sync.
        }
    }

    /**
     * Picks up an FCM token that was not known yet when login() sent its
     * identify. When the token was already known, login carried it and this
     * registration is skipped as unchanged — no second request.
     */
    private suspend fun runPostLoginTasks() {
        val token = fetchFcmToken() ?: return
        runCatching { registerPushToken(token) }
    }

    /**
     * Feed an Activity intent that may have come from a notification tap.
     *
     * The SDK reads the launch intent automatically, but Android delivers taps to
     * an already-running `singleTop`/`singleTask` activity through `onNewIntent`,
     * which does not update `getIntent()`. If your launcher activity uses either
     * mode, forward it:
     * ```kotlin
     * override fun onNewIntent(intent: Intent) {
     *     super.onNewIntent(intent)
     *     Payghaam.handleNotificationIntent(intent)
     * }
     * ```
     * Safe to call with any intent — non-Payghaam ones are ignored, and a given
     * tap is only ever dispatched once.
     */
    fun handleNotificationIntent(intent: android.content.Intent?) {
        val payload = PayghaamNotifications.payloadFrom(intent) ?: return

        payload[PayghaamNotifications.KEY_MESSAGE_ID]?.let { id ->
            scope.launch { reportPushReceipt(id, "opened", payload) }
        }

        val handler = onNotificationOpened
        if (handler != null) {
            handler(payload)
        } else {
            // Hold it: the app may still be mid-onCreate. flushPendingOpened()
            // settles this on resume.
            pendingOpened = payload
        }
    }

    /** Deliver (or auto-open) a tap that arrived before the app could handle it. */
    private fun flushPendingOpened() {
        val payload = pendingOpened ?: return
        pendingOpened = null

        val handler = onNotificationOpened
        if (handler != null) {
            handler(payload)
            return
        }
        // No handler anywhere in the app — fall back to opening the campaign's
        // deep link so links work with zero integration code.
        val url = payload[PayghaamNotifications.KEY_URL]
        if (!url.isNullOrBlank() && this::appContext.isInitialized) {
            PayghaamNotifications.openUrl(appContext, url)
        }
    }

    /** Called on app foreground; also wired automatically via activity lifecycle. */
    fun onForeground() {
        scope.launch {
            pingDeviceContext(sessionStart = true)
            // Drain anything queued while the device was offline.
            runCatching { api.queue?.flush() }
        }
    }

    /** Identify the current user by your backend user id. */
    suspend fun login(externalId: String, identityHash: String? = null) {
        this.externalId = externalId
        api.identityHash = identityHash
        store.setExternalId(externalId)
        if (!canSend) return
        // One request for everything login used to send separately: the
        // anonymous→known link, the session ping, and the device push token
        // (attached in sendIdentify). Sent now rather than after the batching
        // window, because callers expect the link to be underway when this returns.
        try {
            identifyBatcher.stage(
                currentIdentity(),
                deviceContext = DeviceContext.collect(
                    appContext,
                    sessionStart = sessions.noteForeground(),
                    pushPermission = pushPermissionLabel(),
                    languageOverride = languageOverride,
                ),
            )
            identifyBatcher.flush()
        } catch (_: Exception) {}
        scope.launch { runPostLoginTasks() }
        inAppInstance?.identityChanged()
    }

    suspend fun logout() {
        executeFlushTags(externalId, anonymousId)
        // Batches carry the identity they were staged for, so whatever is pending
        // goes to the user who is logging out before the identity changes.
        if (this::identifyBatcher.isInitialized) runCatching { identifyBatcher.flush() }
        externalId = null
        api.identityHash = null
        store.clearExternalId()
        anonymousId = store.resetAnonymousId()
        handPushTokenToGuest(currentIdentity())
        inAppInstance?.identityChanged()
    }

    /** The screen the user is on, for in-app messages limited to screens. */
    fun trackScreen(name: String?) {
        inAppInstance?.setScreen(name)
    }

    fun getAnonymousId(): String = anonymousId
    fun getExternalId(): String? = externalId
    fun getPushToken(): String? = currentToken

    suspend fun setLanguage(language: String?) {
        languageOverride = language
        store.setLanguage(language)
        if (!canSend) return
        try {
            api.identify(
                externalId = externalId,
                anonymousId = anonymousId,
                language = language,
                deviceContext = DeviceContext.collect(
                    appContext,
                    languageOverride = language,
                ),
            )
        } catch (_: Exception) {}
    }

    suspend fun addAlias(label: String, value: String) {
        addAliases(mapOf(label to value))
    }

    suspend fun addAliases(aliases: Map<String, String>) {
        if (!canSend) return
        api.addAliases(externalId, anonymousId, aliases)
    }

    suspend fun removeAlias(label: String) {
        removeAliases(listOf(label))
    }

    suspend fun removeAliases(labels: List<String>) {
        if (!canSend) return
        for (label in labels) {
            api.removeAlias(externalId, anonymousId, label)
        }
    }

    suspend fun trackEvent(name: String, properties: Map<String, Any?>? = null) {
        if (!canSend) return
        // Before the network: a message triggered by this event should not wait
        // for the request, or fail to show because the device is offline.
        inAppInstance?.logEvent(name, properties)
        api.track(name, externalId, anonymousId, properties)
    }

    suspend fun addTag(key: String, value: Any) = addTags(mapOf(key to value))

    suspend fun removeTag(key: String) = removeTags(listOf(key))

    suspend fun removeTags(keys: List<String>) {
        if (!canSend) return
        val nullMap = keys.associateWith { null }
        addTags(nullMap)
    }

    suspend fun optOut() {
        if (!canSend) return
        val token = currentToken ?: fetchFcmToken() ?: return
        api.optOut(SubscriptionType.ANDROID_PUSH, token)
    }

    suspend fun optIn() {
        if (!canSend) return
        val token = currentToken ?: fetchFcmToken() ?: return
        api.optIn(SubscriptionType.ANDROID_PUSH, token)
    }

    suspend fun addTags(tags: Map<String, Any?>) {
        if (!canSend) return
        val extId = externalId
        val anonId = anonymousId
        synchronized(tagLock) {
            pendingTags.putAll(tags)
            tagDebounceJob?.cancel()
            tagDebounceJob = scope.launch {
                delay(300)
                executeFlushTags(extId, anonId)
            }
        }
    }

    /** Flushes any queued/debounced tags immediately. */
    suspend fun flushTags() {
        executeFlushTags(externalId, anonymousId)
    }

    private suspend fun executeFlushTags(extId: String?, anonId: String) {
        val snapshot: Map<String, Any?>
        synchronized(tagLock) {
            tagDebounceJob?.cancel()
            tagDebounceJob = null
            if (pendingTags.isEmpty()) return
            snapshot = HashMap(pendingTags)
            pendingTags.clear()
        }
        try {
            api.updateTags(extId, anonId, snapshot)
        } catch (_: Throwable) {
            // ApiClient.sendOrQueue automatically delegates retryable errors to OfflineQueue
        }
    }

    suspend fun addEmail(email: String) {
        registerChannel(SubscriptionType.EMAIL, email)
    }

    suspend fun addSms(phoneE164: String) {
        registerChannel(SubscriptionType.SMS, phoneE164)
    }

    suspend fun removeEmail(email: String) {
        removeChannel(SubscriptionType.EMAIL, email)
    }

    suspend fun removeSms(phoneE164: String) {
        removeChannel(SubscriptionType.SMS, phoneE164)
    }

    /** Returns true if notification permission is granted (or not required on API < 33). */
    fun hasPushPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            appContext, Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    /** Request POST_NOTIFICATIONS on Android 13+ and register the FCM token. */
    suspend fun onPushPermissionResult(granted: Boolean) {
        if (!granted) return
        val token = fetchFcmToken() ?: return
        registerPushToken(token)
    }

    suspend fun registerPushToken(token: String) {
        rememberPushToken(token)
        registerChannel(SubscriptionType.ANDROID_PUSH, token, pushChannelExtras())
    }

    /** Report a push delivery/engagement receipt (delivered | opened | clicked). */
    suspend fun reportPushReceipt(
        messageId: String,
        event: String,
        properties: Map<String, Any?>? = null,
    ) {
        if (!canSend) return
        api.reportReceipt(messageId, event, externalId, properties)
    }

    private suspend fun fetchFcmToken(): String? = try {
        FirebaseMessaging.getInstance().token.await()
    } catch (_: Exception) {
        null
    }

    // ── Cross-platform wrapper support (Flutter, React Native) ─────────────────
    //
    // Those SDKs run their own JavaScript/Dart-level `initialize()` and never call
    // this class's `initialize()` directly, so `isInitialized` is normally false in
    // a process wrapper apps run. But FCM can still start that process solely to
    // deliver a push, with no Dart/JS engine alive to handle it — the messaging
    // service (running here, in plain Kotlin, regardless of wrapper) is the only
    // code that runs. `persistBridgeConfig`/`restoreIfNeeded` let a wrapper's own
    // native bridge (its "shareConfig" method channel handler) hand just enough
    // config to this class so headless delivery can still be reported, without the
    // wrapper's FCM service reimplementing the HTTP client itself. See
    // sdk-native-wrapper-design.md.

    /**
     * Called by a wrapper SDK's own native bridge (not host apps directly) whenever
     * its JS/Dart layer shares config for headless operation. Safe to call
     * repeatedly — e.g. once per `login()` to keep `externalId` current.
     */
    fun persistBridgeConfig(
        context: Context,
        apiKey: String,
        baseUrl: String,
        externalId: String?,
        identityHash: String? = null,
        anonymousId: String? = null,
        language: String? = null,
    ) {
        val ctx = context.applicationContext
        val trimmedKey = apiKey.trim()
        val trimmedBase = baseUrl.trim()
        val bridgeStore = if (this::store.isInitialized) store else PayghaamStore(ctx)
        scope.launch {
            bridgeStore.setBridgeConfig(trimmedKey, trimmedBase, externalId, anonymousId, language)
        }

        // Rebind whenever key/baseUrl actually changed, not just on first call —
        // the process can outlive a single init (e.g. Flutter hot restart).
        val needsCore =
            !isInitialized ||
                config.apiKey != trimmedKey ||
                config.baseUrl != trimmedBase
        if (needsCore) {
            setupCore(ctx, PayghaamConfig(appId = "", apiKey = trimmedKey, baseUrl = trimmedBase))
        }
        if (externalId != null) this.externalId = externalId
        if (identityHash != null) api.identityHash = identityHash
        if (!anonymousId.isNullOrEmpty()) this.anonymousId = anonymousId
        if (language != null) this.languageOverride = language
    }

    /**
     * Rehydrates from a [persistBridgeConfig] snapshot if this process was never
     * `initialize()`d — e.g. a Flutter/RN app woken solely by FCM. Returns true if
     * already initialized or if it just restored; false if there is nothing to
     * restore (the wrapper's `shareConfig` was never called).
     */
    fun restoreIfNeeded(context: Context): Boolean {
        if (isInitialized) return true
        val ctx = context.applicationContext
        val bridgeStore = if (this::store.isInitialized) store else PayghaamStore(ctx)
        val (apiKey, baseUrl) = bridgeStore.getBridgeConfigSync()
        if (apiKey == null || baseUrl == null) return false
        setupCore(ctx, PayghaamConfig(appId = "", apiKey = apiKey, baseUrl = baseUrl))
        return true
    }

    /**
     * Clears the identity [persistBridgeConfig] set — call from a wrapper's
     * `logout()`. [persistBridgeConfig] only ever *sets* `externalId` (so a
     * repeated call can't accidentally wipe it); this is the explicit clear path.
     *
     * Pass the anonymous id the wrapper itself rotated to. Wrappers keep their
     * own copy, and when each side minted its own at logout the two disagreed:
     * whatever the guest did through native (push token, events) landed on one
     * id, the wrapper's next login sent the other, and the server never merged
     * the guest into the account. Without an id, one is minted here, as before.
     */
    fun clearBridgeIdentity(context: Context, anonymousId: String? = null) {
        if (this::identifyBatcher.isInitialized) {
            val batcher = identifyBatcher
            scope.launch { runCatching { batcher.flush() } }
        }
        externalId = null
        if (this::api.isInitialized) api.identityHash = null
        val bridgeStore = if (this::store.isInitialized) store else PayghaamStore(context.applicationContext)
        scope.launch {
            bridgeStore.clearExternalId()
            this@Payghaam.anonymousId = bridgeStore.resetAnonymousId(anonymousId)
            handPushTokenToGuest(currentIdentity())
        }
    }

    // ── Cross-platform wrapper support: raw API pass-through ───────────────────
    //
    // Phase 2 of the wrapper refactor (see sdk-native-wrapper-design.md §4.5):
    // sdks/flutter and sdks/react-native used to ship their own HTTP clients and
    // offline queues in Dart/JS, duplicating everything below a third and fourth
    // time. These proxy a single call through the canonical `api` (+ its offline
    // queue) with none of `login()`'s own session-ping/token-registration side
    // effects — the wrapper's Dart/JS layer already owns that orchestration (tap
    // dispatch, deep-link fallback, foreground session timing) and calls these
    // only for the network leg. Requires [persistBridgeConfig] to have run first.

    /**
     * Raw identify call — the wrapper's own device-context snapshot goes in [deviceContext].
     *
     * Batched with channel registrations, so a wrapper's session ping and its
     * push/email/SMS registrations at launch leave as one request.
     */
    suspend fun bridgeIdentify(deviceContext: Map<String, Any?>? = null) {
        if (!canSend) return
        identifyBatcher.add(currentIdentity(), deviceContext = deviceContext ?: emptyMap())
    }

    /**
     * Generic channel subscription (push token, email, SMS) for the current user.
     * Wrappers route every registration through here, so they get batching,
     * unchanged-value skipping and queue supersession without their own copy.
     */
    suspend fun bridgeAddSubscription(
        type: SubscriptionType,
        token: String,
        deviceModel: String? = null,
        deviceOs: String? = null,
        appVersion: String? = null,
    ) {
        val extras = buildMap<String, Any?> {
            deviceModel?.let { put("deviceModel", it) }
            deviceOs?.let { put("deviceOs", it) }
            appVersion?.let { put("appVersion", it) }
        }
        if (type == SubscriptionType.ANDROID_PUSH) {
            rememberPushToken(token)
            pushExtras = extras.ifEmpty { pushChannelExtras() }
        }
        registerChannel(type, token, extras)
    }

    /**
     * Wrappers own session timing, so they start the in-app session themselves,
     * after their own session-start logic.
     */
    fun bridgeStartInAppSession(activity: android.app.Activity? = null) {
        if (!isInitialized) return
        createInApp(autoSessions = false)
        activity?.let { inAppInstance?.attachActivity(it) }
        inAppInstance?.startSession()
    }

    /**
     * The wrapper's host Activity. Its lifecycle callbacks were registered after
     * that Activity resumed, so without this the first message has nowhere to show.
     */
    fun bridgeAttachInAppActivity(activity: android.app.Activity) {
        if (!isInitialized) return
        createInApp(autoSessions = false)
        inAppInstance?.attachActivity(activity)
    }

    suspend fun bridgeSetLanguage(language: String?) {
        setLanguage(language)
    }

    suspend fun bridgeAddAliases(aliases: Map<String, String>) {
        addAliases(aliases)
    }

    suspend fun bridgeRemoveAlias(label: String) {
        removeAlias(label)
    }

    suspend fun bridgeOptOut() {
        optOut()
    }

    suspend fun bridgeOptIn() {
        optIn()
    }

    suspend fun bridgeRemoveSubscription(type: SubscriptionType, token: String) {
        removeChannel(type, token)
    }

    /** Drains anything the offline queue accumulated. Safe to call repeatedly. */
    suspend fun bridgeFlushQueue() {
        if (!this::api.isInitialized) return
        withContext(Dispatchers.IO) { runCatching { api.queue?.flush() } }
    }

    // ── Batched identify and channel registration ─────────────────────────────

    /** Device fields sent with the push token; a wrapper may supply its own. */
    @Volatile
    private var pushExtras: Map<String, Any?>? = null

    private fun pushChannelExtras(): Map<String, Any?> =
        pushExtras ?: mapOf("deviceOs" to "Android ${Build.VERSION.RELEASE}")

    private fun currentIdentity() = Identity(externalId, anonymousId, languageOverride)

    /**
     * Move this device's push token off the user who just logged out, now.
     *
     * The server delivers to whichever profile holds the token. Logout used to
     * change only the local identity, so the token stayed on the old user until
     * the next session ping, and their notifications kept arriving on a phone
     * they had signed out of, possibly in someone else's hands. An identify for
     * the new guest carries the token (see [sendIdentify]), and the server moves
     * it to that guest.
     *
     * Skipped when someone logged in again before this ran: their login request
     * already carries the token to them, and sending this afterwards would pull
     * it back to the guest. [sendIdentify] repeats the check, attaching the token
     * only to a batch for the current identity, in case a login arrives while
     * this is waiting to send.
     */
    private suspend fun handPushTokenToGuest(guest: Identity) {
        if (!canSend || !this::identifyBatcher.isInitialized) return
        if (currentToken == null || currentIdentity() != guest) return
        runCatching {
            identifyBatcher.stage(guest, deviceContext = emptyMap())
            identifyBatcher.flush()
        }
    }

    /**
     * Persisted so the session ping at cold start — which runs before FCM hands
     * the token over again — can still carry it.
     */
    private fun rememberPushToken(token: String) {
        currentToken = token
        if (this::store.isInitialized) store.setString(PayghaamStore.KEY_PUSH_TOKEN, token)
    }

    /**
     * Queue a channel for the next identify, unless exactly this value already
     * reached the server for this user recently (see [ChannelRegistry]).
     */
    private suspend fun registerChannel(
        type: SubscriptionType,
        token: String,
        extras: Map<String, Any?> = emptyMap(),
    ): SendOutcome {
        if (!canSend) return SendOutcome.SKIPPED
        val identity = currentIdentity()
        if (channelRegistry.isFresh(identity.key, type.wire, token)) return SendOutcome.SKIPPED
        return identifyBatcher.add(identity, channel = extras + mapOf("type" to type.wire, "token" to token))
    }

    private suspend fun removeChannel(type: SubscriptionType, token: String) {
        if (!canSend) return
        // A pending add must reach the server before the remove does; otherwise
        // add-then-remove within the batching window lands as remove-then-add and
        // the channel the user just removed comes back.
        runCatching { identifyBatcher.flush() }
        channelRegistry.forget(currentIdentity().key, type.wire)
        withContext(Dispatchers.IO) { api.removeSubscription(externalId, anonymousId, type, token) }
    }

    private suspend fun sendIdentify(batch: IdentifyBatch): SendOutcome {
        if (!canSend) return SendOutcome.SKIPPED
        val channels = LinkedHashMap(batch.channels)
        // The device push token rides on every identify for the current user.
        // Delivery picks the endpoint with the newest `lastActiveAt`, and only a
        // registration bumps it; skipping unchanged tokens without this would let
        // a device registered once yesterday outrank the one in daily use. Only
        // for the current user: a batch flushed at logout belongs to someone who
        // no longer owns this device.
        val push = SubscriptionType.ANDROID_PUSH.wire
        val token = currentToken
        if (push !in channels && token != null && batch.identity == currentIdentity()) {
            channels[push] = pushChannelExtras() + mapOf("type" to push, "token" to token)
        }
        val subscriptions = channels.keys.sorted().mapNotNull { channels[it] }
        val outcome = withContext(Dispatchers.IO) {
            api.identifyBatch(
                externalId = batch.identity.externalId,
                anonymousId = batch.identity.anonymousId,
                language = batch.identity.language,
                deviceContext = batch.deviceContext.takeIf { it.isNotEmpty() },
                subscriptions = subscriptions,
            )
        }
        // Only once the server has them: a queued request may yet be dropped.
        if (outcome == SendOutcome.SENT) channelRegistry.markSent(batch.identity.key, subscriptions)
        return outcome
    }

    /**
     * Optional hook for wrapper SDKs to forward a push's raw data payload to their
     * own runtime (e.g. Dart's `onForeground` stream), mirroring
     * [onNotificationOpened]. The bundled native [PayghaamFirebaseMessagingService]
     * does not need this — it is only for cross-platform wrappers.
     */
    var onMessageReceivedHook: ((Map<String, String>) -> Unit)? = null

    /** Draws the tray notification for [message], with no receipt reporting. */
    fun showNotification(context: Context, message: RemoteMessage) {
        PayghaamNotifications.show(context, message)
    }

    /**
     * Full handling for an FCM [message]: draws the notification and reports a
     * `delivered` receipt, then calls [onMessageReceivedHook] if one is set. This is
     * what the bundled [PayghaamFirebaseMessagingService] does; wrapper SDKs whose
     * own FCM service subclass wants the same behavior (rather than just
     * [showNotification]) should call [restoreIfNeeded] first, then this.
     */
    fun handleRemoteMessage(context: Context, message: RemoteMessage) {
        showNotification(context, message)
        val messageId = message.data[PayghaamNotifications.KEY_MESSAGE_ID]
        if (messageId != null) {
            scope.launch { reportPushReceipt(messageId, "delivered", message.data) }
        }
        onMessageReceivedHook?.invoke(message.data)
    }
}

/** Hooks used by [PayghaamFirebaseMessagingService] for receipts. */
internal object PushDeliveryBridge {
    var externalIdProvider: () -> String? = { null }
    var apiClientProvider: () -> ApiClient? = { null }
}
