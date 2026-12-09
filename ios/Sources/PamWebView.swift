import Foundation
import UIKit
import WebKit
import PamNative

/// Page ↔ host channel rules shared with Android (`PamWebBridge.kt`).
///
/// Pages post with `window.PamNative.postMessage(text)` or, for pages written
/// for react-native-webview, `window.ReactNativeWebView.postMessage(text)`;
/// both exist from document start. The host answers by changing
/// `injectedJavaScript`: a loaded page runs each new script once. Only the
/// main frame of an allowed host may post, and each message carries the
/// origin of the page that posted it.
enum PamWebBridge {
    static let handlerName = "pam"

    /// One wire payload (keys and lengths included): what the core carries per event.
    static let maxPayloadBytes = WireMap.maxBytes

    /// The origin of a page without an http(s) one (inline HTML, file:, data:), as Android reports it.
    static let opaqueOrigin = "null"
    static let documentStartScript = """
    window.PamNative = window.PamNative || {};
    window.PamNative.postMessage = function(value) {
        window.webkit.messageHandlers.pam.postMessage(String(value));
    };
    window.ReactNativeWebView = window.ReactNativeWebView || {
        postMessage: function(value) { window.PamNative.postMessage(value); }
    };
    """

    /// The WEB_VIEW_MESSAGE payload PHP receives, or nil when the message and
    /// its origin are more than one wire payload (reported through onError).
    static func messagePayload(_ message: String, origin: String) -> Data? {
        guard message.utf8.count <= maxPayloadBytes else { return nil }
        return try? WireMap.encode(["message": .text(message), "url": .text(origin)])
    }

    /// `https://host`, `http://host:8000` (the port only when it is not the
    /// default one), or `opaqueOrigin` for every other page.
    static func origin(scheme: String, host: String, port: Int) -> String {
        let scheme = scheme.lowercased()
        let host = host.lowercased()
        guard scheme == "http" || scheme == "https", !host.isEmpty else { return opaqueOrigin }
        let defaultPort = scheme == "https" ? 443 : 80
        return port == 0 || port == defaultPort ? "\(scheme)://\(host)" : "\(scheme)://\(host):\(port)"
    }

    /// Every origin with no `allowedHosts`, otherwise a listed host on any
    /// port (as navigation). Inline HTML has no origin and stays allowed.
    static func allowsOrigin(_ origin: String, allowedHosts: Set<String>) -> Bool {
        if allowedHosts.isEmpty || origin == opaqueOrigin { return true }
        guard let host = URLComponents(string: origin)?.host?.lowercased() else { return false }
        return allowedHosts.contains(host)
    }

    static func runsOnChange(previous: String, next: String, pageLoaded: Bool) -> Bool {
        pageLoaded && !next.isEmpty && next != previous
    }

    /// `WebViewErrorCode` values (PHP); the `code` field of `WEB_VIEW_ERROR`.
    static let errorLoad = "load"
    static let errorTimeout = "timeout"
    static let errorBlocked = "blocked"
    static let errorProcessGone = "process-gone"
    static let errorMessageDropped = "message-dropped"

    /// A main-frame navigation outside `allowedHosts` is only cancelled once a
    /// page is shown (a link, `target=_blank`, a script redirect). Before the
    /// first page finishes it fails the load, since nothing would ever show.
    static func blockedNavigationFails(pageLoaded: Bool) -> Bool {
        !pageLoaded
    }
}

/// Existing reserved core protocol IDs; never renumbered by the plugin.
private enum WebViewWire {
    static let webViewSource = 325
    static let webViewJavaScriptEnabled = 326
    static let webViewDomStorageEnabled = 327
    static let webViewUserAgent = 328
    static let webViewInjectedJavaScript = 329
    static let webViewAllowsInlineMedia = 330
    static let webViewAllowedHosts = 366
    static let scrollEnabled = 64
    static let scrollOverScrollMode = 181
    static let webViewLoad = 48
    static let webViewError = 49
    static let webViewMessage = 50
}

