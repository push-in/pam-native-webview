package dev.pam.webview

import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pam.nativeapp.protocol.WireMap
import dev.pam.nativeapp.protocol.WireValue
import java.util.concurrent.CopyOnWriteArrayList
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

    @Test
    fun aMainFrameMessageCarriesItsOrigin() {
        load(MAIN_FRAME_POSTS)
        awaitMessage("from-main")
        assertEquals(listOf("from-main" to TRUSTED_ORIGIN), settledMessages())
        assertEquals(emptyList<Pair<String, String>>(), errors.toList())
    }

    /** The pam://message shortcut also works without a script (a plain link). */
    @Test
    fun aMainFramePamMessageUrlStillPosts() {
        // The Android 7 WebView never consults shouldOverrideUrlLoading for a script navigation.
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
        load(
            "<script>document.addEventListener('DOMContentLoaded',function(){" +
                "setTimeout(function(){location.href='pam://message?data=from-main';},300);});</script>",
        )
        awaitMessage("from-main")
        assertEquals(listOf("from-main" to TRUSTED_ORIGIN), settledMessages())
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

    /** Needs no script in the iframe: its `src` alone used to post. */
    @Test
    fun anIframeCannotPostThroughAPamMessageUrl() {
        load("""<iframe src="pam://message?data=from-iframe"></iframe>""" + MAIN_FRAME_POSTS)
        assertOnlyTheMainFramePosted()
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

    private fun load(body: String) {
        instrumentation.runOnMainSync {
            val created = PamWebView(instrumentation.targetContext)
            created.onProtocolEvent = { kind, payload ->
                when (kind) {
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
            created.loadDataWithBaseURL(
                TRUSTED_PAGE,
                "<!doctype html><html><body>$body</body></html>",
                "text/html",
                "UTF-8",
                TRUSTED_PAGE,
            )
            view = created
        }
    }

    private fun text(values: Map<String, WireValue>, key: String) = (values[key] as? WireValue.Text)?.value.orEmpty()

    private fun awaitMessage(text: String) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (messages.none { it.first == text }) {
            assertTrue(
                "\"$text\" never arrived; messages ${messages.map { it.first.take(40) to it.second }}, errors $errors",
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

    private companion object {
        const val WEB_VIEW_ERROR = 49
        const val WEB_VIEW_MESSAGE = 50
        const val TRUSTED_HOST = "trusted.example"
        const val TRUSTED_PAGE = "https://trusted.example/"
        const val TRUSTED_ORIGIN = "https://trusted.example"
        const val MESSAGE_DROPPED = "message-dropped"

        /** The main frame posts after the iframes had their chance. */
        const val MAIN_FRAME_POSTS =
            "<script>document.addEventListener('DOMContentLoaded',function(){" +
                "setTimeout(function(){window.ReactNativeWebView.postMessage('from-main');},500);});</script>"
    }
}
