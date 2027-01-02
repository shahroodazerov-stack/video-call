package com.aether.app;

import android.Manifest;
import androidx.activity.ComponentActivity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.AudioManager;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.widget.Toast;
import com.aether.core.common.privacy.MaximumPrivacy;
import org.json.JSONArray;
import org.json.JSONException;
import java.util.ArrayList;
import java.util.Arrays;

/** Launch the numbered room only when the account permits direct connections. */
public final class RoomActivity extends ComponentActivity {
    private RoomEngine engine;
    private WebView page;
    private RoomUi ui;
    private PermissionRequest pending;
    private boolean calling;
    private AudioManager audio;
    private int oldMode;
    private boolean oldSpeaker;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        // WebView and WebRTC can initiate their own connections outside the account's proxy.
        // In maximum privacy mode even creating the WebView is too late to enforce that policy.
        if (MaximumPrivacy.INSTANCE.getOn()) {
            startActivity(new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            finish();
            return;
        }
        engine = new RoomEngine(this::receive);
        audio = getSystemService(AudioManager.class);
        page = new WebView(this);
        page.setBackgroundColor(Color.TRANSPARENT);
        page.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        page.setFocusable(false);
        ui = new RoomUi(this, page);
        page.setWebChromeClient(new WebChromeClient() {
            @Override public void onPermissionRequest(PermissionRequest req) {
                if (!RoomEngine.trusted(req.getOrigin()) || pending!=null || isFinishing() || !RoomEngine.isHome(page)) {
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
        engine.start(page);
    }
    @Override public void onRequestPermissionsResult(int rc,String[] names,int[] granted) {
        super.onRequestPermissionsResult(rc,names,granted);
        if (rc==36 && pending!=null) {
            PermissionRequest req=pending; pending=null;
            if(granted.length>0 && Arrays.stream(granted).allMatch(i->i==PackageManager.PERMISSION_GRANTED) && RoomEngine.isHome(page))
                req.grant(req.getResources());
            else req.deny();
        }
    }
    private void receive(String data) {
        if (isDestroyed() || isFinishing()) return;
        try {
            JSONArray message = new JSONArray(data);
            switch (message.getString(0)) {
                case "state":
                    ui.update(message.getJSONObject(1));
                    break;
                case "notice":
                    Toast.makeText(this, message.getString(1), Toast.LENGTH_SHORT).show();
                    break;
                case "classic":
                    if (!calling) startActivity(new Intent(this, MainActivity.class));
                    break;
                case "call":
                    setCalling(message.getBoolean(1), message.getBoolean(2));
                    break;
                case "speaker":
                    if (calling) audio.setSpeakerphoneOn(message.getBoolean(1));
                    break;
                default:
                    break;
            }
        } catch (JSONException malformed) {
            // Ignore invalid events. Messages may contain private text and must never be logged.
        }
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
        if (engine != null) engine.close();
        if(page!=null){page.destroy();page=null;}
        super.onDestroy();
    }
}
