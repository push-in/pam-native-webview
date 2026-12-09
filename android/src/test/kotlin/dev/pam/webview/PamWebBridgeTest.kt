package dev.pam.webview

import android.view.View
import dev.pam.nativeapp.protocol.WireMap
import dev.pam.nativeapp.protocol.WireValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PamWebBridgeTest {
    @Test
    fun exposesTheReactNativeWebViewChannelAndItsAlias() {
        assertEquals("ReactNativeWebView", PamWebBridge.INTERFACE_NAME)
        assertTrue(PamWebBridge.ALIAS_SCRIPT.contains("window.PamNative.postMessage"))
        assertTrue(PamWebBridge.ALIAS_SCRIPT.contains("window.ReactNativeWebView.postMessage"))
    }

    @Test
    fun aMessageIsOneWirePayloadWithItsOrigin() {
        assertEquals(
            mapOf("message" to WireValue.Text("{\"type\":1}"), "url" to WireValue.Text(ORIGIN)),
            WireMap.decode(payload("{\"type\":1}", ORIGIN)),
        )
        assertEquals(
            mapOf("message" to WireValue.Text(""), "url" to WireValue.Text("null")),
            WireMap.decode(payload("", PamWebBridge.OPAQUE_ORIGIN)),
        )
    }

    /** The limit counts UTF-8 bytes of the whole payload, as the core's WireMap does, never characters. */
    @Test
    fun aMessageLargerThanOnePayloadIsDroppedWithoutThrowing() {
        val room = PamWebBridge.MAX_PAYLOAD_BYTES - WIRE_OVERHEAD - ORIGIN.length
        assertEquals(PamWebBridge.MAX_PAYLOAD_BYTES, payload("a".repeat(room), ORIGIN).size)
        assertNull(PamWebBridge.messagePayload("a".repeat(room + 1), ORIGIN))
        // "é" is 2 bytes in UTF-8: half as many characters fit.
        assertEquals(PamWebBridge.MAX_PAYLOAD_BYTES - 1, payload("é".repeat(room / 2), ORIGIN).size)
        assertNull(PamWebBridge.messagePayload("é".repeat(room / 2 + 1), ORIGIN))
        // The page's postMessage('A'.repeat(1048576)) that used to crash the app.
        assertNull(PamWebBridge.messagePayload("A".repeat(1_048_576), ORIGIN))
        assertNull(PamWebBridge.messagePayload("A".repeat(4 * 1_048_576), ORIGIN))
    }

    @Test
    fun thePageOriginIsWhatTheMessageListenerReports() {
        assertEquals("https://trusted.example", PamWebBridge.originOf("https://trusted.example/app?x=1#top"))
        assertEquals("https://trusted.example", PamWebBridge.originOf("HTTPS://Trusted.Example:443/"))
        assertEquals("http://example.com", PamWebBridge.originOf("http://example.com:80/a"))
        assertEquals("http://10.0.2.2:8000", PamWebBridge.originOf("http://10.0.2.2:8000/"))
        assertEquals("https://example.com:8443", PamWebBridge.originOf("https://example.com:8443"))
        for (page in listOf(null, "", "about:blank", "data:text/html,x", "file:///android_asset/a.html", "content://x/y", "not a url")) {
            assertEquals(page, PamWebBridge.OPAQUE_ORIGIN, PamWebBridge.originOf(page))
        }
    }

    @Test
    fun onlyAllowedHostsPostOnAnyPortAndInlinePagesStayAllowed() {
        val hosts = setOf("trusted.example")
        assertTrue(PamWebBridge.allowsOrigin("https://trusted.example", hosts))
        assertTrue(PamWebBridge.allowsOrigin("http://trusted.example:8000", hosts))
        assertFalse(PamWebBridge.allowsOrigin("https://evil.example", hosts))
        assertFalse(PamWebBridge.allowsOrigin("https://trusted.example.evil.example", hosts))
        assertFalse(PamWebBridge.allowsOrigin("not an origin", hosts))
        assertTrue(PamWebBridge.allowsOrigin(PamWebBridge.OPAQUE_ORIGIN, hosts))
        assertTrue(PamWebBridge.allowsOrigin("https://evil.example", emptySet()))
    }

    @Test
    fun allowedHostsLimitPagesAndNavigationButNeverInlineContent() {
        val hosts = setOf("trusted.example")
        assertTrue(PamWebBridge.allowsPage("https", "Trusted.Example", hosts))
        assertFalse(PamWebBridge.allowsPage("https", "evil.example", hosts))
        assertFalse(PamWebBridge.allowsPage("pam", "message", hosts))
        assertFalse(PamWebBridge.allowsPage("file", null, hosts))
        assertTrue(PamWebBridge.allowsPage("about", null, hosts))
        assertTrue(PamWebBridge.allowsPage("data", null, hosts))
        assertTrue(PamWebBridge.allowsPage("https", "evil.example", emptySet()))

        assertTrue(PamWebBridge.allowsNavigation("https", "trusted.example", hosts))
        assertTrue(PamWebBridge.allowsNavigation("about", null, hosts))
        assertFalse(PamWebBridge.allowsNavigation("data", null, hosts))
        assertFalse(PamWebBridge.allowsNavigation("https", "evil.example", hosts))
        assertTrue(PamWebBridge.allowsNavigation("data", null, emptySet()))
    }

    @Test
    fun runsAChangedScriptOnlyOnALoadedPage() {
        assertTrue(PamWebBridge.runsOnChange("a", "b", pageLoaded = true))
        assertFalse(PamWebBridge.runsOnChange("a", "a", pageLoaded = true))
        assertFalse(PamWebBridge.runsOnChange("a", "", pageLoaded = true))
        assertFalse(PamWebBridge.runsOnChange("a", "b", pageLoaded = false))
    }

    @Test
    fun aFixedPageNeverOverScrolls() {
        assertEquals(View.OVER_SCROLL_NEVER, PamWebBridge.overScrollMode(1, scrollEnabled = false))
        assertEquals(View.OVER_SCROLL_NEVER, PamWebBridge.overScrollMode(3, scrollEnabled = true))
        assertEquals(View.OVER_SCROLL_ALWAYS, PamWebBridge.overScrollMode(2, scrollEnabled = true))
        assertEquals(View.OVER_SCROLL_IF_CONTENT_SCROLLS, PamWebBridge.overScrollMode(1, scrollEnabled = true))
    }

    @Test
    fun pausesInTheBackgroundAndWhenCovered() {
        assertTrue(PamWebBridge.runs(hostActive = true, shown = true))
        assertFalse(PamWebBridge.runs(hostActive = false, shown = true))
        assertFalse(PamWebBridge.runs(hostActive = true, shown = false))
    }

    @Test
    fun aBlockedNavigationOnlyFailsALoadThatNeverShowedAPage() {
        assertTrue(PamWebBridge.blockedNavigationFails(pageLoaded = false))
        assertFalse(PamWebBridge.blockedNavigationFails(pageLoaded = true))
    }

    @Test
    fun errorCodesMatchThePhpEnum() {
        assertEquals("load", PamWebBridge.ERROR_LOAD)
        assertEquals("timeout", PamWebBridge.ERROR_TIMEOUT)
        assertEquals("blocked", PamWebBridge.ERROR_BLOCKED)
        assertEquals("process-gone", PamWebBridge.ERROR_PROCESS_GONE)
        assertEquals("message-dropped", PamWebBridge.ERROR_MESSAGE_DROPPED)
    }

    private fun payload(message: String, origin: String): ByteArray =
        PamWebBridge.messagePayload(message, origin) ?: throw AssertionError("${message.length} characters did not fit")

    private companion object {
        const val ORIGIN = "https://trusted.example"

        /** Map count (2), then per key: key length (2), key, type (1), value length (4). */
        const val WIRE_OVERHEAD = 2 + (2 + "message".length + 1 + 4) + (2 + "url".length + 1 + 4)
    }
}
