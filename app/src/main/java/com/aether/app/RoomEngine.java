package com.aether.app;

import android.annotation.SuppressLint;
import android.net.Uri;
import android.webkit.CookieManager;
import android.webkit.WebMessage;
import android.webkit.WebMessagePort;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/** Only APK assets can supply executable content. The gateway handles JSON requests only. */
final class RoomEngine extends WebViewClient {
    private static final String HOST = "payam-room.azerish25.chatgpt.site";
    private static final Uri ORIGIN = Uri.parse("https://" + HOST);
    private static final String HOME = ORIGIN + "/app/index.html";
    private static final String CSP = "default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; " +
            "style-src 'self' 'unsafe-inline'; img-src 'self' blob: data:; media-src 'self' blob:; " +
            "connect-src 'self'; object-src 'none'; frame-src 'none'; base-uri 'none'; form-action 'none'";
    private final Consumer<String> event;
    private WebMessagePort receiver;

    RoomEngine(Consumer<String> event) {
        this.event = event;
    }

    // The offline media engine needs JS and WebAssembly. There is no Java interface exposed to JS.
    @SuppressLint("SetJavaScriptEnabled")
    void start(WebView page) {
        page.setWebViewClient(this);
        WebSettings settings = page.getSettings();
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        CookieManager.getInstance().setAcceptThirdPartyCookies(page, false);
        settings.setJavaScriptEnabled(true);
        page.loadUrl(HOME);
    }

    static boolean isHome(WebView page) {
        return page != null && HOME.equals(page.getUrl());
    }

    static boolean trusted(Uri uri) {
        return "https".equals(uri.getScheme()) && HOST.equals(uri.getHost()) && uri.getPort() == -1 && uri.getUserInfo() == null;
    }

    private static WebResourceResponse blocked() {
        return new WebResourceResponse("text/plain", "utf-8", 403, "Denied", Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
    }

    @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
        // The sole navigation is start() above. Block all links, intent schemes and redirects.
        return true;
    }

    @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
        Uri url = request.getUrl();
        if (!trusted(url)) return blocked();
        if (!request.isForMainFrame() && "POST".equals(request.getMethod()) && (ORIGIN + "/r").equals(url.toString())) {
            return null;
        }
        if (!"GET".equals(request.getMethod()) || url.getQuery() != null || url.getFragment() != null) return blocked();
        String path = url.getEncodedPath();
        if (path == null || request.isForMainFrame() != HOME.equals(url.toString())) return blocked();
        String mime;
        switch (path) {
            case "/app/index.html": mime = "text/html"; break;
            case "/app/room.css": mime = "text/css"; break;
            case "/app/room.js":
            case "/app/calls.js":
            case "/app/opusscript_native_wasm.js": mime = "application/javascript"; break;
            case "/app/opusscript_native_wasm.wasm": mime = "application/wasm"; break;
            default: return blocked();
        }
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-store");
        headers.put("X-Content-Type-Options", "nosniff");
        headers.put("Content-Security-Policy", CSP);
        try {
            return new WebResourceResponse(mime, path.endsWith(".wasm") ? null : "utf-8", 200, "OK", headers,
                    view.getContext().getAssets().open("room/" + path.substring(5)));
        } catch (IOException missing) {
            return blocked();
        }
    }

    @Override public void onPageFinished(WebView view, String url) {
        if (!HOME.equals(url) || !isHome(view) || receiver != null) return;
        WebMessagePort[] channel = view.createWebMessageChannel();
        receiver = channel[0];
        receiver.setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
            @Override public void onMessage(WebMessagePort source, WebMessage message) {
                if (channel[0] == receiver && isHome(view) && message.getData() != null) event.accept(message.getData());
            }
        });
        view.postWebMessage(new WebMessage("room-ui", new WebMessagePort[] {channel[1]}), ORIGIN);
    }

    void close() {
        if (receiver != null) receiver.close();
        receiver = null;
    }
}
