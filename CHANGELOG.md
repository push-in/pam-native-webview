# Changelog

## Unreleased

### Documentation

- README: the PAM Native row of the requirements table says 1.53.1 to < 2.0.0, the range of
  `pam-native.plugin.json`. It said 1.46.0 to < 2.0.0, so a project on an older core read that the
  plugin was compatible and Composer and `pam` refused it (push-in/pam-team#147).

## 0.3.0 - 2026-12-09

- Security: on Android, a frame other than the main one (an iframe of another site, an ad, an embed) could post page messages, which reached `onMessage` with the main frame's URL. Only the main frame posts now, through `androidx.webkit`'s web message listener; iOS already kept the main frame only.
- Security: a page message larger than one bridge payload no longer crashes the Android app; it is dropped and reported to `onError` (`WebViewErrorCode::MessageDropped`), on both platforms.
- Security: with `allowedHosts()`, only pages of those hosts post, and `injectedJavaScript()` runs only on a page the list covers.
- Changed: the second argument of `onMessage` is the origin of the page that posted the message (`https://example.com`, `http://10.0.2.2:8000`, or `null` for inline HTML), on Android and iOS, instead of a page URL. Migration: compare it with the origin you expect (`$origin === 'https://example.com'`); a check on a URL prefix such as `str_starts_with($url, 'https://example.com/')` no longer matches and drops every message.
- Removed: on Android, a navigation to `pam://message?data=…` no longer posts a page message; the navigation is only cancelled. Android does not say which frame asked for a navigation, so an iframe allowed to navigate the top (an ad or an embed after one tap, or `sandbox="allow-top-navigation"`) posted with the main frame's origin. iOS never had it. Migration: post with `window.PamNative.postMessage(text)` or `window.ReactNativeWebView.postMessage(text)`.
- Security: with `allowedHosts()`, the main frame never navigates to a `data:` URL, whose opaque origin is the one inline HTML posts with.
- Added: `WebViewErrorCode::MessageDropped`.
- Android: depends on `androidx.webkit:webkit` 1.18.0. A WebView without the web message listener has no script channel and says so once through `onError`.

## 0.2.0 - 2026-11-18

- Fixed: Android keeps the app alive when the WebView renderer dies (onRenderProcessGone); iOS reports WebContent termination; both send onError with WebViewErrorCode::ProcessGone.
- Changed: onError receives a WebViewErrorCode (Load, Timeout, Blocked, ProcessGone) as a second argument; navigation outside allowedHosts on a loaded page is only cancelled.

## 0.1.4 - 2026-11-17

- Android 7.0/7.1 support: the plugin declares minSdk 24 and every newer Android API it uses has a version check and fallback. Requires PAM Native 1.53.1 or later.

## 0.1.3 - 2026-11-08

- Every `v*` publication tag is certified by the PAM Native ecosystem gate
  (`push-in/pam` `ecosystem-compatibility.yml`). No code changes.

## 0.1.2 - 2026-10-28

- Android: `WebViewFactory` has a `(Context)` constructor, which the
  generated view registry calls; 0.1.1 failed to build in a real app.

## 0.1.1

- Name the reserved protocol keys/events and ship the moved Swift bridge tests.

## 0.1.0

- Owns the optional native webview capability extracted from the 1.46 core.
- Preserves PHP aliases and native contracts during migration.

