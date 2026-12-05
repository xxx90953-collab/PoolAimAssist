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

    companion object {
        private const val TAG = "PoolAimAssist"
        private const val CHANNEL_ID = "pool_aim_assist"
        private const val NOTIFICATION_ID = 1001
    }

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
            // تشغيل الإشعار أولاً
            createNotification()

            val resultCode = intent?.getIntExtra(
                "extra_result_code",
                Activity.RESULT_CANCELED
            ) ?: Activity.RESULT_CANCELED

            val data: Intent? =
                if (Build.VERSION.SDK_INT >= 33) {
                    intent?.getParcelableExtra(
                        "extra_result_data",
                        Intent::class.java
                    )
                } else {
                    @Suppress("DEPRECATION")
                    intent?.getParcelableExtra("extra_result_data")
                }

            // التأكد من موافقة المستخدم
            if (resultCode != Activity.RESULT_OK || data == null) {
                Log.e(TAG, "Screen capture permission missing")
                stopSelf()
                return START_NOT_STICKY
            }

            // التأكد من صلاحية الظهور فوق التطبيقات
            if (!Settings.canDrawOverlays(this)) {
                Log.e(TAG, "Overlay permission not granted")
                stopSelf()
                return START_NOT_STICKY
            }

            val manager = getSystemService(
                Context.MEDIA_PROJECTION_SERVICE
            ) as MediaProjectionManager

            projection = manager.getMediaProjection(resultCode, data)

            if (projection == null) {
                Log.e(TAG, "MediaProjection is null")
                stopSelf()
                return START_NOT_STICKY
            }

            projection?.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        Log.e(TAG, "Screen capture stopped")
                        stopSelf()
                    }
                },
                Handler(Looper.getMainLooper())
            )

            showOverlay()

            Log.d(TAG, "Service started successfully")

        } catch (e: Exception) {
            Log.e(TAG, "Service startup failed", e)
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun createNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Pool Aim Assist",
                NotificationManager.IMPORTANCE_LOW
            )

            val notificationManager =
                getSystemService(NotificationManager::class.java)

            notificationManager.createNotificationChannel(channel)
        }

        val builder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }

        val notification = builder
            .setContentTitle("Pool Aim Assist")
            .setContentText("Aim guide is running")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun showOverlay() {
        windowManager =
            getSystemService(WINDOW_SERVICE) as WindowManager

        val guide = object : View(this) {

            private val paint = Paint().apply {
                color = Color.GREEN
                strokeWidth = 6f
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

                canvas.drawCircle(
                    x,
                    y,
                    14f,
                    paint
                )
            }
        }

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
        overlay = guide

        Log.d(TAG, "Green guide displayed")
    }

    override fun onDestroy() {
        try {
            overlay?.let {
                windowManager?.removeView(it)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Overlay removal failed", e)
        }

        overlay = null
        windowManager = null

        projection?.stop()
        projection = null

        Log.d(TAG, "Service stopped")

        super.onDestroy()
    }
}