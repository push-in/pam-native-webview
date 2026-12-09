import PamNative
import XCTest
@testable import PamNativeWebView

final class PamWebBridgeTests: XCTestCase {
    func testDocumentStartScriptDefinesBothChannels() {
        XCTAssertTrue(PamWebBridge.documentStartScript.contains("window.PamNative.postMessage"))
        XCTAssertTrue(PamWebBridge.documentStartScript.contains("window.ReactNativeWebView"))
        XCTAssertTrue(PamWebBridge.documentStartScript.contains("messageHandlers.pam"))
    }

    func testAMessageIsOneWirePayloadWithItsOrigin() throws {
        let payload = try XCTUnwrap(PamWebBridge.messagePayload("{}", origin: "https://trusted.example"))
        XCTAssertEqual(
            try WireMap.decode(payload),
            ["message": .text("{}"), "url": .text("https://trusted.example")]
        )
    }

    /// The limit counts UTF-8 bytes of the whole payload, as the core's WireMap does.
    func testAMessageLargerThanOnePayloadIsDropped() {
        let origin = "https://trusted.example"
        // Map count (2), then per key: key length (2), key, type (1), value length (4).
        let overhead = 2 + (2 + 7 + 1 + 4) + (2 + 3 + 1 + 4)
        let room = PamWebBridge.maxPayloadBytes - overhead - origin.utf8.count
        XCTAssertEqual(
            PamWebBridge.messagePayload(String(repeating: "a", count: room), origin: origin)?.count,
            PamWebBridge.maxPayloadBytes
        )
        XCTAssertNil(PamWebBridge.messagePayload(String(repeating: "a", count: room + 1), origin: origin))
        XCTAssertNil(PamWebBridge.messagePayload(String(repeating: "é", count: room / 2 + 1), origin: origin))
        XCTAssertNil(PamWebBridge.messagePayload(String(repeating: "A", count: 1_048_576), origin: origin))
    }

    func testThePageOriginKeepsOnlySchemeHostAndAPortThatIsNotTheDefault() {
        XCTAssertEqual(PamWebBridge.origin(scheme: "https", host: "Trusted.Example", port: 0), "https://trusted.example")
        XCTAssertEqual(PamWebBridge.origin(scheme: "https", host: "trusted.example", port: 443), "https://trusted.example")
        XCTAssertEqual(PamWebBridge.origin(scheme: "http", host: "10.0.2.2", port: 8000), "http://10.0.2.2:8000")
        XCTAssertEqual(PamWebBridge.origin(scheme: "about", host: "", port: 0), PamWebBridge.opaqueOrigin)
        XCTAssertEqual(PamWebBridge.origin(scheme: "file", host: "", port: 0), PamWebBridge.opaqueOrigin)
    }

    func testOnlyAllowedHostsPostOnAnyPortAndInlinePagesStayAllowed() {
        let hosts: Set<String> = ["trusted.example"]
        XCTAssertTrue(PamWebBridge.allowsOrigin("https://trusted.example", allowedHosts: hosts))
        XCTAssertTrue(PamWebBridge.allowsOrigin("http://trusted.example:8000", allowedHosts: hosts))
        XCTAssertFalse(PamWebBridge.allowsOrigin("https://evil.example", allowedHosts: hosts))
        XCTAssertTrue(PamWebBridge.allowsOrigin(PamWebBridge.opaqueOrigin, allowedHosts: hosts))
        XCTAssertTrue(PamWebBridge.allowsOrigin("https://evil.example", allowedHosts: []))
    }

    func testChangedScriptRunsOnlyOnLoadedPage() {
        XCTAssertTrue(PamWebBridge.runsOnChange(previous: "a", next: "b", pageLoaded: true))
        XCTAssertFalse(PamWebBridge.runsOnChange(previous: "a", next: "a", pageLoaded: true))
        XCTAssertFalse(PamWebBridge.runsOnChange(previous: "a", next: "", pageLoaded: true))
        XCTAssertFalse(PamWebBridge.runsOnChange(previous: "a", next: "b", pageLoaded: false))
    }

    func testHardenedFixedWebView() {
        let webView = PamWebView()
        XCTAssertFalse(webView.allowsLinkPreview)
        XCTAssertFalse(webView.allowsBackForwardNavigationGestures)
        XCTAssertEqual(webView.configuration.dataDetectorTypes, [])
        webView.setScrollEnabled(false)
        XCTAssertFalse(webView.scrollView.isScrollEnabled)
        XCTAssertFalse(webView.scrollView.bounces)
        webView.setScrollEnabled(true)
        XCTAssertTrue(webView.scrollView.bounces)
    }

    func testBlockedNavigationOnlyFailsALoadThatNeverShowedAPage() {
        XCTAssertTrue(PamWebBridge.blockedNavigationFails(pageLoaded: false))
        XCTAssertFalse(PamWebBridge.blockedNavigationFails(pageLoaded: true))
    }

    func testContentProcessTerminationReportsProcessGone() {
        let webView = PamWebView()
        var errors: [(String, String)] = []
        webView.onError = { message, code in errors.append((message, code)) }
        webView.webViewWebContentProcessDidTerminate(webView)
        XCTAssertEqual(errors.map(\.1), [PamWebBridge.errorProcessGone])
    }
}
