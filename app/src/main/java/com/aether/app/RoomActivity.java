package com.aether.app;

import android.Manifest;
import androidx.activity.ComponentActivity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.webkit.*;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/** The launcher always opens the bundled room UI. Only the room RPC goes over the network. */
public final class RoomActivity extends ComponentActivity {
    private static final String HOST = "payam-room.azerish25.chatgpt.site";
    private static final String HOME = "https://" + HOST + "/app/index.html";
    private WebView page;
    private RoomUi ui;
    private PermissionRequest pending;
    private boolean calling;
    private AudioManager audio;
    private int oldMode;
    private boolean oldSpeaker;
    private static boolean trusted(Uri u) {
        return "https".equals(u.getScheme()) && HOST.equals(u.getHost()) && u.getPort() == -1 && u.getUserInfo() == null;
    }
    private static WebResourceResponse blocked() {
        return new WebResourceResponse("text/plain", "utf-8", 403, "Denied", Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        audio = getSystemService(AudioManager.class);
        page = new WebView(this);
        page.setBackgroundColor(Color.TRANSPARENT);
        page.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        page.setFocusable(false);
        ui = new RoomUi(this, page);
        WebSettings s = page.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setMediaPlaybackRequiresUserGesture(false);
        CookieManager.getInstance().setAcceptThirdPartyCookies(page,false);
        page.setWebViewClient(new WebViewClient() {
            public boolean shouldOverrideUrlLoading(WebView w, WebResourceRequest req) {
                return !HOME.equals(req.getUrl().toString());
            }
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (!trusted(u)) return blocked();
                String p = u.getPath();
                if ("/r".equals(p) && req.getMethod().equals("POST") && !req.isForMainFrame()) return null;
                if (p == null || !p.matches("/app/[A-Za-z0-9_]+[.](html|css|js|wasm)")) return blocked();
                String type = p.endsWith(".js") ? "application/javascript" : p.endsWith(".css") ? "text/css" :
                        p.endsWith(".wasm") ? "application/wasm" : "text/html";
                Map<String,String> headers = new HashMap<>();
                headers.put("Cache-Control","no-store");
                headers.put("Content-Security-Policy","default-src 'self'; script-src 'self' 'wasm-unsafe-eval'; style-src 'self' 'unsafe-inline'; img-src 'self' blob: data:; media-src 'self' blob:; connect-src 'self'; object-src 'none'; frame-src 'none'; base-uri 'none'");
                try {
                    return new WebResourceResponse(type, p.endsWith(".wasm") ? null : "utf-8", 200, "OK", headers, getAssets().open("room/"+p.substring(5)));
                } catch (IOException ex) { return blocked(); }
            }
            @Override public void onPageFinished(WebView view, String url) {
                if (HOME.equals(url)) sendNetworkHint();
            }
        });
        page.setWebChromeClient(new WebChromeClient() {
            @Override public void onPermissionRequest(PermissionRequest req) {
                if (!trusted(req.getOrigin()) || pending!=null || isFinishing() || !HOME.equals(page.getUrl())) {
                    req.deny(); return;
                }
                ArrayList<String> want=new ArrayList<>();
                for(String resource: req.getResources()) {
                    if(resource.equals(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) want.add(Manifest.permission.RECORD_AUDIO);
                    else if(resource.equals(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) want.add(Manifest.permission.CAMERA);
                    else {req.deny();return;}
                }
                want.removeIf(s -> checkSelfPermission(s)==PackageManager.PERMISSION_GRANTED);
                if(want.isEmpty()) {req.grant(req.getResources());return;}
                pending=req;
                requestPermissions(want.toArray(new String[0]),36);
            }
            @Override public void onPermissionRequestCanceled(PermissionRequest req) {
                if(pending==req) pending=null;
            }
        });
        page.addJavascriptInterface(new Bridge(),"Payam");
        page.loadUrl(HOME);
    }
    @Override public void onRequestPermissionsResult(int rc,String[] names,int[] granted) {
        super.onRequestPermissionsResult(rc,names,granted);
        if (rc==36 && pending!=null) {
            PermissionRequest req=pending; pending=null;
            if(granted.length>0 && Arrays.stream(granted).allMatch(i->i==PackageManager.PERMISSION_GRANTED) && HOME.equals(page.getUrl()))
                req.grant(req.getResources());
            else req.deny();
        }
    }
    public final class Bridge {
        @JavascriptInterface public void state(String data) {
            runOnUiThread(() -> {if(!isDestroyed() && ui!=null)ui.update(data);});
        }
        @JavascriptInterface public void notice(String message) {
            runOnUiThread(() -> android.widget.Toast.makeText(RoomActivity.this,message,android.widget.Toast.LENGTH_SHORT).show());
        }
        @JavascriptInterface public void classic() {
            runOnUiThread(() -> {if(!calling) startActivity(new Intent(RoomActivity.this,MainActivity.class));});
        }
        @JavascriptInterface public void call(boolean active, boolean video) {
            runOnUiThread(() -> setCalling(active,video));
        }
        @JavascriptInterface public void speaker(boolean active) {
            runOnUiThread(() -> {if(calling) audio.setSpeakerphoneOn(active);});
        }
        @JavascriptInterface public void background() {runOnUiThread(() -> moveTaskToBack(true));}
    }
    private void setCalling(boolean active, boolean video) {
        if(active==calling || isDestroyed()) return;
        calling=active;
        if(active) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            oldMode=audio.getMode(); oldSpeaker=audio.isSpeakerphoneOn();
            audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
            audio.setSpeakerphoneOn(video);
            try {startForegroundService(new Intent(this,RoomCallService.class).putExtra("video",video));}
            catch (RuntimeException ignored) { /* Visible calls still work when background service access is restricted. */ }
        }else{
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            stopService(new Intent(this,RoomCallService.class));
            audio.setSpeakerphoneOn(oldSpeaker); audio.setMode(oldMode);
        }
    }
    private void sendNetworkHint() {
        if(page!=null) page.evaluateJavascript("window.resumeRoom && window.resumeRoom()",null);
    }
    @Override protected void onResume() {super.onResume(); if(page!=null) {page.onResume();sendNetworkHint();}}
    @Override protected void onPause() {if(!calling && page!=null) page.onPause();super.onPause();}
    public void roomBack() {
        page.evaluateJavascript("window.roomBack ? window.roomBack() : false", value -> {if(!"true".equals(value)) moveTaskToBack(true);});
    }
    @Override protected void onDestroy() {
        if(pending!=null){pending.deny();pending=null;}
        setCalling(false,false);
        if(page!=null){page.removeJavascriptInterface("Payam");page.destroy();page=null;}
        super.onDestroy();
    }
}
