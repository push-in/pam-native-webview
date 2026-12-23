<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset=".github/assets/banner-dark.svg">
  <img src=".github/assets/banner-light.svg" width="880" alt="pam-native-webview: Optional hardened native WebView for PAM Native, with host allowlists and page messages.">
</picture>

**Optional hardened native WebView for PAM Native.**<br>
Extracted from the PAM Native 1.46 core: WKWebView on iOS and Android WebView behind one PHP element, with host allowlists, injected scripts and page-to-PHP messages.

[![Packagist](https://img.shields.io/packagist/v/pushinbr/pam-native-webview?label=packagist&color=f53003)](https://packagist.org/packages/pushinbr/pam-native-webview)
[![Latest release](https://img.shields.io/github/v/release/push-in/pam-native-webview?label=release&color=e3a008)](https://github.com/push-in/pam-native-webview/releases/latest)
![PHP 8.5](https://img.shields.io/badge/php-8.5-777bb4)
[![License](https://img.shields.io/github/license/push-in/pam-native-webview?color=1f6feb)](LICENSE)

[Install](#install) · [Quick example](#quick-example) · [Platforms](#platform-support) · [API](#api) · [Docs](#docs) · [Issues](https://github.com/push-in/pam-native-webview/issues)

</div>

<a id="install"></a>
## <picture><img src=".github/assets/icons/terminal.svg" width="22" height="22" alt=""></picture> Install

Inside a PAM Native project (PAM Native 1.53.1 or later):

```sh
pam composer require pushinbr/pam-native-webview
pam doctor --fix
```

`pam composer` runs Composer on PAM's verified PHP runtime. Rebuild the native host after adding the package.

New to PAM? Create a project with `pam init my-app --template native` (see the [PAM Native overview](https://pamphp.com/native/overview/)).

<a id="quick-example"></a>
## <picture><img src=".github/assets/icons/code.svg" width="22" height="22" alt=""></picture> Quick example

```php
use Pam\Native\WebView\WebView;
use Pam\Native\WebView\WebViewErrorCode;

$view = WebView::make('https://example.com/app')
    ->allowedHosts(['example.com', 'cdn.example.com'])
    ->onMessage(function (string $message, string $origin): void {
        // Posted by the main frame with window.PamNative.postMessage(text).
        if ($origin !== 'https://example.com') {
            return;
        }
    })
    ->onError(function (string $message, WebViewErrorCode $code): void {
        // ProcessGone: remount the view (new key) or show a failure.
    });
```

`WebView::make()` accepts an `https`, `http` or `file` URL or an inline HTML string (up to 1 MiB). JavaScript, DOM storage and inline media are on by default; turn them off with `javaScriptEnabled(false)`, `domStorageEnabled(false)` and `allowsInlineMedia(false)`. Pages written for react-native-webview can keep calling `window.ReactNativeWebView.postMessage(text)`. The host answers a page by changing `injectedJavaScript()`: a page that already loaded runs each new script once. See [Page messages](#page-messages) for who can post and what the second argument holds.

<a id="platform-support"></a>
## <picture><img src=".github/assets/icons/grid.svg" width="22" height="22" alt=""></picture> Platform support

| Platform | Support | Notes |
| --- | --- | --- |
| Android | API 24+ | Platform WebView; no permissions declared |
| iOS | 15.0+ | WebKit, UIKit; Swift compilation and device QA still pending |
| PAM Native | 1.53.1 to < 2.0.0 | From `pam-native.plugin.json`; PHP 8.5+ |

<a id="api"></a>
## <picture><img src=".github/assets/icons/browser.svg" width="22" height="22" alt=""></picture> API

| Method | Effect |
| --- | --- |
| `make(string $source)` | URL (`https`, `http`, `file`) or inline HTML, 1 byte to 1 MiB |
| `javaScriptEnabled(bool)`, `domStorageEnabled(bool)`, `allowsInlineMedia(bool)` | Default `true` |
| `userAgent(?string)` | Custom user agent; `null` restores the default |
| `injectedJavaScript(string)` | Script run on every load (at most 1 MiB) |
| `allowedHosts(list<string>)` | Navigation host allowlist (see [Errors](#errors)) |
| `scrollEnabled(bool)`, `overScrollMode(ScrollOverScrollMode)` | `scrollEnabled(false)` stops scrolling, bounce and over-scroll (full-screen pages such as games) |
| `onLoad(Closure)`, `onError(Closure(string $message, WebViewErrorCode $code))`, `onMessage(Closure(string $message, string $origin))` | Native events; one-argument `onError` and `onMessage` handlers keep working |

<a id="page-messages"></a>
### Page messages

- **Only the main frame posts.** Iframes (embeds, ads, widgets, of any origin) never reach `onMessage`.
- **The second argument is the origin of the page that posted the message:** `https://example.com`, with the port when it is not the default one (`http://10.0.2.2:8000`), or `null` for inline HTML. Compare it with the origin you expect before acting on the message, and treat the text as untrusted input.
- **With `allowedHosts()` set, only pages of those hosts post** (any port, as for navigation). Inline HTML keeps posting.
- **`injectedJavaScript()` runs only on a page that `allowedHosts()` covers.** That script is how the host answers.
- **A message larger than 1 MiB of UTF-8 (with its origin) is dropped.** The page keeps working, and `onError` receives `MessageDropped`.
- **Android:** the channel uses the WebView's web message listener (`androidx.webkit`), which tells the main frame apart and reports the real origin. An Android System WebView too old for it has no `window.ReactNativeWebView`, and the plugin says so once through `onError` (`MessageDropped`). Up to 0.2.0, any frame could post on Android, and the second argument was the URL of the main frame, whichever frame posted.

<a id="errors"></a>
### Errors

`onError` reports main-frame failures with a `WebViewErrorCode`:

| Code | When | Native |
| --- | --- | --- |
| `Load` | The main-frame load failed (no connection, DNS, TLS) | Android `onReceivedError`, iOS `didFailProvisionalNavigation` |
| `Timeout` | The first page did not finish within 30 seconds | Both |
| `Blocked` | The page being loaded, or a redirect while it loads, is outside `allowedHosts`, or `allowedHosts` changed to exclude the current page | Both |
| `ProcessGone` | The web content process died | Android `onRenderProcessGone` (8.0+), iOS `webViewWebContentProcessDidTerminate` |
| `MessageDropped` | A page message larger than 1 MiB of UTF-8 (with its origin) was dropped; or, once per view, this Android System WebView cannot deliver page messages | Both; the old WebView case is Android only |

A link, `target=_blank` or script redirect outside `allowedHosts` on a page that already finished loading is only cancelled: the page stays and `onError` is not called (react-native-webview `onShouldStartLoadWithRequest` returning `false`). Open such links yourself if needed.

`ProcessGone`: on Android the renderer crashed or the system killed it (memory pressure while the page is open or in the background). Android would otherwise kill the whole app; the plugin keeps the app running, hides that WebView and destroys it once it leaves the screen, since a WebView whose renderer died can never be used again. On iOS the WebContent process was terminated and the page is blank. On both, remount the web view with a new key to load again, or show a failure. Native sides older than 0.2.0 send no code, which reads as `Load`.

<a id="evaluated-packages"></a>
## Evaluated packages

Checked on Google's Maven repository and OSV on 2026-12-09.

| Package | License | Latest | Decision |
| --- | --- | --- | --- |
| [`androidx.webkit:webkit`](https://developer.android.com/jetpack/androidx/releases/webkit) | Apache-2.0 | 1.18.0 (2026-10-21); 1.19.0-alpha03 (2026-12-02) | Used on Android for the page channel. `WebViewCompat.addWebMessageListener` reports the main frame and the real origin of each message, which `addJavascriptInterface` cannot. It is Google's AndroidX library and the official API for this. minSdk 24, as this plugin; it depends only on AndroidX `core` 1.1.0, `annotation` 1.8.1, `annotation-experimental` 1.3.0 and `jspecify` 1.0.0. No advisories in OSV. |

<a id="core-extraction"></a>
## <picture><img src=".github/assets/icons/layers.svg" width="22" height="22" alt=""></picture> Core extraction (1.46)

This capability moved out of the PAM Native core in 1.46. The core keeps deprecated PHP aliases through 1.46; they are removed in 1.47. Native wire contracts are retained, so existing pages keep working; migrate imports to `Pam\Native\WebView\WebView`.

<a id="docs"></a>
## <picture><img src=".github/assets/icons/book.svg" width="22" height="22" alt=""></picture> Docs

- [Changelog](CHANGELOG.md)
- [Extraction report (Portuguese)](RELATORIO.md)
- [PAM Native overview](https://pamphp.com/native/overview/)
- [Report an issue](https://github.com/push-in/pam-native-webview/issues)

<a id="pam-ecosystem"></a>
## <picture><img src=".github/assets/icons/plug.svg" width="22" height="22" alt=""></picture> Part of the PAM ecosystem

<p align="center"><picture>
  <source media="(prefers-color-scheme: dark)" srcset=".github/assets/pam-wordmark-dark.svg">
  <img src=".github/assets/pam-wordmark-light.svg" height="56" alt="PAM">
</picture></p>

PAM runs PHP natively on servers, desktops and phones. This repository is one piece of it.

| [**PAM**](https://github.com/push-in/pam) | [**PAM Desktop**](https://github.com/push-in/pam-desktop) | [**PAM Native**](https://github.com/push-in/pam-native) | [**Ecosystem**](https://github.com/push-in/pam#ecosystem) |
| --- | --- | --- | --- |
| the runtime and CLI | native desktop apps in PHP | native Android and iOS apps in PHP | every official package and plugin |

<sub>Docs: [pamphp.com](https://pamphp.com/introduction/) · [Issues](https://github.com/push-in/pam-native-webview/issues)</sub>

<p align="center"><sub><a href="LICENSE">Apache License 2.0</a> · Made in Brazil by Pushin</sub></p>
