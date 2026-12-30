package com.tonybenoy.smbdrop.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.tonybenoy.smbdrop.R

/** Keeps the process alive during background video playback so the SMB stream is not killed. */
class PlaybackKeepAliveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("smbdrop_playback", "Video playback", NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(9101, Notification.Builder(this, "smbdrop_playback")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("SMB Drop")
            .setContentText("正在播放视频")
            .setOngoing(true)
            .build())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY
}
