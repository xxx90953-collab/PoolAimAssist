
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
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlin.math.max
import kotlin.math.min

class OverlayService : Service() {

    companion object {
        private const val TAG = "PoolAimAssist"
        private const val CHANNEL_ID = "pool_aim_assist"
        private const val NOTIFICATION_ID = 1001
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var overlay: AimOverlayView? = null
    private var windowManager: WindowManager? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private var screenWidth = 0
    private var screenHeight = 0
    private var lastBallX = Float.NaN
    private var lastBallY = Float.NaN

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

            if (resultCode != Activity.RESULT_OK || data == null) {
                stopSelf()
                return START_NOT_STICKY
            }

            if (!Settings.canDrawOverlays(this)) {
                stopSelf()
                return START_NOT_STICKY
            }

            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            (getSystemService(WINDOW_SERVICE) as WindowManager)
                .defaultDisplay.getRealMetrics(metrics)

            screenWidth = metrics.widthPixels
            screenHeight = metrics.heightPixels

            captureThread = HandlerThread("PoolAimCapture").also {
                it.start()
            }
            captureHandler = Handler(captureThread!!.looper)

            val manager = getSystemService(
                Context.MEDIA_PROJECTION_SERVICE
            ) as MediaProjectionManager

            projection = manager.getMediaProjection(resultCode, data)

            val activeProjection = projection ?: run {
                stopSelf()
                return START_NOT_STICKY
            }

            activeProjection.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        Log.i(TAG, "Screen capture stopped")
                        stopSelf()
                    }
                },
                captureHandler
            )

            imageReader = ImageReader.newInstance(
                screenWidth,
                screenHeight,
                PixelFormat.RGBA_8888,
                2
            )

            imageReader?.setOnImageAvailableListener(
                { reader ->
                    var image: Image? = null
                    try {
                        image = reader.acquireLatestImage()
                        if (image != null) {
                            val point = findWhiteBallCandidate(image)
                            if (point != null) {
                                lastBallX = point.first
                                lastBallY = point.second
                                overlay?.postInvalidate()
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Frame analysis failed", e)
                    } finally {
                        image?.close()
                    }
                },
                captureHandler
            )

            virtualDisplay = activeProjection.createVirtualDisplay(
                "PoolAimAssistCapture",
                screenWidth,
                screenHeight,
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader!!.surface,
                null,
                captureHandler
            )

            showOverlay()
            Log.i(TAG, "Screen capture started")

        } catch (e: Exception) {
            Log.e(TAG, "Service startup failed", e)
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun findWhiteBallCandidate(
        image: Image
    ): Pair<Float, Float>? {

        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        val width = image.width
        val height = image.height

        val left = (width * 0.08f).toInt()
        val right = (width * 0.92f).toInt()
        val top = (height * 0.16f).toInt()
        val bottom = (height * 0.88f).toInt()

        val tileSize = 48
        val columns = max(
            1,
            (right - left + tileSize - 1) / tileSize
        )
        val rows = max(
            1,
            (bottom - top + tileSize - 1) / tileSize
        )

        val counts = IntArray(columns * rows)
        val sumX = LongArray(columns * rows)
        val sumY = LongArray(columns * rows)

        var y = top
        while (y < bottom) {
            var x = left
            while (x < right) {
                val index = y * rowStride + x * pixelStride

                if (index >= 0 && index + 2 < buffer.limit()) {
                    val r = buffer.get(index).toInt() and 0xff
                    val g = buffer.get(index + 1).toInt() and 0xff
                    val b = buffer.get(index + 2).toInt() and 0xff

                    val brightest = max(r, max(g, b))
                    val darkest = min(r, min(g, b))

                    if (darkest >= 205 &&
                        brightest - darkest <= 38
                    ) {
                        val col = (x - left) / tileSize
                        val row = (y - top) / tileSize
                        val cell = row * columns + col

                        counts[cell]++
                        sumX[cell] += x.toLong()
                        sumY[cell] += y.toLong()
                    }
                }

                x += 2
            }
            y += 2
        }

        var best = -1
        var bestCount = 0

        for (i in counts.indices) {
            if (counts[i] > bestCount) {
                bestCount = counts[i]
                best = i
            }
        }

        if (best < 0 || bestCount < 12) return null

        return Pair(
            sumX[best].toFloat() / bestCount,
            sumY[best].toFloat() / bestCount
        )
    }

    private fun createNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Pool Aim Assist",
                NotificationManager.IMPORTANCE_LOW
            )

            getSystemService(
                NotificationManager::class.java
            ).createNotificationChannel(channel)
        }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notification = builder
            .setContentTitle("Pool Aim Assist")
            .setContentText("Analyzing the game screen")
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
        windowManager = getSystemService(
            WINDOW_SERVICE
        ) as WindowManager

        val view = AimOverlayView(this) {
            Pair(lastBallX, lastBallY)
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

        windowManager?.addView(view, params)
        overlay = view
    }

    override fun onDestroy() {
        try {
            imageReader?.setOnImageAvailableListener(null, null)
            virtualDisplay?.release()
            imageReader?.close()
            overlay?.let {
                windowManager?.removeView(it)
            }
            projection?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "Cleanup failed", e)
        }

        virtualDisplay = null
        imageReader = null
        overlay = null
        windowManager = null
        projection = null

        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null

        super.onDestroy()
    }

    private class AimOverlayView(
        context: Context,
        private val ballPosition: () -> Pair<Float, Float>
    ) : View(context) {

        private val markerPaint = Paint(
            Paint.ANTI_ALIAS_FLAG
        ).apply {
            color = Color.CYAN
            style = Paint.Style.STROKE
            strokeWidth = 5f
        }

        private val textPaint = Paint(
            Paint.ANTI_ALIAS_FLAG
        ).apply {
            color = Color.CYAN
            textSize = 32f
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)

            val (x, y) = ballPosition()

            if (x.isFinite() && y.isFinite()) {
                canvas.drawCircle(x, y, 25f, markerPaint)
                canvas.drawLine(
                    x - 34f, y, x + 34f, y, markerPaint
                )
                canvas.drawLine(
                    x, y - 34f, x, y + 34f, markerPaint
                )
                canvas.drawText(
                    "Ball candidate", 24f, 52f, textPaint
                )
            } else {
                canvas.drawText(
                    "Searching for cue ball...",
                    24f,
                    52f,
                    textPaint
                )
            }
        }
    }
}
