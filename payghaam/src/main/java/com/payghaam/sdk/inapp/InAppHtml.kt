package com.payghaam.sdk.inapp

import java.util.UUID

/**
 * Turns a message's HTML into the document the WebView loads.
 *
 * The message itself carries no script: buttons say what they do through
 * `data-pg-*` attributes (see compile.ts in the server repo's dashboard), and
 * the one script on the page is ours. A Content-Security-Policy whose
 * script-src is a fresh nonce enforces that: inline scripts, `on*` handlers
 * and remote scripts in the message HTML are blocked by the WebView itself,
 * so a message that slipped past the server's checks still cannot run code
 * next to the JavaScript interface. The iOS SDK prepares documents the same way.
 */
internal object InAppHtml {
    private val RTL = setOf("ar", "fa", "he", "ur", "ps", "sd", "ug", "yi", "dv", "ckb")

    fun isRtl(language: String?): Boolean {
        val base = language?.lowercase()?.split('-', '_')?.firstOrNull() ?: return false
        return base in RTL
    }

    fun newNonce(): String = UUID.randomUUID().toString().replace("-", "")

    fun csp(nonce: String): String = listOf(
        "default-src 'none'",
        "img-src https: http: data:",
        "media-src https: http: data:",
        "style-src 'unsafe-inline' https:",
        "font-src https: data:",
        "script-src 'nonce-$nonce'",
    ).joinToString("; ")

    /**
     * Posts taps to native as `{ action: "click", buttonId, actions: [...] }`,
     * the button's action list (`data-pg-actions`, or the older single
     * `data-pg-action` turned into a list of one), listening in the capture
     * phase so the message's markup cannot swallow a tap first. A tap on the
     * overlay itself (the backdrop, not the panel) closes the message when the
     * author allowed it, and `data-pg-auto-dismiss` on the overlay closes it
     * after that many seconds. Same script as the iOS SDK's.
     */
    fun bridgeScript(nonce: String): String = """
        <script nonce="$nonce">
        (function () {
          function send(m) {
            if (window.webkit && window.webkit.messageHandlers && window.webkit.messageHandlers.payghaam) {
              window.webkit.messageHandlers.payghaam.postMessage(m);
            } else if (window.PayghaamInApp) {
              window.PayghaamInApp.postMessage(JSON.stringify(m));
            }
          }
          // Mobile WebKit and Chromium move a tap that hits nothing clickable onto
          // a nearby button ("touch adjustment"). On iOS a tap a few pixels into
          // the gap above a transparent "Not now" fired the "Shop now" above it
          // and opened the browser. So the action comes from the element under
          // the finger; a tap on no button does nothing.
          function stepsOf(el) {
            var list = el.getAttribute('data-pg-actions');
            if (list !== null) {
              try { var parsed = JSON.parse(list); return Array.isArray(parsed) ? parsed : []; } catch (_) { return []; }
            }
            var a = el.getAttribute('data-pg-action');
            if (a === 'open_url') return [{ type: 'open_url', url: el.getAttribute('data-pg-url') }];
            if (a === 'add_tag') return [{ type: 'add_tag', key: el.getAttribute('data-pg-tag-key'), value: el.getAttribute('data-pg-tag-value') }];
            if (a === 'request_push') return [{ type: 'request_push' }];
            return [];
          }
          var BUTTONS = '[data-pg-actions], [data-pg-action]';
          var touched = null;
          document.addEventListener('touchend', function (e) {
            var p = e.changedTouches && e.changedTouches[0];
            touched = p ? { el: document.elementFromPoint(p.clientX, p.clientY), at: Date.now() } : null;
          }, true);
          document.addEventListener('click', function (e) {
            var t = e.target;
            if (touched && Date.now() - touched.at < 1000) t = touched.el;
            touched = null;
            var el = t && t.closest ? t.closest(BUTTONS) : null;
            var hit = t && t.closest ? t.closest(BUTTONS + ', a[href]') : null;
            var clicked = e.target && e.target.closest ? e.target.closest(BUTTONS + ', a[href]') : null;
            if (clicked && clicked !== hit) {
              // Stop the adjusted target too, including a plain link.
              e.preventDefault();
              e.stopPropagation();
            }
            if (el) {
              e.preventDefault();
              e.stopPropagation();
              send({ action: 'click', buttonId: el.getAttribute('data-pg-button-id'), actions: stepsOf(el) });
              return;
            }
            if (t && t.classList && t.classList.contains('pg-overlay') && t.getAttribute('data-pg-dismiss') === 'true') {
              e.preventDefault();
              send({ action: 'backdrop' });
            }
          }, true);
          var overlay = document.querySelector('.pg-overlay');
          var after = overlay ? parseFloat(overlay.getAttribute('data-pg-auto-dismiss')) : NaN;
          if (after > 0) setTimeout(function () { send({ action: 'timeout' }); }, after * 1000);
          send({ action: 'ready' });
        })();
        </script>
    """.trimIndent()

