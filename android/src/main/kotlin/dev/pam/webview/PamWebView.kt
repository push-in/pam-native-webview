package dev.pam.webview

import dev.pam.nativeapp.views.NativePropertyView
import dev.pam.nativeapp.protocol.WireValue
import dev.pam.nativeapp.protocol.WireMap

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.net.URI

/**
 * Page ↔ host channel rules shared by the Android and iOS web views, kept
 * pure for JVM tests.
 *
 * Pages post with `window.PamNative.postMessage(text)` or, for pages written
 * for react-native-webview, `window.ReactNativeWebView.postMessage(text)`;
 * the second exists from document start. The host answers by changing
 * `injectedJavaScript`: a loaded page runs each new script once.
 *
 * Only the main frame posts, and only from a host of `allowedHosts`. Each
 * message carries the origin of the page that posted it (`scheme://host`,
 * plus the port when it is not the default one), never a URL a frame could
 * borrow.
 */
internal object PamWebBridge {
    const val INTERFACE_NAME = "ReactNativeWebView"

    /** One wire payload (`WireMap`, keys and lengths included): what the core carries per event. */
    const val MAX_PAYLOAD_BYTES = 1_048_576

    /** How the web message listener reports a page without an http(s) origin (inline HTML, file:, content:, data:). */
    const val OPAQUE_ORIGIN = "null"

    /** `PamNative.postMessage` as an alias of the document-start interface. */
    const val ALIAS_SCRIPT =
        "window.PamNative=window.PamNative||{};" +
            "window.PamNative.postMessage=function(v){window.ReactNativeWebView.postMessage(String(v));};true;"

