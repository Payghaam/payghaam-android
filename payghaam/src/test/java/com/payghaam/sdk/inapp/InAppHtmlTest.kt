package com.payghaam.sdk.inapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The document the WebView loads and the taps the bridge accepts. The WebView
 * enforces the CSP, so these pin that it is there, first, and that only our
 * script carries the nonce. Mirrors InAppHTMLTests in the iOS SDK.
 */
class InAppHtmlTest {
    private val studioDoc = "<!DOCTYPE html><html dir=\"rtl\"><head><meta charset=\"utf-8\"></head>" +
        "<body><div class=\"pg-overlay\" data-pg-dismiss=\"true\"><button data-pg-action=\"close\">x</button></div></body></html>"

    @Test fun cspIsTheFirstThingInHead() {
        val out = InAppHtml.prepare(studioDoc, "ar", "N1")
        val afterHead = out.substring(out.indexOf("<head>") + "<head>".length)
        assertTrue(afterHead.startsWith("<meta http-equiv=\"Content-Security-Policy\""))
        assertTrue(out.contains("script-src 'nonce-N1'"))
        assertTrue(out.contains("default-src 'none'"))
    }

    @Test fun bridgeRunsAtTheEndOfBodyWithTheNonce() {
        val out = InAppHtml.prepare(studioDoc, null, "N2")
        val script = out.indexOf("<script nonce=\"N2\">")
        assertTrue(script in out.indexOf("pg-overlay")..out.indexOf("</body>"))
    }

    @Test fun messageScriptsGetNoNonce() {
        val out = InAppHtml.prepare("<html><head></head><body><script>alert(1)</script></body></html>", null, "N3")
        assertTrue("left as-is; the CSP is what blocks it", out.contains("<script>alert(1)</script>"))
        assertEquals(1, out.split("nonce=\"N3\"").size - 1)
    }

    @Test fun fragmentIsWrappedAndRtlForArabic() {
        val out = InAppHtml.prepare("<p>مرحبا</p>", "ar-SA", "N")
        assertTrue(out.startsWith("<!DOCTYPE html><html dir=\"rtl\">"))
        assertTrue(out.contains("viewport-fit=cover"))
        assertFalse(InAppHtml.prepare("<p>hi</p>", "en", "N").contains("dir=\"rtl\""))
    }

    @Test fun bridgeReadsAButtonsActionList() {
        val click = InAppAction.parse(
            mapOf(
                "action" to "click",
                "buttonId" to "cta",
                "actions" to listOf(
                    mapOf("type" to "add_tag", "key" to "plan", "value" to "pro"),
                    mapOf("type" to "remove_tag", "key" to "trial"),
                    mapOf("type" to "track_event", "name" to "upgrade_tapped"),
                    mapOf("type" to "open_url", "url" to "myapp://pro"),
                    mapOf("type" to "request_push"),
                ),
            ),
        )
        assertEquals(
            InAppAction.Click(
                "cta",
                listOf(
                    InAppStep.AddTag("plan", "pro"),
                    InAppStep.RemoveTag("trial"),
                    InAppStep.TrackEvent("upgrade_tapped"),
                    InAppStep.OpenUrl("myapp://pro"),
                    InAppStep.RequestPush,
                ),
            ),
            click,
        )
        // A button with no actions only closes.
        assertEquals(InAppAction.Click(null, emptyList()), InAppAction.parse(mapOf("action" to "click", "buttonId" to " ")))
        assertEquals(InAppAction.Timeout, InAppAction.parse(mapOf("action" to "timeout")))
    }

    @Test fun unsafeOrUnknownStepsAreDroppedAndTheRestRun() {
        val click = InAppAction.parse(
            mapOf(
                "action" to "click",
                "actions" to listOf(
                    mapOf("type" to "eval", "code" to "x"),
                    mapOf("type" to "add_tag"),
                    mapOf("type" to "open_url", "url" to "javascript:alert(1)"),
                    mapOf("type" to "open_url", "url" to "intent://x#Intent;end"),
                    mapOf("type" to "open_url", "url" to "file:///etc/hosts"),
                    mapOf("type" to "track_event", "name" to "kept"),
                ),
            ),
        )
        assertEquals(InAppAction.Click(null, listOf(InAppStep.TrackEvent("kept"))), click)
        assertNull(InAppAction.parse(mapOf("action" to "eval")))
    }

    @Test fun bridgeScriptHandlesBothButtonFormsAndTheTimer() {
        val script = InAppHtml.bridgeScript("N")
        assertTrue(script.contains("[data-pg-actions], [data-pg-action]"))
        assertTrue(script.contains("data-pg-auto-dismiss"))
    }
}
