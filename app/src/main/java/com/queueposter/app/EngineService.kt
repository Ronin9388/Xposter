package com.queueposter.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.webkit.WebView

/**
 * Keeps "background.js" alive when the screen is off or the app is closed. It owns the hidden engine WebView
 * (shell/engine.html) and pings it every 30 s so timers that Android throttled catch up at once.
 */
class EngineService : Service() {
    companion object {
        @Volatile private var instance: EngineService? = null
        private const val CHANNEL = "engine"
        private const val ACTION_STOP = "com.queueposter.app.STOP"

        fun start(ctx: Context) = ctx.startForegroundService(Intent(ctx, EngineService::class.java))
        fun setWake(on: Boolean) { instance?.wake(on) }
    }

    private val main = Handler(Looper.getMainLooper())
    private var wl: PowerManager.WakeLock? = null
    private var view: WebView? = null
    private val app get() = application as App

    private val ticker = object : Runnable {
        override fun run() {
            app.hub.event(app.hub.engine, "tick", null)
            app.hub.maybeCheckUpdates()
            main.postDelayed(this, 30_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Background engine", NotificationManager.IMPORTANCE_LOW))
        val n = notification()
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) else startForeground(1, n)
        buildEngine()
        main.postDelayed(ticker, 30_000)
    }

    private fun buildEngine() {
        view?.destroy()
        val wv = WebView(applicationContext)
        WebHost.setup(wv, app, onGone = { main.post { buildEngine() } })
        wv.onResume()
        wv.resumeTimers()
        view = wv
        app.hub.attachEngine(wv)
        wv.loadUrl("${U.ORIGIN}/shell/engine.html")
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, EngineService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat).setContentTitle("Queue Poster is running")
            .setContentText("Publishing and pulling on schedule. Tap to open.")
            .setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stat), "Stop", stop).build())
            .build()
    }

    private fun wake(on: Boolean) {
        if (on) {
            val l = wl ?: (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "queueposter:engine").apply { setReferenceCounted(false) }.also { wl = it }
            if (!l.isHeld) l.acquire()
        } else wl?.takeIf { it.isHeld }?.release()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            app.keepAlive = false
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacks(ticker)
        wake(false)
        app.hub.attachEngine(null)
        app.tabs.destroyAll()
        view?.destroy()
        view = null
        instance = null
        super.onDestroy()
    }

    override fun onBind(i: Intent?): IBinder? = null
}