    /**
     * The WEB_VIEW_MESSAGE payload PHP receives, or null when the message and
     * its origin are more than one wire payload: the page reports it through
     * onError instead of taking the app down.
     */
    fun messagePayload(message: String, origin: String): ByteArray? {
        // UTF-8 never takes fewer bytes than UTF-16 units: no copy of a message that cannot fit.
        if (message.length > MAX_PAYLOAD_BYTES) return null
        return try {
            WireMap.encode(mapOf("message" to WireValue.Text(message), "url" to WireValue.Text(origin)))
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * The origin of a page URL, serialized as the web message listener
     * reports one: `https://host`, `http://host:8000`, and [OPAQUE_ORIGIN]
     * for every other page (file: and content: included).
     */
    fun originOf(url: String?): String {
        val uri = url?.let { runCatching { URI(it) }.getOrNull() } ?: return OPAQUE_ORIGIN
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()
        if (host == null || (scheme != "http" && scheme != "https")) return OPAQUE_ORIGIN
        val defaultPort = if (scheme == "https") 443 else 80
        return if (uri.port == -1 || uri.port == defaultPort) "$scheme://$host" else "$scheme://$host:${uri.port}"
    }

    /**
     * Whether a message from this origin reaches PHP: every origin with no
     * `allowedHosts`, otherwise a listed host on any port (as navigation).
     * A page without an origin (inline HTML, or a data: page an allowed one
     * opened) is the app's own content.
     */
    fun allowsOrigin(origin: String, allowedHosts: Set<String>): Boolean {
        if (allowedHosts.isEmpty() || origin == OPAQUE_ORIGIN) return true
        val host = runCatching { URI(origin).host }.getOrNull() ?: return false
        return host.lowercase() in allowedHosts
    }

    /**
     * Whether a page may show and get `injectedJavaScript`: every page with
     * no `allowedHosts`, otherwise a listed host, or inline content
     * (`about:`, `data:`) that the app loaded.
     */
    fun allowsPage(scheme: String?, host: String?, allowedHosts: Set<String>): Boolean {
        if (allowedHosts.isEmpty() || scheme == "about" || scheme == "data") return true
        return host?.lowercase() in allowedHosts
    }

    /**
     * Whether the main frame may navigate there. A page never navigates to a
     * data: URL with allowedHosts set: its origin is the opaque one that
     * inline HTML posts with.
     */
    fun allowsNavigation(scheme: String?, host: String?, allowedHosts: Set<String>): Boolean =
        !(allowedHosts.isNotEmpty() && scheme == "data") && allowsPage(scheme, host, allowedHosts)

    /** A changed, non-empty script runs at once on a page that already finished loading. */
    fun runsOnChange(previous: String, next: String, pageLoaded: Boolean): Boolean =
        pageLoaded && next.isNotEmpty() && next != previous

    /** `ScrollOverScrollMode` (1 auto, 2 always, 3 never); a web view that does not scroll never over-scrolls. */
    fun overScrollMode(mode: Int, scrollEnabled: Boolean): Int = when {
        !scrollEnabled || mode == 3 -> View.OVER_SCROLL_NEVER
        mode == 2 -> View.OVER_SCROLL_ALWAYS
        else -> View.OVER_SCROLL_IF_CONTENT_SCROLLS
    }

    /** Paused while the host app is in the background or the view is not shown (covered route, hidden tab). */
    fun runs(hostActive: Boolean, shown: Boolean): Boolean = hostActive && shown

    /** `WebViewErrorCode` values (PHP); the `code` field of `WEB_VIEW_ERROR`. */
    const val ERROR_LOAD = "load"
    const val ERROR_TIMEOUT = "timeout"
    const val ERROR_BLOCKED = "blocked"
    const val ERROR_PROCESS_GONE = "process-gone"
    const val ERROR_MESSAGE_DROPPED = "message-dropped"

    /**
     * A main-frame navigation outside `allowedHosts` is only cancelled once a
     * page is shown (a link, `target=_blank`, a script redirect): the page
     * stays. Before the first page finishes it fails the load, since nothing
     * would ever show.
     */
    fun blockedNavigationFails(pageLoaded: Boolean): Boolean = !pageLoaded
}

/** Existing reserved core protocol IDs; never renumbered by the plugin. */
private object WebViewWire {
    const val WEB_VIEW_SOURCE = 325
    const val WEB_VIEW_JAVA_SCRIPT_ENABLED = 326
    const val WEB_VIEW_DOM_STORAGE_ENABLED = 327
    const val WEB_VIEW_USER_AGENT = 328
    const val WEB_VIEW_INJECTED_JAVA_SCRIPT = 329
    const val WEB_VIEW_ALLOWS_INLINE_MEDIA = 330
    const val WEB_VIEW_ALLOWED_HOSTS = 366
    const val SCROLL_ENABLED = 64
    const val SCROLL_OVER_SCROLL_MODE = 181
    const val WEB_VIEW_LOAD = 48
    const val WEB_VIEW_ERROR = 49
    const val WEB_VIEW_MESSAGE = 50
}

@SuppressLint("SetJavaScriptEnabled")
internal class PamWebView(context: Context) : WebView(context), NativePropertyView {
    override var onProtocolEvent: ((Int, ByteArray) -> Unit)? = null
    override fun pauseHost() = onHostPause()
    override fun resumeHost() = onHostResume()
    override fun releaseHost() {
        if (processGone) destroyRetired() else destroy()
    }
    override fun applyProtocolProperty(key: Int, value: WireValue?) {
        if (processGone) return
        when (key) {
            WebViewWire.WEB_VIEW_SOURCE -> setSource((value as? WireValue.Text)?.value ?: "")
            WebViewWire.WEB_VIEW_JAVA_SCRIPT_ENABLED -> setJavaScriptEnabled((value as? WireValue.Flag)?.value ?: true)
            WebViewWire.WEB_VIEW_DOM_STORAGE_ENABLED -> setDomStorageEnabled((value as? WireValue.Flag)?.value ?: true)
            WebViewWire.WEB_VIEW_USER_AGENT -> setUserAgent((value as? WireValue.Text)?.value ?: "")
            WebViewWire.WEB_VIEW_INJECTED_JAVA_SCRIPT -> setInjectedJavaScript((value as? WireValue.Text)?.value ?: "")
            WebViewWire.WEB_VIEW_ALLOWS_INLINE_MEDIA -> setAllowsInlineMedia((value as? WireValue.Flag)?.value ?: true)
            WebViewWire.WEB_VIEW_ALLOWED_HOSTS -> setAllowedHosts((value as? WireValue.Text)?.value ?: "")
            WebViewWire.SCROLL_ENABLED -> setScrollEnabled((value as? WireValue.Flag)?.value ?: true)
            WebViewWire.SCROLL_OVER_SCROLL_MODE -> setOverScrollModeValue((value as? WireValue.Integer)?.value?.toInt() ?: 1)
        }
    }
    private val defaultUserAgent = settings.userAgentString
    private var source = ""
    private var injectedJavaScript = ""
    private var allowedHosts: Set<String> = emptySet()
    private val main = Handler(Looper.getMainLooper())
    private var loadTimeout: Runnable? = null
    private var pageLoaded = false
    private var scrollEnabled = true
    private var overScrollModeValue = 1
    private var hostActive = true
    private var running = true
    /** The renderer died: this WebView can never be used again (Android 8.0+ contract). */
    private var processGone = false

    /**
     * `window.ReactNativeWebView` comes from a web message listener, which
     * tells the main frame from the others and reports the real origin.
     * WebViews without it get no script channel (never the frame-blind
     * `addJavascriptInterface`).
     */
    private val scriptChannel: Boolean
    private var reportedNoScriptChannel = false
    var onLoad: (() -> Unit)? = null
    var onError: ((String, String) -> Unit)? = null

    /** Message text and the origin of the main-frame page that posted it. */
    var onMessage: ((String, String) -> Unit)? = null

    init {
        onLoad = { onProtocolEvent?.invoke(WebViewWire.WEB_VIEW_LOAD, ByteArray(0)) }
        onError = { message, code ->
            onProtocolEvent?.invoke(
                WebViewWire.WEB_VIEW_ERROR,
                WireMap.encode(mapOf("message" to WireValue.Text(message), "code" to WireValue.Text(code))),
            )
        }
        onMessage = { message, origin ->
            val payload = PamWebBridge.messagePayload(message, origin)
            if (payload != null) {
                onProtocolEvent?.invoke(WebViewWire.WEB_VIEW_MESSAGE, payload)
            } else {
                onError?.invoke(
                    "WebView dropped a page message larger than the bridge carries (1 MiB with its origin)",
                    PamWebBridge.ERROR_MESSAGE_DROPPED,
                )
            }
        }

        // Hardened defaults: no file/content access, no popups or new
        // windows, no mixed content, no geolocation, no third-party cookies
        // and no page zoom. Navigation stays inside `allowedHosts`.
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.setSupportMultipleWindows(false)
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.setGeolocationEnabled(false)
        settings.setSupportZoom(false)
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
        // Every frame gets the object ("*"); the listener keeps the main frame
        // of an allowed host. Origin rules cannot say "this host on any port",
        // which allowedHosts means.
        scriptChannel = if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(this, PamWebBridge.INTERFACE_NAME, setOf("*")) { _, message, sourceOrigin, isMainFrame, _ ->
                // Re-serialized, so PHP gets one form whatever the WebView version writes.
                receive(message, PamWebBridge.originOf(sourceOrigin.toString()), isMainFrame)
            }
            true
        } else {
            false
        }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                // Up to 0.2.0, a pam://message?data= navigation posted for the
                // main frame. isForMainFrame names the frame that navigates,
                // not the one that asked: an iframe allowed to navigate the
                // top (an ad after one tap) posted with the main frame's
                // origin. No frame loads it, and nothing posts with it.
                if (isPamMessage(request.url)) return true
                return request.isForMainFrame && !allowsNavigation(request.url)
            }

            // Android 7.0+ (minSdk 24) calls the overload above. This one cannot tell frames apart, so it only blocks.
            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                Uri.parse(url).let { isPamMessage(it) || !allowsNavigation(it) }

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                pageLoaded = false
            }

