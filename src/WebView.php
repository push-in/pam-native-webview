<?php

declare(strict_types=1);

namespace Pam\Native\WebView;

use Closure;
use InvalidArgumentException;
use Pam\Native\Element;
use Pam\Native\EventKind;
use Pam\Native\Internal\Wire;
use Pam\Native\NodeKind;
use Pam\Native\PropKey;
use Pam\Native\ScrollOverScrollMode;

use function in_array;
use function is_string;
use function strlen;

final class WebView extends Element
{
    public static function make(string $source): self
    {
        self::validateSource($source);

        return (new self(NodeKind::WebView))
            ->withProperty(PropKey::WebViewSource, $source)
            ->withProperty(PropKey::WebViewJavaScriptEnabled, true)
            ->withProperty(PropKey::WebViewDomStorageEnabled, true)
            ->withProperty(PropKey::WebViewAllowsInlineMedia, true);
    }

    public function javaScriptEnabled(bool $enabled = true): self
    {
        return $this->withProperty(PropKey::WebViewJavaScriptEnabled, $enabled);
    }

    public function domStorageEnabled(bool $enabled = true): self
    {
        return $this->withProperty(PropKey::WebViewDomStorageEnabled, $enabled);
    }

    public function userAgent(?string $userAgent): self
    {
        return $this->withProperty(PropKey::WebViewUserAgent, $userAgent ?? '');
    }

    public function injectedJavaScript(string $script): self
    {
        if (strlen($script) > 1_048_576) {
            throw new InvalidArgumentException('Injected JavaScript exceeds one MiB.');
        }
        return $this->withProperty(PropKey::WebViewInjectedJavaScript, $script);
    }

    public function allowsInlineMedia(bool $allows = true): self
    {
        return $this->withProperty(PropKey::WebViewAllowsInlineMedia, $allows);
    }

    /** @param list<string> $hosts */
    public function allowedHosts(array $hosts): self
    {
        $normalized = [];
        foreach ($hosts as $host) {
            if (!is_string($host) || preg_match('/^[a-z0-9.-]{1,253}$/i', $host) !== 1) {
                throw new InvalidArgumentException('WebView allowed hosts must be valid host names.');
            }
            $normalized[] = strtolower($host);
        }
        return $this->withProperty(
            PropKey::WebViewAllowedHosts,
            implode("\n", array_values(array_unique($normalized))),
        );
    }

    /**
     * false: the page itself never scrolls, bounces or over-scrolls (iOS
     * scroll view and bounce off, Android over-scroll never). For full-screen
     * pages such as games.
     */
    public function scrollEnabled(bool $enabled = true): self
    {
        return $this->withProperty(PropKey::ScrollEnabled, $enabled);
    }

    public function overScrollMode(ScrollOverScrollMode $mode): self
    {
        return $this->withProperty(PropKey::ScrollOverScrollMode, $mode->value);
    }

    public function onLoad(Closure $handler): self
    {
        return $this->withEvent(EventKind::WebViewLoad, $handler);
    }

    /**
     * Main-frame failures. The second argument says why
     * (`WebViewErrorCode`): a one-argument handler keeps working.
     * `ProcessGone` means the web content process died; the app keeps
     * running and the view must be remounted (new key) to load again.
     *
     * @param Closure(string, WebViewErrorCode): void $handler
     */
    public function onError(Closure $handler): self
    {
        return $this->withEvent(
            EventKind::WebViewError,
            static function (string $payload) use ($handler): mixed {
                $values = Wire::decodeMap($payload);

                return $handler(
                    (string) ($values['message'] ?? ''),
                    WebViewErrorCode::fromWire($values['code'] ?? null),
                );
            },
        );
    }

    /**
     * Messages the page posts with `window.PamNative.postMessage(text)` or,
     * for pages written for react-native-webview,
     * `window.ReactNativeWebView.postMessage(text)` (present from document
     * start).
     *
     * Only the main frame posts, and only from a host of `allowedHosts()`
     * when the list is set: iframes (embeds, ads, widgets) never reach this
     * handler. The second argument is the origin of the page that posted
     * it: `https://example.com`, with the port when it is not the default
     * one (`http://10.0.2.2:8000`), or `null` for inline HTML. Compare it
     * with the origin you expect before acting on the message.
     *
     * A message larger than 1 MiB of UTF-8 (with its origin) is dropped
     * and reported to `onError()` as `WebViewErrorCode::MessageDropped`.
     *
     * The host answers by changing `injectedJavaScript`: a page that already
     * loaded runs each new script once (and every load runs the current one).
     *
     * @param Closure(string, string): void $handler
     */
    public function onMessage(Closure $handler): self
    {
        return $this->withEvent(
            EventKind::WebViewMessage,
            static function (string $payload) use ($handler): mixed {
                $values = Wire::decodeMap($payload);

                return $handler((string) ($values['message'] ?? ''), (string) ($values['url'] ?? ''));
            },
        );
    }

    private static function validateSource(string $source): void
    {
        if ($source === '' || strlen($source) > 1_048_576) {
            throw new InvalidArgumentException('WebView source must contain between 1 and 1048576 bytes.');
        }
        if (!str_starts_with(ltrim($source), '<')) {
            $scheme = strtolower((string) parse_url($source, PHP_URL_SCHEME));
            if (!in_array($scheme, ['https', 'http', 'file'], true)) {
                throw new InvalidArgumentException('WebView URL must use https, http or file.');
            }
        }
    }
}
