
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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class OverlayService : Service() {

    companion object {
        private const val TAG = "PoolAimAssist"
        private const val CHANNEL_ID = "pool_aim_assist"
        private const val NOTIFICATION_ID = 1001
        private const val SAMPLE_STEP = 3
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

    @Volatile
    private var lastBallX = Float.NaN

    @Volatile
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

            captureThread = HandlerThread(
                "PoolAimCapture"
            ).also {
                it.start()
            }

            captureHandler = Handler(captureThread!!.looper)

            val manager = getSystemService(
                Context.MEDIA_PROJECTION_SERVICE
            ) as MediaProjectionManager

            projection = manager.getMediaProjection(
                resultCode,
                data
            )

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
                            }

                            overlay?.postInvalidate()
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

        val gridWidth =
            (right - left + SAMPLE_STEP - 1) / SAMPLE_STEP

        val gridHeight =
            (bottom - top + SAMPLE_STEP - 1) / SAMPLE_STEP

        if (gridWidth <= 0 || gridHeight <= 0) return null

        val total = gridWidth * gridHeight

        val white = BooleanArray(total)
        val visited = BooleanArray(total)

        for (gy in 0 until gridHeight) {
            val y = top + gy * SAMPLE_STEP

            for (gx in 0 until gridWidth) {
                val x = left + gx * SAMPLE_STEP

                val index = y * rowStride + x * pixelStride

                if (index < 0 || index + 2 >= buffer.limit()) {
                    continue
                }

                val r = buffer.get(index).toInt() and 0xff
                val g = buffer.get(index + 1).toInt() and 0xff
                val b = buffer.get(index + 2).toInt() and 0xff

                val brightest = max(r, max(g, b))
                val darkest = min(r, min(g, b))

                white[gy * gridWidth + gx] =
                    darkest >= 190 &&
                    brightest - darkest <= 55
            }
        }

        val queue = IntArray(total)

        var bestScore = Float.NEGATIVE_INFINITY
        var bestPoint: Pair<Float, Float>? = null

        val previousX = lastBallX
        val previousY = lastBallY

        val hasPrevious =
            previousX.isFinite() && previousY.isFinite()

        val expectedDiameter =
            max(5f, width * 0.035f / SAMPLE_STEP)

        for (start in 0 until total) {

            if (!white[start] || visited[start]) continue

            var head = 0
            var tail = 0

            queue[tail++] = start
            visited[start] = true

            var count = 0
            var minX = gridWidth
            var maxX = 0
            var minY = gridHeight
            var maxY = 0

            var sumX = 0L
            var sumY = 0L

            while (head < tail) {

                val current = queue[head++]

                val gx = current % gridWidth
                val gy = current / gridWidth

                count++

                minX = min(minX, gx)
                maxX = max(maxX, gx)
                minY = min(minY, gy)
                maxY = max(maxY, gy)

                sumX += gx.toLong()
                sumY += gy.toLong()

                for (dy in -1..1) {
                    for (dx in -1..1) {

                        if (dx == 0 && dy == 0) continue

                        val nx = gx + dx
                        val ny = gy + dy

                        if (nx !in 0 until gridWidth ||
                            ny !in 0 until gridHeight
                        ) continue

                        val next = ny * gridWidth + nx

                        if (white[next] && !visited[next]) {
                            visited[next] = true
                            queue[tail++] = next
                        }
                    }
                }
            }

            val boxWidth = maxX - minX + 1
            val boxHeight = maxY - minY + 1

            if (count < 15 || count > 220) continue

            if (boxWidth < 5 || boxHeight < 5) continue

            val ratio = boxWidth.toFloat() / boxHeight

            if (ratio < 0.65f || ratio > 1.35f) continue

            val fill =
                count.toFloat() / (boxWidth * boxHeight)

            if (fill < 0.35f) continue

            val centerX =
                left + (sumX.toFloat() / count) * SAMPLE_STEP

            val centerY =
                top + (sumY.toFloat() / count) * SAMPLE_STEP

            val averageDiameter =
                (boxWidth + boxHeight) / 2f

            val sizeDifference =
                abs(averageDiameter - expectedDiameter)

            var score =
                fill * 2f +
                1f / (1f + sizeDifference)

            if (hasPrevious) {

                val dx = centerX - previousX
                val dy = centerY - previousY

                val distance = sqrt(dx * dx + dy * dy)

                if (distance > width * 0.15f) {
                    score -= 3f
                } else {
                    score += 2f / (1f + distance / 60f)
                }

            } else {

                val tableCenterX = width / 2f
                val tableCenterY = height * 0.52f

                val dx = centerX - tableCenterX
                val dy = centerY - tableCenterY

                val distance =
                    sqrt(dx * dx + dy * dy)

                score += 1f / (1f + distance / 250f)
            }

            if (score > bestScore) {
                bestScore = score
                bestPoint = Pair(centerX, centerY)
            }
        }

        return bestPoint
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

        val builder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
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
            startForeground(
                NOTIFICATION_ID,
                notification
            )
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

                canvas.drawCircle(
                    x,
                    y,
                    25f,
                    markerPaint
                )

                canvas.drawLine(
                    x - 34f,
                    y,
                    x + 34f,
                    y,
                    markerPaint
                )

                canvas.drawLine(
                    x,
                    y - 34f,
                    x,
                    y + 34f,
                    markerPaint
                )

                canvas.drawText(
                    "Ball candidate",
                    24f,
                    52f,
                    textPaint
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