            override fun onPageFinished(view: WebView, url: String) {
                cancelLoadTimeout()
                pageLoaded = true
                if (settings.javaScriptEnabled) {
                    evaluateJavascript(PamWebBridge.ALIAS_SCRIPT, null)
                    if (!scriptChannel) reportNoScriptChannel()
                }
                // The host's answers go only to a page it allows.
                if (settings.javaScriptEnabled && injectedJavaScript.isNotEmpty() && allows(Uri.parse(url))) {
                    evaluateJavascript(injectedJavaScript, null)
                }
                onLoad?.invoke()
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                if (request.isForMainFrame) {
                    cancelLoadTimeout()
                    onError?.invoke(error.description.toString(), PamWebBridge.ERROR_LOAD)
                }
            }

            // The default (false) kills the whole app process with the
            // renderer (OOM kill while a game is open or in the background,
            // or a renderer crash). Keep the app: retire this view and tell
            // the page owner, who remounts it (new key) or shows a failure.
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (view !== this@PamWebView) return false
                // Only called on Android 8.0+, where the renderer runs out of process.
                val crashed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && detail.didCrash()
                retireAfterProcessGone()
                onError?.invoke(
                    if (crashed) "WebView renderer crashed" else "WebView renderer was killed by the system",
                    PamWebBridge.ERROR_PROCESS_GONE,
                )
                return true
            }
        }
    }

    /**
     * The renderer is gone: no further call may reach this WebView. It stays
     * in the hierarchy the renderer manages (invisible, so it never draws) and
     * is destroyed once detached.
     */
    private fun retireAfterProcessGone() {
        if (processGone) return
        processGone = true
        cancelLoadTimeout()
        pageLoaded = false
        visibility = View.INVISIBLE
        if (!isAttachedToWindow) destroyRetired()
    }

    private var retiredDestroyed = false

    private fun destroyRetired() {
        if (retiredDestroyed) return
        retiredDestroyed = true
        destroy()
    }

    /** A web message listener call (UI thread): text from the main frame of an allowed host. */
    private fun receive(message: WebMessageCompat, origin: String, isMainFrame: Boolean) {
        if (processGone || !isMainFrame || message.type != WebMessageCompat.TYPE_STRING) return
        if (!PamWebBridge.allowsOrigin(origin, allowedHosts)) return
        onMessage?.invoke(message.data.orEmpty(), origin)
    }

    /** No script channel on this WebView: said once, on the first page that runs JavaScript. */
    private fun reportNoScriptChannel() {
        if (reportedNoScriptChannel) return
        reportedNoScriptChannel = true
        onError?.invoke(
            "This Android System WebView cannot deliver page messages (no WEB_MESSAGE_LISTENER); update it",
            PamWebBridge.ERROR_MESSAGE_DROPPED,
        )
    }

    fun setSource(value: String) {
        if (processGone || source == value) return
        source = value
        pageLoaded = false
        if (value.isEmpty()) {
            cancelLoadTimeout()
            stopLoading()
            return
        }
        scheduleLoadTimeout()
        if (value.trimStart().startsWith("<")) {
            loadDataWithBaseURL(null, value, "text/html", "UTF-8", null)
        } else {
            loadUrl(value)
        }
    }

    fun setJavaScriptEnabled(value: Boolean) {
        if (processGone) return
        settings.javaScriptEnabled = value
    }

    fun setDomStorageEnabled(value: Boolean) {
        if (processGone) return
        settings.domStorageEnabled = value
    }

    fun setUserAgent(value: String) {
        if (processGone) return
        settings.userAgentString = value.ifEmpty { defaultUserAgent }
    }

    fun setInjectedJavaScript(value: String) {
        if (processGone) return
        val runNow = settings.javaScriptEnabled &&
            PamWebBridge.runsOnChange(injectedJavaScript, value, pageLoaded) &&
            url?.let { allows(Uri.parse(it)) } == true
        injectedJavaScript = value
        if (runNow) evaluateJavascript(value, null)
    }

    fun setAllowsInlineMedia(value: Boolean) {
        if (processGone) return
        settings.mediaPlaybackRequiresUserGesture = !value
    }

    fun setScrollEnabled(value: Boolean) {
        if (processGone) return
        scrollEnabled = value
        isVerticalScrollBarEnabled = value
        isHorizontalScrollBarEnabled = value
        overScrollMode = PamWebBridge.overScrollMode(overScrollModeValue, scrollEnabled)
    }

    fun setOverScrollModeValue(value: Int) {
        if (processGone) return
        overScrollModeValue = value
        overScrollMode = PamWebBridge.overScrollMode(overScrollModeValue, scrollEnabled)
    }

    fun setAllowedHosts(value: String) {
        if (processGone) return
        allowedHosts = value.lineSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .map(String::lowercase)
            .toSet()
        val current = url?.let(Uri::parse)
        if (current != null && !allows(current)) {
            cancelLoadTimeout()
            stopLoading()
            onError?.invoke("WebView navigation was blocked by the allowed-host policy", PamWebBridge.ERROR_BLOCKED)
        }
    }

    fun onHostPause() {
        hostActive = false
        syncRunning()
    }

    fun onHostResume() {
        hostActive = true
        syncRunning()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncRunning()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncRunning()
    }

    /** A covered route or a background app pauses the page (no frames, timers or animations of this view). */
    private fun syncRunning() {
        if (processGone) return
        val next = PamWebBridge.runs(hostActive, isShown && windowVisibility == View.VISIBLE)
        if (next == running) return
        running = next
        if (next) onResume() else onPause()
    }

    private fun isPamMessage(uri: Uri): Boolean = uri.scheme == "pam" && uri.host == "message"

    private fun allows(uri: Uri): Boolean = PamWebBridge.allowsPage(uri.scheme, uri.host, allowedHosts)

    /** Main-frame navigation check: a blocked one is cancelled, and fails only a load that never showed a page. */
    private fun allowsNavigation(uri: Uri): Boolean {
        if (PamWebBridge.allowsNavigation(uri.scheme, uri.host, allowedHosts)) return true
        if (PamWebBridge.blockedNavigationFails(pageLoaded)) {
            cancelLoadTimeout()
            onError?.invoke("WebView blocked navigation to ${uri.host.orEmpty()}", PamWebBridge.ERROR_BLOCKED)
        }
        return false
    }

    private fun scheduleLoadTimeout() {
        cancelLoadTimeout()
        val timeout = Runnable {
            stopLoading()
            onError?.invoke("WebView navigation timed out after 30 seconds", PamWebBridge.ERROR_TIMEOUT)
        }
        loadTimeout = timeout
        main.postDelayed(timeout, 30_000)
    }

    private fun cancelLoadTimeout() {
        loadTimeout?.let(main::removeCallbacks)
        loadTimeout = null
    }

    override fun onDetachedFromWindow() {
        cancelLoadTimeout()
        super.onDetachedFromWindow()
        if (processGone) destroyRetired()
    }
}