    fun prepare(html: String, language: String?, nonce: String): String {
        val head = """<meta http-equiv="Content-Security-Policy" content="${csp(nonce)}">"""
        val tail = bridgeScript(nonce)
        // The bridge goes at the end of <body> so the overlay exists when it runs;
        // the CSP goes first in <head> so it applies to everything after it.
        val headAt = html.indexOf("<head>", ignoreCase = true)
        if (headAt >= 0) {
            val withHead = StringBuilder(html).insert(headAt + "<head>".length, head).toString()
            val bodyEnd = withHead.lastIndexOf("</body>", ignoreCase = true)
            return if (bodyEnd >= 0) StringBuilder(withHead).insert(bodyEnd, tail).toString() else withHead + tail
        }
        // A fragment rather than a document: wrap it, with the viewport the
        // studio's documents carry so safe-area insets work.
        val dir = if (isRtl(language)) " dir=\"rtl\"" else ""
        return "<!DOCTYPE html><html$dir><head><meta charset=\"utf-8\">$head" +
            "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1, viewport-fit=cover\">" +
            "</head><body style=\"margin:0;background:transparent\">$html$tail</body></html>"
    }
}

/** One thing a button does. A button's list runs in order after the message closes. */
internal sealed class InAppStep(val name: String) {
    data class OpenUrl(val url: String) : InAppStep("open_url")
    data class AddTag(val key: String, val value: String) : InAppStep("add_tag")
    data class RemoveTag(val key: String) : InAppStep("remove_tag")
    data class TrackEvent(val eventName: String) : InAppStep("track_event")
    object RequestPush : InAppStep("request_push")

    companion object {
        private val BLOCKED_SCHEMES = setOf("javascript", "data", "file", "about", "blob", "content", "intent")

        fun isOpenable(url: String): Boolean {
            val scheme = url.substringBefore(':', "").trim().lowercase()
            return scheme.isNotEmpty() && scheme !in BLOCKED_SCHEMES && url.contains(':')
        }

        /**
         * null for anything this version does not know or cannot run safely, so
         * a message cannot reach native code through an action we never defined.
         * The rest of the list still runs.
         */
        fun parse(raw: Map<*, *>): InAppStep? {
            fun str(k: String): String? = (raw[k] as? String)?.takeIf { it.isNotBlank() }
            return when (raw["type"]) {
                "open_url" -> {
                    val url = str("url")?.trim() ?: return null
                    if (isOpenable(url)) OpenUrl(url) else null
                }
                "add_tag" -> AddTag(str("key") ?: return null, raw["value"] as? String ?: "")
                "remove_tag" -> RemoveTag(str("key") ?: return null)
                "track_event" -> TrackEvent(str("name") ?: return null)
                "request_push" -> RequestPush
                else -> null
            }
        }
    }
}

/** A message from the bridge script. */
internal sealed class InAppAction {
    object Ready : InAppAction()
    object Backdrop : InAppAction()
    /** The author's auto-dismiss time ran out. */
    object Timeout : InAppAction()
    /** A button: its id and what it does. An empty list only closes. */
    data class Click(val buttonId: String?, val steps: List<InAppStep>) : InAppAction()

    companion object {
        /** null for anything the bridge does not define. */
        fun parse(body: Map<String, Any?>): InAppAction? = when (body["action"]) {
            "ready" -> Ready
            "backdrop" -> Backdrop
            "timeout" -> Timeout
            "click" -> Click(
                (body["buttonId"] as? String)?.takeIf { it.isNotBlank() },
                (body["actions"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().mapNotNull { InAppStep.parse(it) },
            )
            else -> null
        }
    }
}