final class PamWebView: WKWebView, WKNavigationDelegate, WKScriptMessageHandler, NativePropertyView {
    func releaseHost() {
        cancelLoadTimeout()
        stopLoading()
        navigationDelegate = nil
        configuration.userContentController.removeScriptMessageHandler(forName: PamWebBridge.handlerName)
        onProtocolEvent = nil
    }
    var onProtocolEvent: ((Int, Data) -> Void)?
    func applyProtocolProperty(key: Int, value: WireValue?) {
        switch key {
        case WebViewWire.webViewSource: setSource(value?.webText ?? "")
        case WebViewWire.webViewJavaScriptEnabled: setJavaScriptEnabled(value?.webFlag ?? true)
        case WebViewWire.webViewDomStorageEnabled: setDomStorageEnabled(value?.webFlag ?? true)
        case WebViewWire.webViewUserAgent: setUserAgent(value?.webText ?? "")
        case WebViewWire.webViewInjectedJavaScript: setInjectedJavaScript(value?.webText ?? "")
        case WebViewWire.webViewAllowsInlineMedia: setAllowsInlineMedia(value?.webFlag ?? true)
        case WebViewWire.webViewAllowedHosts: setAllowedHosts(value?.webText ?? "")
        case WebViewWire.scrollEnabled: setScrollEnabled(value?.webFlag ?? true)
        default: break
        }
    }
    var onLoad: (() -> Void)?
    var onError: ((String, String) -> Void)?
    /// Message text and the origin of the main-frame page that posted it.
    var onMessage: ((String, String) -> Void)?
    private var source = ""
    private var injectedJavaScript = ""
    private var javaScriptEnabled = true
    private var allowedHosts: Set<String> = []
    private var loadTimeout: DispatchWorkItem?
    private var pageLoaded = false

    init() {
        let configuration = WKWebViewConfiguration()
        configuration.userContentController.addUserScript(
            WKUserScript(
                source: PamWebBridge.documentStartScript,
                injectionTime: .atDocumentStart,
                forMainFrameOnly: true
            )
        )
        // Hardened defaults: no data detectors, no popups.
        configuration.dataDetectorTypes = []
        configuration.preferences.javaScriptCanOpenWindowsAutomatically = false
        super.init(frame: .zero, configuration: configuration)
        onLoad = { [weak self] in self?.onProtocolEvent?(WebViewWire.webViewLoad, Data()) }
        onError = { [weak self] message, code in
            self?.onProtocolEvent?(
                WebViewWire.webViewError,
                (try? WireMap.encode(["message": .text(message), "code": .text(code)])) ?? Data()
            )
        }
        onMessage = { [weak self] message, origin in
            guard let payload = PamWebBridge.messagePayload(message, origin: origin) else {
                self?.onError?(
                    "WebView dropped a page message larger than the bridge carries (1 MiB with its origin)",
                    PamWebBridge.errorMessageDropped
                )
                return
            }
            self?.onProtocolEvent?(WebViewWire.webViewMessage, payload)
        }
        navigationDelegate = self
        // No link previews (long press) and no back/forward swipes inside the page.
        allowsLinkPreview = false
        allowsBackForwardNavigationGestures = false
        scrollView.contentInsetAdjustmentBehavior = .never
        configuration.userContentController.add(WeakWebMessageHandler(self), name: PamWebBridge.handlerName)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func setSource(_ value: String) {
        guard value != source else { return }
        source = value
        pageLoaded = false
        guard !value.isEmpty else {
            cancelLoadTimeout()
            stopLoading()
            return
        }
        scheduleLoadTimeout()
        if value.trimmingCharacters(in: .whitespacesAndNewlines).hasPrefix("<") {
            loadHTMLString(value, baseURL: nil)
        } else if let url = URL(string: value) {
            load(URLRequest(url: url))
        }
    }

    func setJavaScriptEnabled(_ value: Bool) {
        javaScriptEnabled = value
        configuration.defaultWebpagePreferences.allowsContentJavaScript = value
    }

    func setDomStorageEnabled(_: Bool) {}
    func setUserAgent(_ value: String) { customUserAgent = value.isEmpty ? nil : value }

    func setInjectedJavaScript(_ value: String) {
        // The host's answers go only to a page it allows.
        let runNow = javaScriptEnabled
            && PamWebBridge.runsOnChange(previous: injectedJavaScript, next: value, pageLoaded: pageLoaded)
            && url.map(allows) == true
        injectedJavaScript = value
        if runNow { evaluateJavaScript(value) }
    }

    func setAllowsInlineMedia(_ value: Bool) { configuration.allowsInlineMediaPlayback = value }

    /// false: the page never scrolls, bounces or zooms with the scroll view (a fixed page such as a game).
    func setScrollEnabled(_ value: Bool) {
        scrollView.isScrollEnabled = value
        scrollView.bounces = value
        scrollView.alwaysBounceVertical = false
        scrollView.alwaysBounceHorizontal = false
        scrollView.pinchGestureRecognizer?.isEnabled = value
    }

    func setAllowedHosts(_ value: String) {
        allowedHosts = Set(
            value.split(separator: "\n")
                .map { $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() }
                .filter { !$0.isEmpty }
        )
        if let current = url, !allows(current) {
            cancelLoadTimeout()
            stopLoading()
            onError?("WebView navigation was blocked by the allowed-host policy", PamWebBridge.errorBlocked)
        }
    }

    func webView(
        _ webView: WKWebView,
        decidePolicyFor navigationAction: WKNavigationAction,
        decisionHandler: @escaping (WKNavigationActionPolicy) -> Void
    ) {
        guard navigationAction.targetFrame?.isMainFrame != false,
              let target = navigationAction.request.url else {
            decisionHandler(.allow)
            return
        }
        if allows(target) {
            decisionHandler(.allow)
            return
        }
        decisionHandler(.cancel)
        if PamWebBridge.blockedNavigationFails(pageLoaded: pageLoaded) {
            cancelLoadTimeout()
            onError?("WebView blocked navigation to \(target.host ?? "unknown host")", PamWebBridge.errorBlocked)
        }
    }

    /// iOS killed the WebContent process (memory pressure while a game is open
    /// or in the background, or a crash): the page is blank and nothing
    /// reloads it. The page owner remounts it (new key) or shows a failure.
    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        cancelLoadTimeout()
        pageLoaded = false
        onError?("WebView content process terminated", PamWebBridge.errorProcessGone)
    }

