package com.payghaam.sdk.inapp

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** A self-handled message: the app draws it, the SDK only decides when. */
/** A button tapped in an in-app message, for the app's own handling. */
data class InAppClick(
    val messageId: String,
    /** The id the author gave the button in the studio, if any. */
    val buttonId: String?,
    /** What the button does, in order ("open_url", "add_tag", ...). Empty for a button that only closes. */
    val actions: List<String>,
)

data class InAppSelfHandledMessage(
    val id: String,
    /** The JSON payload the author entered, in the user's language. */
    val payload: Map<String, Any?>,
    val language: String,
)

/**
 * In-app messages: `Payghaam.inApp`.
 *
 * Messages come from the server at session start and show on the triggers
 * their author chose (app open, time in session, an event the app logs). The
 * rules for which one shows and when are the shared engine's ([InAppEngine]);
 * this class connects it to the app's lifecycle, the network, storage and the
 * screen. Needs API 24; below that it does nothing, as the design decided.
 */
class PayghaamInApp internal constructor(
    context: Context,
    private val host: Host,
    /** False for wrappers (Flutter, React Native), which own session timing. */
    private val autoSessions: Boolean,
    private val now: () -> Double = { System.currentTimeMillis().toDouble() },
) {
    internal class Host(
        val sync: suspend () -> JSONObject,
        val track: (name: String, properties: Map<String, Any?>) -> Unit,
        val addTag: (key: String, value: String) -> Unit,
        val removeTag: (key: String) -> Unit,
        /** An app event, logged like `trackEvent`: it can start journeys. */
        val trackEvent: (name: String, properties: Map<String, Any?>) -> Unit,
        val identityKey: () -> String,
    )

    /**
     * Called when a self-handled message should show. Draw it, then call
     * [selfHandledDismissed] when it closes and [selfHandledClicked] for taps.
     * Without a handler, self-handled messages are skipped, since nothing
     * could close them.
     */
    var onSelfHandled: ((InAppSelfHandledMessage) -> Unit)? = null

    /** For a link or open-URL button. Return true if you routed it yourself. */
    var onOpenUrl: ((String) -> Boolean)? = null

    /**
     * For a "turn on notifications" button. Without a handler the SDK asks for
     * POST_NOTIFICATIONS through the current Activity on Android 13+; the result
     * reaches your Activity's onRequestPermissionsResult as usual.
     */
    var onRequestPushPermission: (() -> Unit)? = null

    /**
     * Called for every button tap, before its actions run, so the app can act
     * on a button by its id (send it to analytics, start a flow). The actions
     * run either way.
     */
    var onClick: ((InAppClick) -> Unit)? = null

    private val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
    private val appContext = context.applicationContext
    private val engine = InAppEngine(now)
    private val store = InAppStore(appContext)
    private val presenter = InAppPresenter()
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var content: Map<String, Content> = emptyMap()
    private var presentedId: String? = null
    private var visibleImpression: String? = null
    private var activity: WeakReference<Activity>? = null
    private var startedActivities = 0
    private var backgroundedAt: Long? = null
    private var sessionStarted = false
    private var sessionJob: Job? = null
    private val ticker = object : Runnable {
        override fun run() {
            engine.tick()
            render()
            main.postDelayed(this, 1_000)
        }
    }

    private class Content(val kind: String, val language: String, val body: Map<String, Any?>)

    // Declared before init, which registers it.
    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(a: Activity) {
            startedActivities++
            if (startedActivities == 1 && autoSessions) foreground()
        }

        override fun onActivityResumed(a: Activity) {
            activity = WeakReference(a)
            // Push may have been turned on in Settings, or just allowed in the
            // system dialog, which pauses and resumes the Activity.
            refreshPushPermission()
            // A message the engine chose while no Activity could host it.
            if (engine.displayed != null && presentedId == null) render()
        }

        override fun onActivityPaused(a: Activity) {
            // The dialog belongs to this Activity; it cannot outlive it. Hide it
            // and let the next resume present it again rather than leak a window.
            if (activity?.get() === a && presenter.isPresenting) {
                presenter.hide()
                presentedId = null
            }
        }

        override fun onActivityStopped(a: Activity) {
            startedActivities = (startedActivities - 1).coerceAtLeast(0)
            if (startedActivities == 0 && autoSessions) background()
        }

        override fun onActivityDestroyed(a: Activity) {
            if (activity?.get() === a) activity = null
        }

        override fun onActivityCreated(a: Activity, b: Bundle?) {}
        override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
    }

    init {
        if (supported) {
            engine.restoreHistory(store.loadHistory())
            store.loadMessages(host.identityKey())?.let(::apply)
            presenter.onVisible = ::reportImpression
            presenter.onAction = ::handle
            presenter.onLink = ::handleLink
            presenter.onFailed = { failRender() }
            presenter.onGone = { closeDisplayed(reportDismissal = false) }
            presenter.onCancelled = { closeDisplayed(reportDismissal = true) }
            (appContext as? Application)?.registerActivityLifecycleCallbacks(lifecycle)
        }
    }

    // ── Public ──────────────────────────────────────────────────────────────

    /** Hold messages back, e.g. during checkout. Winners queue until [resume]. */
    fun pause() = onMain { engine.pause() }

    fun resume() = onMain {
        engine.resume()
        render()
    }

    /** The screen the user is on. Messages limited to screens only show there. */
    fun setScreen(name: String?) = onMain { engine.setScreen(name) }

    /** Fetch the message list now, e.g. after a silent push. */
    fun refresh() {
        if (!supported) return
        scope.launch {
            syncList(timeoutMs = null)
            render()
        }
    }

    fun selfHandledDismissed(id: String) = onMain {
        if (presentedId != id) return@onMain
        host.track("inapp_dismissed", mapOf("messageId" to id))
        closeDisplayed(reportDismissal = false)
    }

    fun selfHandledClicked(id: String, buttonId: String? = null) {
        host.track("inapp_clicked", buildMap {
            put("messageId", id)
            buttonId?.let { put("buttonId", it) }
        })
    }

    // ── SDK hooks ───────────────────────────────────────────────────────────

    /** A wrapper calls this from its own session start; native apps never need to. */
    internal fun startSession() {
        if (!supported) return
        onMain {
            sessionStarted = true
            sessionJob?.cancel()
            sessionJob = scope.launch {
                // Sync first so app_open fires against today's list, but never wait
                // long: offline, the cached list is better than no message at all.
                syncList(timeoutMs = 3_000)
                refreshPushPermission()
                engine.startSession()
                startTicker()
                render()
            }
        }
    }

    internal fun attachActivity(a: Activity) = onMain {
        activity = WeakReference(a)
        if (engine.displayed != null && presentedId == null) render()
    }

    internal fun logEvent(name: String, properties: Map<String, Any?>?) {
        // The SDK's own in-app events never trigger messages: a message shown on
        // another's impression would chain several off one trigger.
        if (!supported || name.startsWith("inapp_")) return
        onMain {
            engine.logEvent(name, properties.orEmpty())
            render()
        }
    }

    internal fun identityChanged() {
        if (!supported) return
        scope.launch {
            syncList(timeoutMs = null)
            render()
        }
    }

    // ── Lifecycle ───────────────────────────────────────────────────────────

    private fun foreground() {
        val away = backgroundedAt
        backgroundedAt = null
        if (sessionStarted && away != null && System.currentTimeMillis() - away < SESSION_GAP_MS) {
            startTicker()
            return
        }
        startSession()
    }

    private fun background() {
        backgroundedAt = System.currentTimeMillis()
        main.removeCallbacks(ticker)
    }

    // ── Sync ────────────────────────────────────────────────────────────────

    private suspend fun syncList(timeoutMs: Long?) {
        val identity = host.identityKey()
        val json = try {
            val fetch: suspend () -> JSONObject = { withContext(Dispatchers.IO) { host.sync() } }
            if (timeoutMs != null) withTimeoutOrNull(timeoutMs) { fetch() } else fetch()
        } catch (t: Throwable) {
            Log.w(TAG, "in-app sync failed, using cached messages: ${t.message}")
            null
        } ?: return
        if (identity != host.identityKey()) return
        val parsed = InAppJson.toMap(json)
        store.saveMessages(json, identity)
        apply(parsed)
    }

    private fun apply(json: Map<String, Any?>) {
        val raw = (json["messages"] as? List<*>).orEmpty().filterIsInstance<Map<String, Any?>>()
        val parsed = mutableListOf<InAppEngineMessage>()
        val bodies = mutableMapOf<String, Content>()
        for (m in raw) {
            val endsAt = (m["endsAt"] as? String)?.let(::parseIso)
            val message = InAppEngineMessage.parse(m, endsAt) ?: continue
            if (!InAppRules.isUsable(message)) {
                Log.w(TAG, "in-app: skipping ${message.id}: kind or trigger this SDK version does not support")
            }
            parsed += message
            @Suppress("UNCHECKED_CAST")
            bodies[message.id] = Content(message.kind, m["language"] as? String ?: "", m["content"] as? Map<String, Any?> ?: emptyMap())
        }
        // Rule 10: a message on screen stays until dismissed, even if dropped.
        presentedId?.let { shown -> if (shown !in bodies) content[shown]?.let { bodies[shown] = it } }
        content = bodies
        engine.sync(parsed)
    }

    // ── Display ─────────────────────────────────────────────────────────────

    private fun render() {
        store.saveHistory(engine.exportHistory())
        val wanted = engine.displayed
        if (wanted == presentedId) return
        if (wanted == null) {
            presenter.hide()
            presentedId = null
            return
        }
        val message = content[wanted]
        if (message == null) {
            failRender()
            return
        }
        when (message.kind) {
            "HTML" -> {
                val host = activity?.get() ?: return // shown on the next resume
                presentedId = wanted
                presenter.present(host, message.body["html"] as? String ?: "", message.language)
            }
            "SELF_HANDLED" -> {
                presentedId = wanted
                presenter.hide()
                val handler = onSelfHandled
                if (handler == null) {
                    Log.w(TAG, "in-app: no onSelfHandled handler; skipping self-handled message $wanted")
                    closeDisplayed(reportDismissal = false)
                    return
                }
                reportImpression()
                @Suppress("UNCHECKED_CAST")
                handler(InAppSelfHandledMessage(wanted, message.body["payload"] as? Map<String, Any?> ?: emptyMap(), message.language))
            }
            else -> closeDisplayed(reportDismissal = false)
        }
    }

    private fun reportImpression() {
        val id = presentedId ?: return
        if (visibleImpression == id) return
        visibleImpression = id
        host.track("inapp_impression", mapOf("messageId" to id))
    }

    private fun closeDisplayed(reportDismissal: Boolean, reason: String? = null) {
        val id = presentedId ?: engine.displayed
        if (reportDismissal && id != null) {
            host.track("inapp_dismissed", buildMap {
                put("messageId", id)
                reason?.let { put("reason", it) }
            })
        }
        presenter.hide()
        presentedId = null
        // Reset only here: hiding for a pause and presenting again on resume is
        // the same showing, and must not count a second impression.
        visibleImpression = null
        engine.dismiss()
        render()
    }

    /** Nobody saw it, so it records no dismissal and gives back its impression. */
    private fun failRender() {
        presenter.hide()
        presentedId = null
        visibleImpression = null
        engine.renderFailed()
        render()
    }

    private fun handle(action: InAppAction) {
        val id = presentedId ?: return
        when (action) {
            InAppAction.Ready -> return
            InAppAction.Backdrop -> closeDisplayed(reportDismissal = true)
            InAppAction.Timeout -> closeDisplayed(reportDismissal = true, reason = "timeout")
            is InAppAction.Click -> {
                val names = action.steps.map { it.name }
                host.track("inapp_clicked", buildMap {
                    put("messageId", id)
                    put("action", names.firstOrNull() ?: "close")
                    put("actions", names)
                    action.buttonId?.let { put("buttonId", it) }
                })
                onClick?.invoke(InAppClick(id, action.buttonId, names))
                // The message closes first, then the actions run in order: a link
                // or the permission prompt should not open over the message.
                val from = activity?.get()
                closeDisplayed(reportDismissal = true)
                for (step in action.steps) run(step, id, action.buttonId, from)
            }
        }
    }

    private fun run(step: InAppStep, messageId: String, buttonId: String?, from: Activity?) {
        when (step) {
            is InAppStep.OpenUrl -> open(step.url, from)
            is InAppStep.AddTag -> host.addTag(step.key, step.value)
            is InAppStep.RemoveTag -> host.removeTag(step.key)
            is InAppStep.TrackEvent -> host.trackEvent(step.eventName, buildMap {
                put("messageId", messageId)
                buttonId?.let { put("buttonId", it) }
            })
            InAppStep.RequestPush -> requestPush(from)
        }
    }

    private fun handleLink(url: String) {
        val id = presentedId ?: return
        host.track("inapp_clicked", mapOf("messageId" to id, "action" to "open_url"))
        val from = activity?.get()
        closeDisplayed(reportDismissal = true)
        open(url, from)
    }

    private fun open(url: String, from: Activity?) {
        if (onOpenUrl?.invoke(url) == true) return
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        runCatching {
            if (from != null) from.startActivity(intent)
            else appContext.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { Log.w(TAG, "in-app: nothing can open $url") }
    }

    private fun pushEnabled(): Boolean = NotificationManagerCompat.from(appContext).areNotificationsEnabled()

    private fun refreshPushPermission() {
        engine.setPushPermission(pushEnabled())
    }

    /**
     * An in-app button asking for push. Android shows its dialog at most twice;
     * after the second "no" (or below Android 13, where there is no dialog and
     * notifications are simply off) asking does nothing, so the button opens
     * the app's notification settings instead of being a dead tap.
     */
    private fun requestPush(from: Activity?) {
        onRequestPushPermission?.let { it(); return }
        if (pushEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && from != null) {
            val permission = Manifest.permission.POST_NOTIFICATIONS
            // Never asked, or asked once and refused (the system then wants a
            // rationale): the dialog can still appear. Asked before with no
            // rationale wanted means "don't ask again".
            val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val askedBefore = prefs.getBoolean(ASKED_PUSH, false)
            if (!askedBefore || ActivityCompat.shouldShowRequestPermissionRationale(from, permission)) {
                prefs.edit().putBoolean(ASKED_PUSH, true).apply()
                ActivityCompat.requestPermissions(from, arrayOf(permission), PUSH_REQUEST_CODE)
                return
            }
        }
        openNotificationSettings(from)
    }

    private fun openNotificationSettings(from: Activity?) {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, appContext.packageName)
        runCatching {
            if (from != null) from.startActivity(intent)
            else appContext.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { Log.w(TAG, "in-app: could not open notification settings") }
    }

    private fun startTicker() {
        main.removeCallbacks(ticker)
        main.postDelayed(ticker, 1_000)
    }

    private inline fun onMain(crossinline block: () -> Unit) {
        if (!supported) return
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }

    private fun parseIso(s: String): Double? {
        for (pattern in listOf("yyyy-MM-dd'T'HH:mm:ss.SSSX", "yyyy-MM-dd'T'HH:mm:ssX")) {
            val f = SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            runCatching { return f.parse(s)?.time?.toDouble() }
        }
        return null
    }

    internal companion object {
        const val TAG = "Payghaam"
        /** Background time after which a return is a new session, matching the server. */
        const val SESSION_GAP_MS = 30_000L
        const val PUSH_REQUEST_CODE = 0x5047
        private const val PREFS = "payghaam_in_app"
        private const val ASKED_PUSH = "asked_push_permission"
    }
}

