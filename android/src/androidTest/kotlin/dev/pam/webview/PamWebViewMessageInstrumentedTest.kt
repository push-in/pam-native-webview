package dev.pam.webview

import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pam.nativeapp.protocol.WireMap
import dev.pam.nativeapp.protocol.WireValue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/**
 * The page → PHP channel as PHP receives it (the WEB_VIEW_MESSAGE and
 * WEB_VIEW_ERROR payloads): only the main frame posts, each message carries
 * the origin of the page that posted it, and a message larger than the
 * bridge carries is reported instead of taking the app down.
 *
 * The pages load with `https://trusted.example/` as their URL and origin, so
 * nothing goes to the network. `anOversizedMessage…` sorts last on purpose:
 * where the bridge crashes on it, the test process dies with that test, and
 * the other tests of this class have already reported.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class PamWebViewMessageInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val messages = CopyOnWriteArrayList<Pair<String, String>>()
    private val errors = CopyOnWriteArrayList<Pair<String, String>>()
    private val loaded = CountDownLatch(1)
    private var view: PamWebView? = null

    @After
    fun releaseTheView() {
        instrumentation.runOnMainSync { view?.releaseHost() }
    }

    /** A sandboxed iframe has an opaque origin: an embed, an ad or a widget of another site. */
    @Test
    fun aFrameOfAnotherOriginCannotPost() {
        load(
            """<iframe sandbox="allow-scripts" srcdoc="<script>window.ReactNativeWebView.postMessage('from-iframe')</script>"></iframe>""" +
                MAIN_FRAME_POSTS,
        )
        assertOnlyTheMainFramePosted()
    }

    /**
     * An iframe served from another host (an ad or an embed of another
     * site): it reaches the object and posts, and nothing gets to PHP.
     * The frame also tells the page it posted, so the test cannot pass
     * because the call never ran.
     */
    @Test
    fun aFrameOfAnotherHostCannotPost() {
        // WebView.getWebViewClient() (to keep the plugin's own client in front) is API 26+.
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
        load(
            "<script>window.addEventListener('message',function(e){" +
                "if(e.data==='frame-posted'&&e.origin==='https://other-host.example')window.framePosted=true;});</script>" +
                """<iframe src="${OTHER_PAGE}frame"></iframe>""" + MAIN_FRAME_POSTS,
            served = mapOf(
                "${OTHER_PAGE}frame" to "<!doctype html><script>" +
                    "window.ReactNativeWebView.postMessage('from-other-host');" +
                    "window.parent.postMessage('frame-posted','*');</script>",
            ),
        )
        awaitTrue("the other host's frame to post") { evaluate("String(window.framePosted)") == "\"true\"" }
        assertOnlyTheMainFramePosted()
    }

    @Test
    fun aMainFrameMessageCarriesItsOrigin() {
        load(MAIN_FRAME_POSTS)
        awaitMessage("from-main")
        assertEquals(listOf("from-main" to TRUSTED_ORIGIN), settledMessages())
        assertEquals(emptyList<Pair<String, String>>(), errors.toList())
    }

    /**
     * A main frame on a host outside allowedHosts cannot post. Navigation
     * never leads there; the page is loaded straight, as a redirect the
     * navigation check missed would leave it.
     */
    @Test
    fun aMainFrameOfAnotherHostCannotPost() {
        load(
            "<script>document.addEventListener('DOMContentLoaded',function(){setTimeout(function(){" +
                "window.ReactNativeWebView.postMessage('from-main');window.mainPosted=true;},500);});</script>",
            page = OTHER_PAGE,
        )
        awaitTrue("the page to post") { evaluate("String(window.mainPosted)") == "\"true\"" }
        assertEquals(emptyList<Pair<String, String>>(), settledMessages())
    }

    /**
     * The pam://message?data= navigation of 0.2.0 posts nothing: Android does
     * not say which frame asked for it. The navigation is cancelled, and the
     * page stays.
     */
    @Test
    fun aPamMessageUrlNoLongerPosts() {
        // The Android 7 WebView never consults shouldOverrideUrlLoading for a script navigation.
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
        load(
            "<script>window.stayed='yes';document.addEventListener('DOMContentLoaded',function(){" +
                "setTimeout(function(){location.href='pam://message?data=from-link';},100);});</script>" +
                MAIN_FRAME_POSTS,
        )
        assertOnlyTheMainFramePosted()
        assertEquals("\"yes\"", evaluate("String(window.stayed)"))
    }

    /** An embed allowed to navigate the top (an ad after one tap) cannot post as the main frame through pam://message. */
    @Test
    fun aFrameNavigatingTheTopCannotPostThroughAPamMessageUrl() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
        load(
            """<iframe sandbox="allow-scripts allow-top-navigation" srcdoc="<script>setTimeout(function(){top.location.href='pam://message?data=from-iframe';},100)</script>"></iframe>""" +
                MAIN_FRAME_POSTS,
        )
        assertOnlyTheMainFramePosted()
    }

    /** Same origin, but not the main frame: as on iOS, only the main frame posts. */
    @Test
    fun aSameOriginFrameCannotPostEither() {
        load(
            """<iframe srcdoc="<script>window.ReactNativeWebView.postMessage('from-iframe')</script>"></iframe>""" +
                MAIN_FRAME_POSTS,
        )
        assertOnlyTheMainFramePosted()
    }

    /**
     * A page that allowedHosts no longer covers stays shown after the Blocked
     * error. It can no longer post, and it gets no further answer from the
     * host (injectedJavaScript).
     */
    @Test
    fun anExcludedPageNeitherPostsNorGetsAnswers() {
        load(MAIN_FRAME_POSTS)
        assertTrue("the page never finished loading", loaded.await(15, TimeUnit.SECONDS))
        awaitMessage("from-main")
        instrumentation.runOnMainSync { view?.setInjectedJavaScript("window.pamAnswer=1;") }
        assertEquals("\"1\"", evaluate("String(window.pamAnswer)"))
        instrumentation.runOnMainSync {
            view?.setAllowedHosts("other.example")
            view?.setInjectedJavaScript("window.pamAnswer=2;")
        }
        assertEquals("\"1\"", evaluate("String(window.pamAnswer)"))
        assertEquals("\"sent\"", evaluate("window.ReactNativeWebView.postMessage('after-exclusion'),'sent'"))
        assertEquals(listOf("from-main" to TRUSTED_ORIGIN), settledMessages())
        assertEquals(listOf(PamWebBridge.ERROR_BLOCKED), errors.map { it.second })
    }

    /** Needs no script in the iframe: its `src` alone used to post. */
    @Test
    fun anIframeCannotPostThroughAPamMessageUrl() {
        load("""<iframe src="pam://message?data=from-iframe"></iframe>""" + MAIN_FRAME_POSTS)
        assertOnlyTheMainFramePosted()
    }

    /**
     * Inline HTML (`WebView::make('<html>…')`) has no origin of its own, and
     * allowedHosts, which only limits where it navigates, keeps its messages.
     */
    @Test
    fun anInlinePageStillPostsWithANullOrigin() {
        load(MAIN_FRAME_POSTS, inline = true)
        awaitMessage("from-main")
        assertEquals(listOf("from-main" to OPAQUE_ORIGIN), settledMessages())
    }

    /**
     * 1 MiB of text plus the origin is more than one WEB_VIEW_MESSAGE payload
     * carries (the core's 1 MiB wire limit). The page keeps working: its next
     * message arrives, and onError says why the big one did not.
     */
    @Test
    fun anOversizedMessageIsReportedAndTheAppStaysAlive() {
        load(
            "<script>document.addEventListener('DOMContentLoaded',function(){setTimeout(function(){" +
                "window.ReactNativeWebView.postMessage('A'.repeat(1048576));" +
                "window.ReactNativeWebView.postMessage('after');},300);});</script>",
        )
        awaitMessage("after")
        assertEquals(listOf("after" to TRUSTED_ORIGIN), settledMessages())
        assertEquals(listOf(MESSAGE_DROPPED), errors.map { it.second })
    }

    private fun load(
        body: String,
        inline: Boolean = false,
        page: String = TRUSTED_PAGE,
        served: Map<String, String> = emptyMap(),
    ) {
        instrumentation.runOnMainSync {
            val created = PamWebView(instrumentation.targetContext)
            created.onProtocolEvent = { kind, payload ->
                when (kind) {
                    WEB_VIEW_LOAD -> loaded.countDown()
                    WEB_VIEW_MESSAGE -> WireMap.decode(payload).let {
                        messages += text(it, "message") to text(it, "url")
                    }
                    WEB_VIEW_ERROR -> WireMap.decode(payload).let {
                        errors += text(it, "message") to text(it, "code")
                    }
                }
            }
            created.setJavaScriptEnabled(true)
            created.setAllowedHosts(TRUSTED_HOST)
            if (served.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                created.webViewClient = Serving(created.webViewClient, served)
            }
            val html = "<!doctype html><html><body>$body</body></html>"
            if (inline) {
                created.setSource(html)
            } else {
                created.loadDataWithBaseURL(page, html, "text/html", "UTF-8", page)
            }
            view = created
        }
    }

    /** The page's answer to a script, as JSON (evaluateJavascript). */
    private fun evaluate(script: String): String {
        val result = AtomicReference<String>()
        val done = CountDownLatch(1)
        instrumentation.runOnMainSync {
            view?.evaluateJavascript(script) {
                result.set(it)
                done.countDown()
            }
        }
        assertTrue("$script never answered", done.await(10, TimeUnit.SECONDS))
        return result.get()
    }

    private fun text(values: Map<String, WireValue>, key: String) = (values[key] as? WireValue.Text)?.value.orEmpty()

    private fun awaitMessage(text: String) {
        awaitTrue("\"$text\" to arrive") { messages.any { it.first == text } }
    }

    private fun awaitTrue(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (!condition()) {
            assertTrue(
                "timed out waiting for $description; messages ${messages.map { it.first.take(40) to it.second }}, errors $errors",
                SystemClock.uptimeMillis() < deadline,
            )
            Thread.sleep(50)
        }
    }

    /** Everything delivered once a late message would have arrived. */
    private fun settledMessages(): List<Pair<String, String>> {
        Thread.sleep(1_000)
        return messages.map { it.first.take(40) to it.second }
    }

    private fun assertOnlyTheMainFramePosted() {
        awaitMessage("from-main")
        assertEquals(listOf("from-main" to TRUSTED_ORIGIN), settledMessages())
    }

    /**
     * The plugin's own client in front, plus pages served without the network
     * (`served`: URL to HTML), as another host would serve them.
     */
    private class Serving(private val plugin: WebViewClient, private val served: Map<String, String>) : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            served[request.url.toString()]?.let {
                WebResourceResponse("text/html", "UTF-8", ByteArrayInputStream(it.toByteArray()))
            } ?: plugin.shouldInterceptRequest(view, request)

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
            plugin.shouldOverrideUrlLoading(view, request)

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun shouldOverrideUrlLoading(view: WebView, url: String) = plugin.shouldOverrideUrlLoading(view, url)

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) = plugin.onPageStarted(view, url, favicon)

        override fun onPageFinished(view: WebView, url: String) = plugin.onPageFinished(view, url)

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) =
            plugin.onReceivedError(view, request, error)

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail) =
            plugin.onRenderProcessGone(view, detail)
    }

    private companion object {
        const val WEB_VIEW_LOAD = 48
        const val WEB_VIEW_ERROR = 49
        const val WEB_VIEW_MESSAGE = 50
        const val TRUSTED_HOST = "trusted.example"
        const val TRUSTED_PAGE = "https://trusted.example/"
        const val TRUSTED_ORIGIN = "https://trusted.example"
        const val OTHER_PAGE = "https://other-host.example/"

        /** What PHP reads: the origin of a page without one, and the onError code of a dropped message. */
        const val OPAQUE_ORIGIN = "null"
        const val MESSAGE_DROPPED = "message-dropped"

        /** The main frame posts after the iframes had their chance. */
        const val MAIN_FRAME_POSTS =
            "<script>document.addEventListener('DOMContentLoaded',function(){" +
                "setTimeout(function(){window.ReactNativeWebView.postMessage('from-main');},500);});</script>"
    }
}
