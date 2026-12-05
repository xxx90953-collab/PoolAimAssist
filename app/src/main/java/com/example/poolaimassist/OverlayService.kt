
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
        private const val SAMPLE_STEP = 3
    }

    private data class TableBounds(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    )

    private data class OverlayData(
        val ballX: Float,
        val ballY: Float,
        val bounds: TableBounds?,
        val imageWidth: Int,
        val imageHeight: Int
    )

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var overlay: AimOverlayView? = null
    private var windowManager: WindowManager? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    @Volatile
    private var lastBallX = Float.NaN

    @Volatile
    private var lastBallY = Float.NaN

    @Volatile
    private var tableBounds: TableBounds? = null

    @Volatile
    private var frameBusy = false

    @Volatile
    private var captureWidth = 1

    @Volatile
    private var captureHeight = 1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        try {
            if (projection != null) {
                return START_NOT_STICKY
            }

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
                    intent?.getParcelableExtra(
                        "extra_result_data"
                    )
                }

            if (resultCode != Activity.RESULT_OK || data == null) {
                Log.e(TAG, "Screen capture permission missing")
                stopSelf()
                return START_NOT_STICKY
            }

            if (!Settings.canDrawOverlays(this)) {
                Log.e(TAG, "Overlay permission missing")
                stopSelf()
                return START_NOT_STICKY
            }

            val metrics = DisplayMetrics()

            @Suppress("DEPRECATION")
            (getSystemService(WINDOW_SERVICE) as WindowManager)
                .defaultDisplay.getRealMetrics(metrics)

            captureWidth = metrics.widthPixels
            captureHeight = metrics.heightPixels

            captureThread = HandlerThread(
                "PoolAimCapture"
            ).also {
                it.start()
            }

            captureHandler = Handler(
                captureThread!!.looper
            )

            val manager = getSystemService(
                Context.MEDIA_PROJECTION_SERVICE
            ) as MediaProjectionManager

            projection = manager.getMediaProjection(
                resultCode,
                data
            )

            val activeProjection = projection

            if (activeProjection == null) {
                Log.e(TAG, "MediaProjection unavailable")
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
                captureWidth,
                captureHeight,
                PixelFormat.RGBA_8888,
                2
            )

            imageReader?.setOnImageAvailableListener(
                { reader ->

                    if (frameBusy) {
                        return@setOnImageAvailableListener
                    }

                    frameBusy = true

                    var image: Image? = null

                    try {
                        image = reader.acquireLatestImage()

                        if (image != null) {
                            analyzeFrame(image)
                        }

                    } catch (e: Exception) {
                        Log.e(TAG, "Frame analysis failed", e)

                    } finally {
                        image?.close()
                        frameBusy = false
                    }

                },
                captureHandler
            )

            virtualDisplay = activeProjection.createVirtualDisplay(
                "PoolAimAssistCapture",
                captureWidth,
                captureHeight,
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

    private fun analyzeFrame(image: Image) {

        val bounds = findTableBounds(image)

        tableBounds = bounds

        if (bounds != null) {

            val point = findWhiteBallCandidate(
                image,
                bounds
            )

            if (point != null) {
                lastBallX = point.first
                lastBallY = point.second
            } else {
                lastBallX = Float.NaN
                lastBallY = Float.NaN
            }

        } else {
            lastBallX = Float.NaN
            lastBallY = Float.NaN
        }

        overlay?.postInvalidate()
    }

    private fun findTableBounds(
        image: Image
    ): TableBounds? {

        // Find the largest connected region of table-cloth-like pixels.
        // This avoids combining unrelated colored items across the screen.
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        val width = image.width
        val height = image.height
        val step = 6

        val startX = (width * 0.03f).toInt()
        val endX = (width * 0.97f).toInt()
        val startY = (height * 0.10f).toInt()
        val endY = (height * 0.94f).toInt()

        val gridWidth = (endX - startX + step - 1) / step
        val gridHeight = (endY - startY + step - 1) / step

        if (gridWidth < 10 || gridHeight < 10) return null

        val total = gridWidth * gridHeight
        val cloth = BooleanArray(total)
        val hsv = FloatArray(3)

        for (gy in 0 until gridHeight) {
            val y = startY + gy * step
            for (gx in 0 until gridWidth) {
                val x = startX + gx * step
                val index = y * rowStride + x * pixelStride

                if (index < 0 || index + 2 >= buffer.limit()) continue

                val r = buffer.get(index).toInt() and 0xFF
                val g = buffer.get(index + 1).toInt() and 0xFF
                val b = buffer.get(index + 2).toInt() and 0xFF

                Color.RGBToHSV(r, g, b, hsv)

                cloth[gy * gridWidth + gx] =
                    hsv[1] >= 0.28f &&
                    hsv[2] in 0.12f..0.92f &&
                    hsv[0] in 65f..250f
            }
        }

        val visited = BooleanArray(total)
        val queue = IntArray(total)

        var bestScore = Float.NEGATIVE_INFINITY
        var bestLeft = 0
        var bestTop = 0
        var bestRight = 0
        var bestBottom = 0
        var found = false

        for (start in 0 until total) {
            if (!cloth[start] || visited[start]) continue

            var head = 0
            var tail = 0
            queue[tail++] = start
            visited[start] = true

            var count = 0
            var minGX = gridWidth
            var maxGX = -1
            var minGY = gridHeight
            var maxGY = -1

            while (head < tail) {
                val current = queue[head++]
                val gx = current % gridWidth
                val gy = current / gridWidth

                count++
                minGX = min(minGX, gx)
                maxGX = max(maxGX, gx)
                minGY = min(minGY, gy)
                maxGY = max(maxGY, gy)

                for (dy in -1..1) {
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue

                        val nx = gx + dx
                        val ny = gy + dy
                        if (nx !in 0 until gridWidth ||
                            ny !in 0 until gridHeight
                        ) continue

                        val next = ny * gridWidth + nx
                        if (cloth[next] && !visited[next]) {
                            visited[next] = true
                            queue[tail++] = next
                        }
                    }
                }
            }

            if (count < 120) continue

            val boxWidth = maxGX - minGX + 1
            val boxHeight = maxGY - minGY + 1
            if (boxWidth <= 0 || boxHeight <= 0) continue

            val ratio = boxWidth.toFloat() / boxHeight.toFloat()
            val boxArea = boxWidth * boxHeight
            val screenGridArea = gridWidth.toLong() * gridHeight.toLong()
            val areaFraction = boxArea.toDouble() / screenGridArea.toDouble()
            val fill = count.toFloat() / boxArea.toFloat()

            // Reject small controls and thin colored elements.
            if (ratio !in 1.20f..2.45f ||
                areaFraction !in 0.07..0.62 ||
                fill < 0.28f
            ) continue

            val score = boxArea.toFloat() * fill
            if (score > bestScore) {
                bestScore = score
                bestLeft = minGX
                bestTop = minGY
                bestRight = maxGX
                bestBottom = maxGY
                found = true
            }
        }

        if (!found) return null

        val rawLeft = startX + bestLeft * step
        val rawTop = startY + bestTop * step
        val rawRight = startX + bestRight * step
        val rawBottom = startY + bestBottom * step

        val boxWidth = (rawRight - rawLeft).toFloat()
        val boxHeight = (rawBottom - rawTop).toFloat()

        // Add a small margin around the detected cloth to include its rails.
        val padX = boxWidth * 0.08f
        val padY = boxHeight * 0.08f

        return TableBounds(
            left = max(0f, rawLeft - padX),
            top = max(0f, rawTop - padY),
            right = min(width.toFloat(), rawRight + padX),
            bottom = min(height.toFloat(), rawBottom + padY)
        )
    }

    private fun findWhiteBallCandidate(
        image: Image,
        bounds: TableBounds
    ): Pair<Float, Float>? {

        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        val left = bounds.left.toInt().coerceAtLeast(0)
        val top = bounds.top.toInt().coerceAtLeast(0)

        val right = bounds.right.toInt()
            .coerceAtMost(image.width - 1)

        val bottom = bounds.bottom.toInt()
            .coerceAtMost(image.height - 1)

        val gridWidth =
            (right - left + SAMPLE_STEP - 1) / SAMPLE_STEP

        val gridHeight =
            (bottom - top + SAMPLE_STEP - 1) / SAMPLE_STEP

        if (gridWidth <= 0 || gridHeight <= 0) {
            return null
        }

        val total = gridWidth * gridHeight

        val white = BooleanArray(total)
        val visited = BooleanArray(total)

        for (gy in 0 until gridHeight) {

            val y = top + gy * SAMPLE_STEP

            for (gx in 0 until gridWidth) {

                val x = left + gx * SAMPLE_STEP

                val index =
                    y * rowStride + x * pixelStride

                if (index < 0 ||
                    index + 2 >= buffer.limit()
                ) {
                    continue
                }

                val r = buffer.get(index).toInt() and 0xFF
                val g = buffer.get(index + 1).toInt() and 0xFF
                val b = buffer.get(index + 2).toInt() and 0xFF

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

        for (start in 0 until total) {

            if (!white[start] || visited[start]) {
                continue
            }

            var head = 0
            var tail = 0

            queue[tail++] = start
            visited[start] = true

            var count = 0

            var minGX = gridWidth
            var maxGX = 0
            var minGY = gridHeight
            var maxGY = 0

            var sumX = 0L
            var sumY = 0L

            while (head < tail) {

                val current = queue[head++]

                val gx = current % gridWidth
                val gy = current / gridWidth

                count++

                minGX = min(minGX, gx)
                maxGX = max(maxGX, gx)

                minGY = min(minGY, gy)
                maxGY = max(maxGY, gy)

                sumX += gx.toLong()
                sumY += gy.toLong()

                for (dy in -1..1) {

                    for (dx in -1..1) {

                        if (dx == 0 && dy == 0) {
                            continue
                        }

                        val nx = gx + dx
                        val ny = gy + dy

                        if (nx !in 0 until gridWidth ||
                            ny !in 0 until gridHeight
                        ) {
                            continue
                        }

                        val next =
                            ny * gridWidth + nx

                        if (white[next] &&
                            !visited[next]
                        ) {
                            visited[next] = true
                            queue[tail++] = next
                        }
                    }
                }
            }

            val boxWidth = maxGX - minGX + 1
            val boxHeight = maxGY - minGY + 1

            if (count < 15 || count > 220) {
                continue
            }

            if (boxWidth < 5 || boxHeight < 5) {
                continue
            }

            val ratio =
                boxWidth.toFloat() / boxHeight.toFloat()

            if (ratio !in 0.65f..1.35f) {
                continue
            }

            val fill =
                count.toFloat() / (boxWidth * boxHeight)

            if (fill < 0.35f) {
                continue
            }

            val centerX =
                left +
                (sumX.toFloat() / count) * SAMPLE_STEP

            val centerY =
                top +
                (sumY.toFloat() / count) * SAMPLE_STEP

            val score =
                fill + 1f / (1f + count.toFloat())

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
            OverlayData(
                lastBallX,
                lastBallY,
                tableBounds,
                captureWidth,
                captureHeight
            )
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
            imageReader?.setOnImageAvailableListener(
                null,
                null
            )
        } catch (e: Exception) {
            Log.e(TAG, "Listener cleanup failed", e)
        }

        try {
            virtualDisplay?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Display cleanup failed", e)
        }

        try {
            imageReader?.close()
        } catch (e: Exception) {
            Log.e(TAG, "ImageReader cleanup failed", e)
        }

        try {
            overlay?.let {
                windowManager?.removeView(it)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Overlay cleanup failed", e)
        }

        try {
            projection?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "Projection cleanup failed", e)
        }

        virtualDisplay = null
        imageReader = null
        overlay = null
        windowManager = null
        projection = null

        tableBounds = null
        lastBallX = Float.NaN
        lastBallY = Float.NaN

        captureWidth = 1
        captureHeight = 1

        captureThread?.quitSafely()

        captureThread = null
        captureHandler = null

        super.onDestroy()
    }

    private class AimOverlayView(
        context: Context,
        private val getData: () -> OverlayData
    ) : View(context) {

        private val tablePaint = Paint(
            Paint.ANTI_ALIAS_FLAG
        ).apply {
            color = Color.YELLOW
            style = Paint.Style.STROKE
            strokeWidth = 5f
        }

        private val ballPaint = Paint(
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

            val data = getData()

            if (data.imageWidth <= 0 ||
                data.imageHeight <= 0 ||
                width <= 0 ||
                height <= 0
            ) {
                return
            }

            val scaleX =
                width.toFloat() / data.imageWidth.toFloat()

            val scaleY =
                height.toFloat() / data.imageHeight.toFloat()

            canvas.save()

            canvas.scale(scaleX, scaleY)

            val ballX = data.ballX
            val ballY = data.ballY
            val bounds = data.bounds

            if (bounds != null) {

                canvas.drawRect(
                    bounds.left,
                    bounds.top,
                    bounds.right,
                    bounds.bottom,
                    tablePaint
                )
            }

            if (ballX.isFinite() && ballY.isFinite()) {

                canvas.drawCircle(
                    ballX,
                    ballY,
                    25f,
                    ballPaint
                )

                canvas.drawLine(
                    ballX - 34f,
                    ballY,
                    ballX + 34f,
                    ballY,
                    ballPaint
                )

                canvas.drawLine(
                    ballX,
                    ballY - 34f,
                    ballX,
                    ballY + 34f,
                    ballPaint
                )

                canvas.drawText(
                    "Ball detected",
                    24f,
                    52f,
                    textPaint
                )

            } else {

                canvas.drawText(
                    "Searching for table and ball...",
                    24f,
                    52f,
                    textPaint
                )
            }

            canvas.restore()
        }
    }
}
