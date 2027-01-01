package com.aether.app;

import android.app.*;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.*;

/** Keep the process and audio path alive while the display is off. */
public final class RoomCallService extends Service {
    private PowerManager.WakeLock lock;
    @Override public IBinder onBind(Intent i) {return null;}
    @Override public int onStartCommand(Intent intent,int flags,int startId) {
        boolean video=intent!=null && intent.getBooleanExtra("video",false);
        NotificationManager manager=getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("room_call","تماس",NotificationManager.IMPORTANCE_LOW));
        Intent open=new Intent(this, RoomActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP|Intent.FLAG_ACTIVITY_CLEAR_TOP);
        Notification n=new Notification.Builder(this,"room_call")
            .setContentTitle("تماس در جریان است").setContentText("برای بازگشت به تماس لمس کنید")
            .setCategory(Notification.CATEGORY_CALL).setSmallIcon(android.R.drawable.sym_call_outgoing)
            .setOngoing(true).setContentIntent(PendingIntent.getActivity(this,0,open,PendingIntent.FLAG_IMMUTABLE)).build();
        try {
            if(Build.VERSION.SDK_INT>=30) startForeground(341,n,ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE|
                    (video?ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA:0));
            else startForeground(341,n);
            if(lock==null) {
                lock=getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"aether:room");
                lock.acquire(6*60*60*1000L);
            }
        } catch (RuntimeException denied) {stopSelf();}
        return START_NOT_STICKY;
    }
    @Override public void onDestroy(){if(lock!=null && lock.isHeld())lock.release();super.onDestroy();}
}