    private func allows(_ url: URL) -> Bool {
        if allowedHosts.isEmpty || url.scheme == "about" || url.scheme == "data" {
            return true
        }
        guard let host = url.host?.lowercased() else { return false }
        return allowedHosts.contains(host)
    }

    private func scheduleLoadTimeout() {
        cancelLoadTimeout()
        let timeout = DispatchWorkItem { [weak self] in
            self?.stopLoading()
            self?.onError?("WebView navigation timed out after 30 seconds", PamWebBridge.errorTimeout)
        }
        loadTimeout = timeout
        DispatchQueue.main.asyncAfter(deadline: .now() + 30, execute: timeout)
    }

    private func cancelLoadTimeout() {
        loadTimeout?.cancel()
        loadTimeout = nil
    }

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        pageLoaded = false
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        cancelLoadTimeout()
        pageLoaded = true
        if javaScriptEnabled && !injectedJavaScript.isEmpty && url.map(allows) == true {
            evaluateJavaScript(injectedJavaScript)
        }
        onLoad?()
    }

    func webView(
        _ webView: WKWebView,
        didFailProvisionalNavigation navigation: WKNavigation!,
        withError error: Error
    ) {
        cancelLoadTimeout()
        onError?(error.localizedDescription, PamWebBridge.errorLoad)
    }

    func userContentController(
        _ userContentController: WKUserContentController,
        didReceive message: WKScriptMessage
    ) {
        guard message.frameInfo.isMainFrame else { return }
        let source = message.frameInfo.securityOrigin
        let origin = PamWebBridge.origin(scheme: source.`protocol`, host: source.host, port: source.port)
        guard PamWebBridge.allowsOrigin(origin, allowedHosts: allowedHosts) else { return }
        onMessage?(String(describing: message.body), origin)
    }
}

private final class WeakWebMessageHandler: NSObject, WKScriptMessageHandler {
    private weak var target: WKScriptMessageHandler?
    init(_ target: WKScriptMessageHandler) { self.target = target }
    func userContentController(
        _ userContentController: WKUserContentController,
        didReceive message: WKScriptMessage
    ) {
        target?.userContentController(userContentController, didReceive: message)
    }
}

/// Video surface without player chrome: a bare `AVPlayerLayer`. The
/// heavier `AVPlayerViewController` (and its gesture recognizers) exists only
/// while `controls=true`, like Android's MediaController.

private extension WireValue {
    var webText: String? { if case let .text(value) = self { return value }; return nil }
    var webFlag: Bool? { if case let .flag(value) = self { return value }; return nil }
}
