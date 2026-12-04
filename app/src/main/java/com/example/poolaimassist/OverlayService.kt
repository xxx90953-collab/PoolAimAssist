package com.example.poolaimassist

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager

class OverlayService : Service() {

    private var projection: MediaProjection? = null
    private var overlay: View? = null
    private var windowManager: WindowManager? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        try {
            createNotification()

            val resultCode = intent?.getIntExtra(
                "extra_result_code",
                Activity.RESULT_CANCELED
            ) ?: Activity.RESULT_CANCELED

            val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                intent?.getParcelableExtra(
                    "extra_result_data",
                    Intent::class.java
                )
            } else {
                @Suppress("DEPRECATION")
                intent?.getParcelableExtra("extra_result_data")
            }

            // هذا هو التصحيح المهم:
            // RESULT_OK يعني أن المستخدم وافق.
            if (resultCode != Activity.RESULT_OK || data == null) {
                Log.e("PoolAimAssist", "Screen capture permission missing")
                stopSelf()
                return START_NOT_STICKY
            }

            val manager = getSystemService(
                Context.MEDIA_PROJECTION_SERVICE
            ) as MediaProjectionManager

            projection = manager.getMediaProjection(resultCode, data)

            if (projection == null) {
                Log.e("PoolAimAssist", "MediaProjection is null")
                stopSelf()
                return START_NOT_STICKY
            }

            projection?.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        Log.e("PoolAimAssist", "Projection stopped")
                        stopSelf()
                    }
                },
                Handler(Looper.getMainLooper())
            )

            showOverlay()

        } catch (e: Exception) {
            Log.e("PoolAimAssist", "Startup error", e)
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun createNotification() {
        val channelId = "pool_aim_assist"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Pool Aim Assist",
                NotificationManager.IMPORTANCE_LOW
            )

            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notification = builder
            .setContentTitle("Pool Aim Assist")
            .setContentText("Aim guide is running")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                1,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(1, notification)
        }
    }

    private fun showOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            Log.e("PoolAimAssist", "Overlay permission not granted")
            stopSelf()
            return
        }

        windowManager =
            getSystemService(WINDOW_SERVICE) as WindowManager

        val guide = object : View(this) {

            private val paint = Paint().apply {
                color = Color.GREEN
                strokeWidth = 5f
                style = Paint.Style.STROKE
                isAntiAlias = true
            }

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)

                val x = width / 2f
                val y = height * 0.65f

                canvas.drawLine(
                    x,
                    y,
                    x + 180f,
                    y - 250f,
                    paint
                )

                canvas.drawCircle(x, y, 12f, paint)
            }
        }

        overlay = guide

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )

        params.gravity = Gravity.TOP or Gravity.START

        windowManager?.addView(guide, params)

        Log.d("PoolAimAssist", "Green guide displayed")
    }

    override fun onDestroy() {
        try {
            overlay?.let {
                windowManager?.removeView(it)
            }
        } catch (e: Exception) {
            Log.e("PoolAimAssist", "Overlay removal error", e)
        }

        overlay = null
        windowManager = null

        projection?.stop()
        projection = null

        super.onDestroy()
    }
}