/** History and the last list. History must survive restarts; the list is the offline fallback. */
internal class InAppStore(context: Context) {
    private val prefs = context.getSharedPreferences("payghaam_inapp", Context.MODE_PRIVATE)

    fun loadHistory(): Map<String, InAppHistoryEntry> {
        val raw = prefs.getString(KEY_HISTORY, null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            obj.keys().asSequence().associateWith { id ->
                val e = obj.getJSONObject(id)
                InAppHistoryEntry(e.optInt("impressions"), if (e.isNull("lastShownAt")) null else e.optDouble("lastShownAt"))
            }
        }.getOrDefault(emptyMap())
    }

    fun saveHistory(history: Map<String, InAppHistoryEntry>) {
        val obj = JSONObject()
        history.forEach { (id, h) ->
            obj.put(id, JSONObject().put("impressions", h.impressions).put("lastShownAt", h.lastShownAt ?: JSONObject.NULL))
        }
        prefs.edit().putString(KEY_HISTORY, obj.toString()).apply()
    }

    /** The cached list belongs to one user; another user's never shows. */
    fun loadMessages(identity: String): Map<String, Any?>? {
        if (prefs.getString(KEY_IDENTITY, null) != identity) return null
        val raw = prefs.getString(KEY_MESSAGES, null) ?: return null
        return runCatching { InAppJson.toMap(JSONObject(raw)) }.getOrNull()
    }

    fun saveMessages(json: JSONObject, identity: String) {
        prefs.edit().putString(KEY_IDENTITY, identity).putString(KEY_MESSAGES, json.toString()).apply()
    }

    private companion object {
        const val KEY_HISTORY = "history.v1"
        const val KEY_MESSAGES = "messages.v1"
        const val KEY_IDENTITY = "messages.identity.v1"
    }
}
