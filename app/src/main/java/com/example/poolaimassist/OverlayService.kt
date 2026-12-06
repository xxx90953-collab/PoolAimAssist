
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
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

class OverlayService : Service() {

    companion object {
        private const val TAG = "PoolAimAssist"
        private const val CHANNEL_ID = "pool_aim_assist"
        private const val NOTIFICATION_ID = 1001
        private const val SAMPLE_STEP = 4
        private const val FRAME_INTERVAL = 66L
    }

    private data class TableBounds(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    )

    private data class BallPoint(
        val x: Float,
        val y: Float,
        val radius: Float,
        val color: Int
    )

    private data class OverlayData(
        val ballX: Float,
        val ballY: Float,
        val balls: List<BallPoint>,
        val bounds: TableBounds?,
        val imageWidth: Int,
        val imageHeight: Int,
        val guides: List<TrajectoryCalculator.Guide>,
        val simulatedPaths: List<BallPhysicsSimulator.BallPath>
    )

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var overlay: AimOverlayView? = null
    private var windowManager: WindowManager? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var predictionThread: HandlerThread? = null
    private var predictionHandler: Handler? = null

    @Volatile
    private var cachedGuides: List<TrajectoryCalculator.Guide> = emptyList()

    @Volatile
    private var cachedSimulatedPaths: List<BallPhysicsSimulator.BallPath> = emptyList()

    @Volatile
    private var lastBallX = Float.NaN

    @Volatile
    private var lastBallY = Float.NaN

    @Volatile
    private var detectedBalls: List<BallPoint> = emptyList()

    @Volatile
    private var tableBounds: TableBounds? = null

    @Volatile
    private var frameBusy = false

    @Volatile
    private var captureWidth = 1

    @Volatile
    private var captureHeight = 1

    @Volatile
    private var actualImageWidth = 1

    @Volatile
    private var actualImageHeight = 1

    private var openCvReady = false
    private var lastProcessedAt = 0L
    private var pendingBounds: TableBounds? = null
    private var pendingBoundsFrames = 0
    private var missedTableFrames = 0
    private var ballDetectionFrameCounter = 0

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
                    intent?.getParcelableExtra("extra_result_data")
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

            captureThread = HandlerThread("PoolAimCapture").also {
                it.start()
            }

            captureHandler = Handler(captureThread!!.looper)
            predictionThread = HandlerThread("PoolAimPrediction").also { it.start() }
            predictionHandler = Handler(predictionThread!!.looper)

            val manager = getSystemService(
                Context.MEDIA_PROJECTION_SERVICE
            ) as MediaProjectionManager

            projection = manager.getMediaProjection(resultCode, data)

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
                    val image = try {
                        reader.acquireLatestImage()
                    } catch (e: Exception) {
                        Log.e(TAG, "Image acquisition failed", e)
                        null
                    } ?: return@setOnImageAvailableListener

                    val now = SystemClock.elapsedRealtime()

                    if (frameBusy ||
                        now - lastProcessedAt < FRAME_INTERVAL
                    ) {
                        image.close()
                        return@setOnImageAvailableListener
                    }

                    frameBusy = true
                    lastProcessedAt = now

                    try {
                        analyzeFrame(image)
                    } catch (e: Exception) {
                        Log.e(TAG, "Frame analysis failed", e)
                    } finally {
                        image.close()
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
        // Use the dimensions of the actual ImageReader frame, not the
        // requested VirtualDisplay dimensions; OEMs may deliver different sizes.
        actualImageWidth = image.width
        actualImageHeight = image.height

        val candidate = findTableBounds(image)

        val bounds = stabilizeBounds(
            candidate,
            image.width,
            image.height
        )

        tableBounds = bounds

        if (bounds != null) {
            // Track the cue ball on every accepted frame. Keep this path
            // lightweight so expensive multi-ball segmentation cannot hold
            // the crosshair behind the captured screen.
            val point = findWhiteBallCandidate(image, bounds)

            if (point != null) {
                lastBallX = point.first
                lastBallY = point.second
            } else {
                lastBallX = Float.NaN
                lastBallY = Float.NaN
            }

            // Request the cue-marker redraw before running the heavier
            // object-ball detector.
            overlay?.postInvalidate()

            // Multi-ball segmentation is only needed periodically for
            // trajectory updates; running it on every frame starves tracking.
            ballDetectionFrameCounter++
            if (ballDetectionFrameCounter % 4 == 0) {
                detectedBalls = detectBalls(image, bounds)
                schedulePredictionUpdate(bounds)
            }
        } else {
            lastBallX = Float.NaN
            lastBallY = Float.NaN
            detectedBalls = emptyList()
            cachedGuides = emptyList()
            cachedSimulatedPaths = emptyList()
            overlay?.postInvalidate()
        }
    }

    private fun stabilizeBounds(
        candidate: TableBounds?,
        imageWidth: Int,
        imageHeight: Int
    ): TableBounds? {

        val previous = tableBounds

        if (candidate == null) {
            missedTableFrames++
            pendingBounds = null
            pendingBoundsFrames = 0

            // Keep the last confirmed table rectangle through brief
            // segmentation failures (balls, reflections and animations can
            // temporarily break the cloth mask). At 140 ms per frame this
            // gives the detector about 5.6 seconds to reacquire the table.
            return if (missedTableFrames <= 40) {
                previous
            } else {
                Log.w(TAG, "Table not reacquired after $missedTableFrames frames")
                null
            }
        }

        missedTableFrames = 0

        if (previous == null) {
            pendingBounds = null
            pendingBoundsFrames = 0
            return candidate
        }

        val oldCenterX = (previous.left + previous.right) * 0.5f
        val oldCenterY = (previous.top + previous.bottom) * 0.5f
        val newCenterX = (candidate.left + candidate.right) * 0.5f
        val newCenterY = (candidate.top + candidate.bottom) * 0.5f

        val nearPrevious =
            abs(oldCenterX - newCenterX) < imageWidth * 0.12f &&
            abs(oldCenterY - newCenterY) < imageHeight * 0.12f

        if (nearPrevious) {
            pendingBounds = null
            pendingBoundsFrames = 0

            return blendBounds(previous, candidate, 0.28f)
        }

        val pending = pendingBounds

        if (pending != null) {
            val pendingCenterX =
                (pending.left + pending.right) * 0.5f

            val pendingCenterY =
                (pending.top + pending.bottom) * 0.5f

            val consistent =
                abs(pendingCenterX - newCenterX) < imageWidth * 0.04f &&
                abs(pendingCenterY - newCenterY) < imageHeight * 0.04f

            if (consistent) {
                pendingBoundsFrames++
            } else {
                pendingBounds = candidate
                pendingBoundsFrames = 1
            }
        } else {
            pendingBounds = candidate
            pendingBoundsFrames = 1
        }

        if (pendingBoundsFrames >= 3) {
            pendingBounds = null
            pendingBoundsFrames = 0
            return candidate
        }

        return previous
    }

    private fun blendBounds(
        old: TableBounds,
        new: TableBounds,
        weight: Float
    ): TableBounds {
        val oldWeight = 1f - weight

        return TableBounds(
            old.left * oldWeight + new.left * weight,
            old.top * oldWeight + new.top * weight,
            old.right * oldWeight + new.right * weight,
            old.bottom * oldWeight + new.bottom * weight
        )
    }

    private fun findTableBounds(image: Image): TableBounds? {

        if (!openCvReady) {
            openCvReady = try {
                OpenCVLoader.initLocal()
            } catch (e: Exception) {
                Log.e(TAG, "OpenCV initialization failed", e)
                false
            }

            if (!openCvReady) {
                Log.e(TAG, "OpenCV is not available")
                return null
            }
        }

        val width = image.width
        val height = image.height
        if (width < 100 || height < 100) return null

        val plane = image.planes[0]
        val buffer = plane.buffer.duplicate()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride < 4) return null

        val scale = min(1.0, 720.0 / max(width, height).toDouble())
        val smallWidth = max(1, (width * scale).toInt())
        val smallHeight = max(1, (height * scale).toInt())
        val packed = ByteArray(smallWidth * smallHeight * 4)

        for (y in 0 until smallHeight) {
            val sourceY = y.toLong() * height / smallHeight
            val rowOffset = sourceY.toInt() * rowStride
            val outputOffset = y * smallWidth * 4
            for (x in 0 until smallWidth) {
                val sourceX = x.toLong() * width / smallWidth
                val inputIndex = rowOffset + sourceX.toInt() * pixelStride
                if (inputIndex < 0 || inputIndex + 3 >= buffer.limit()) continue
                val outputIndex = outputOffset + x * 4
                packed[outputIndex] = buffer.get(inputIndex)
                packed[outputIndex + 1] = buffer.get(inputIndex + 1)
                packed[outputIndex + 2] = buffer.get(inputIndex + 2)
                packed[outputIndex + 3] = buffer.get(inputIndex + 3)
            }
        }

        val rgba = Mat(smallHeight, smallWidth, CvType.CV_8UC4)
        val rgb = Mat()
        val hsv = Mat()
        val mask = Mat()
        val cleaned = Mat()
        val hierarchy = Mat()
        val closeKernel = Imgproc.getStructuringElement(
            Imgproc.MORPH_ELLIPSE, Size(15.0, 15.0)
        )
        val openKernel = Imgproc.getStructuringElement(
            Imgproc.MORPH_ELLIPSE, Size(3.0, 3.0)
        )
        val contours = ArrayList<MatOfPoint>()

        try {
            rgba.put(0, 0, packed)
            Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
            Imgproc.cvtColor(rgb, hsv, Imgproc.COLOR_RGB2HSV)

            // The game table cloth can shift from cyan to blue depending
            // on theme, lighting and capture colour conversion. Use a wider
            // blue/cyan interval while retaining saturation/value thresholds;
            // geometric contour checks below reject most unrelated UI regions.
            Core.inRange(
                hsv,
                Scalar(75.0, 45.0, 45.0),
                Scalar(125.0, 255.0, 255.0),
                mask
            )

            Imgproc.morphologyEx(
                mask, cleaned, Imgproc.MORPH_CLOSE, closeKernel
            )
            Imgproc.morphologyEx(
                cleaned, mask, Imgproc.MORPH_OPEN, openKernel
            )
            Imgproc.findContours(
                mask, contours, hierarchy,
                Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE
            )

            val screenArea = smallWidth.toDouble() * smallHeight.toDouble()
            val screenShort = min(smallWidth, smallHeight).toDouble()
            val screenLong = max(smallWidth, smallHeight).toDouble()
            var bestScore = Double.NEGATIVE_INFINITY
            var bestBounds: TableBounds? = null

            for (contour in contours) {
                val contourArea = Imgproc.contourArea(contour)
                if (contourArea < screenArea * 0.055) continue

                val rect = Imgproc.boundingRect(contour)
                if (rect.width <= 0 || rect.height <= 0) continue

                val longSide = max(rect.width, rect.height).toDouble()
                val shortSide = min(rect.width, rect.height).toDouble()
                val ratio = longSide / shortSide
                val areaFraction = rect.width.toDouble() *
                    rect.height.toDouble() / screenArea

                // Accept both landscape and portrait game layouts.
                if (ratio !in 1.30..2.85) continue
                if (areaFraction !in 0.09..0.86) continue
                if (longSide < screenLong * 0.32) continue
                if (shortSide < screenShort * 0.22) continue

                val rectangularity = (
                    contourArea / (rect.width.toDouble() * rect.height.toDouble())
                ).coerceIn(0.0, 1.0)
                if (rectangularity < 0.32) continue

                val centerX = rect.x + rect.width / 2.0
                val centerY = rect.y + rect.height / 2.0
                if (centerX < smallWidth * 0.04 ||
                    centerX > smallWidth * 0.96 ||
                    centerY < smallHeight * 0.04 ||
                    centerY > smallHeight * 0.96
                ) continue

                val ratioScore = 1.0 -
                    (abs(ratio - 2.0) / 2.0).coerceIn(0.0, 0.7)
                val score = areaFraction * rectangularity * ratioScore

                if (score > bestScore) {
                    bestScore = score
                    val scaleX = width.toFloat() / smallWidth.toFloat()
                    val scaleY = height.toFloat() / smallHeight.toFloat()
                    bestBounds = TableBounds(
                        (rect.x * scaleX).coerceAtLeast(0f),
                        (rect.y * scaleY).coerceAtLeast(0f),
                        ((rect.x + rect.width) * scaleX).coerceAtMost(width.toFloat()),
                        ((rect.y + rect.height) * scaleY).coerceAtMost(height.toFloat())
                    )
                }
            }

            if (bestBounds == null) {
                Log.d(TAG, "No saturated rectangular table region found")
            } else {
                Log.d(TAG, "Table candidate found: $bestBounds")
            }
            return bestBounds

        } catch (e: Exception) {
            Log.e(TAG, "Table detection failed", e)
            return null
        } finally {
            rgba.release()
            rgb.release()
            hsv.release()
            mask.release()
            cleaned.release()
            hierarchy.release()
            closeKernel.release()
            openKernel.release()
            for (contour in contours) contour.release()
        }
    }

    private fun detectBalls(
        image: Image,
        bounds: TableBounds
    ): List<BallPoint> {
        if (!openCvReady) return emptyList()

        val plane = image.planes[0]
        val buffer = plane.buffer.duplicate()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        // Work on a reduced frame to keep analysis light on the phone.
        val scale = min(1.0, 960.0 / max(image.width, image.height).toDouble())
        val frameWidth = max(1, (image.width * scale).toInt())
        val frameHeight = max(1, (image.height * scale).toInt())
        val packed = ByteArray(frameWidth * frameHeight * 4)

        for (y in 0 until frameHeight) {
            val sourceY = y.toLong() * image.height / frameHeight
            val rowOffset = sourceY.toInt() * rowStride
            for (x in 0 until frameWidth) {
                val sourceX = x.toLong() * image.width / frameWidth
                val input = rowOffset + sourceX.toInt() * pixelStride
                if (input < 0 || input + 3 >= buffer.limit()) continue
                val output = (y * frameWidth + x) * 4
                packed[output] = buffer.get(input)
                packed[output + 1] = buffer.get(input + 1)
                packed[output + 2] = buffer.get(input + 2)
                packed[output + 3] = buffer.get(input + 3)
            }
        }

        val rgba = Mat(frameHeight, frameWidth, CvType.CV_8UC4)
        val rgb = Mat()
        val hsv = Mat()
        var roiHsv: Mat? = null
        val mask = Mat()
        val clean = Mat()
        val hierarchy = Mat()
        val contours = ArrayList<MatOfPoint>()
        val kernel = Imgproc.getStructuringElement(
            Imgproc.MORPH_ELLIPSE, Size(3.0, 3.0)
        )

        try {
            rgba.put(0, 0, packed)
            Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
            Imgproc.cvtColor(rgb, hsv, Imgproc.COLOR_RGB2HSV)

            val left = (bounds.left * scale).toInt().coerceIn(0, frameWidth - 2)
            val top = (bounds.top * scale).toInt().coerceIn(0, frameHeight - 2)
            val right = (bounds.right * scale).toInt().coerceIn(left + 2, frameWidth)
            val bottom = (bounds.bottom * scale).toInt().coerceIn(top + 2, frameHeight)
            val rect = org.opencv.core.Rect(left, top, right - left, bottom - top)
            val hsvRoi = Mat(hsv, rect)
            roiHsv = hsvRoi

            // Estimate the felt colour from several small patches around the table centre.
            val centerX = hsvRoi.cols() / 2
            val centerY = hsvRoi.rows() / 2
            val sampleH = ArrayList<Double>()
            val sampleS = ArrayList<Double>()
            val sampleV = ArrayList<Double>()
            for (dy in -7..7 step 2) {
                for (dx in -7..7 step 2) {
                    val sx = (centerX + dx).coerceIn(0, hsvRoi.cols() - 1)
                    val sy = (centerY + dy).coerceIn(0, hsvRoi.rows() - 1)
                    val p = hsvRoi.get(sy, sx) ?: continue
                    if (p.size >= 3) {
                        sampleH.add(p[0])
                        sampleS.add(p[1])
                        sampleV.add(p[2])
                    }
                }
            }
            if (sampleH.isEmpty()) return emptyList()

            fun medianValue(values: List<Double>): Double {
                val sorted = values.sorted()
                return sorted[sorted.size / 2]
            }

            val clothH = medianValue(sampleH)
            val clothS = medianValue(sampleS)
            val clothV = medianValue(sampleV)

            // Segment pixels that differ from the felt: coloured balls, white areas and dark balls.
            val maskBytes = ByteArray(hsvRoi.rows() * hsvRoi.cols())
            for (y in 0 until hsvRoi.rows()) {
                for (x in 0 until hsvRoi.cols()) {
                    val p = roiHsv.get(y, x) ?: continue
                    if (p.size < 3) continue
                    val hueDeltaRaw = abs(p[0] - clothH)
                    val hueDelta = min(hueDeltaRaw, 180.0 - hueDeltaRaw)
                    val satDelta = abs(p[1] - clothS)
                    val valueDelta = abs(p[2] - clothV)

                    val vividBall = hueDelta > 9.0 && (satDelta > 22.0 || valueDelta > 28.0)
                    val whiteBall = p[1] < 85.0 && p[2] > 178.0 && clothV < 220.0
                    val darkBall = p[2] < 58.0 && clothV > 65.0
                    if (vividBall || whiteBall || darkBall) {
                        maskBytes[y * hsvRoi.cols() + x] = 0xFF.toByte()
                    }
                }
            }
            mask.put(0, 0, maskBytes)

            Imgproc.morphologyEx(mask, clean, Imgproc.MORPH_OPEN, kernel)
            Imgproc.morphologyEx(clean, mask, Imgproc.MORPH_CLOSE, kernel)
            Imgproc.findContours(
                mask, contours, hierarchy,
                Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE
            )

            val tableWidth = (right - left).toDouble()
            // On a pool table, a ball is roughly one-fortieth to one-sixtieth of table width.
            val expectedRadius = tableWidth / 48.0
            val minRadius = max(3.0, expectedRadius * 0.48)
            val maxRadius = max(minRadius + 1.0, expectedRadius * 1.75)
            val found = ArrayList<BallPoint>()

            for (contour in contours) {
                val area = Imgproc.contourArea(contour)
                if (area < Math.PI * minRadius * minRadius * 0.30) continue
                if (area > Math.PI * maxRadius * maxRadius * 2.6) continue

                val rectBox = Imgproc.boundingRect(contour)
                if (rectBox.width <= 0 || rectBox.height <= 0) continue
                val aspect = rectBox.width.toDouble() / rectBox.height.toDouble()
                if (aspect !in 0.58..1.72) continue

                val curve = MatOfPoint2f(*contour.toArray())
                val center = Point()
                val radiusArray = FloatArray(1)
                try {
                    Imgproc.minEnclosingCircle(curve, center, radiusArray)
                    val radius = radiusArray[0].toDouble()
                    if (radius !in minRadius..maxRadius) continue
                    val perimeter = Imgproc.arcLength(curve, true)
                    if (perimeter <= 0.0) continue
                    val circularity = 4.0 * Math.PI * area / (perimeter * perimeter)
                    if (circularity < 0.48) continue

                    val absoluteX = (left + center.x) / scale
                    val absoluteY = (top + center.y) / scale
                    val absoluteRadius = radius / scale

                    // Reject duplicate detections whose centres are nearly identical.
                    val duplicate = found.any {
                        val dx = it.x - absoluteX.toFloat()
                        val dy = it.y - absoluteY.toFloat()
                        dx * dx + dy * dy < (absoluteRadius * 1.1).let { d -> d * d }.toFloat()
                    }
                    if (duplicate) continue

                    val color = when {
                        clothV > 0.0 && pValueAt(hsvRoi, center.x, center.y) < 65.0 -> Color.BLACK
                        else -> Color.CYAN
                    }
                    found.add(
                        BallPoint(
                            absoluteX.toFloat(),
                            absoluteY.toFloat(),
                            absoluteRadius.toFloat(),
                            color
                        )
                    )
                } finally {
                    curve.release()
                }
            }

            // Keep the strongest geometrically valid candidates only.
            return found.sortedByDescending { it.radius }.take(16)
        } catch (e: Exception) {
            Log.e(TAG, "Ball segmentation failed", e)
            return emptyList()
        } finally {
            roiHsv?.release()
            rgba.release()
            rgb.release()
            hsv.release()
            mask.release()
            clean.release()
            hierarchy.release()
            kernel.release()
            for (contour in contours) contour.release()
        }
    }

    private fun pValueAt(hsv: Mat, x: Double, y: Double): Double {
        val px = x.toInt().coerceIn(0, hsv.cols() - 1)
        val py = y.toInt().coerceIn(0, hsv.rows() - 1)
        val pixel = hsv.get(py, px) ?: return 255.0
        return if (pixel.size >= 3) pixel[2] else 255.0
    }

    private fun findWhiteBallCandidate(
        image: Image,
        bounds: TableBounds
    ): Pair<Float, Float>? {

        val plane = image.planes[0]
        val buffer = plane.buffer.duplicate()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        val tableWidth = bounds.right - bounds.left
        val tableHeight = bounds.bottom - bounds.top

        if (tableWidth <= 0f || tableHeight <= 0f) {
            return null
        }

        // Ignore the cushions around the cloth.
        val left = (bounds.left + tableWidth * 0.035f)
            .toInt().coerceAtLeast(0)

        val top = (bounds.top + tableHeight * 0.045f)
            .toInt().coerceAtLeast(0)

        val right = (bounds.right - tableWidth * 0.035f)
            .toInt().coerceAtMost(image.width - 1)

        val bottom = (bounds.bottom - tableHeight * 0.045f)
            .toInt().coerceAtMost(image.height - 1)

        if (right <= left || bottom <= top) return null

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

                val r = buffer.get(index).toInt() and 0xFF
                val g = buffer.get(index + 1).toInt() and 0xFF
                val b = buffer.get(index + 2).toInt() and 0xFF

                val brightest = max(r, max(g, b))
                val darkest = min(r, min(g, b))

                white[gy * gridWidth + gx] =
                    darkest >= 185 &&
                    brightest - darkest <= 65
            }
        }

        val expectedDiameter =
            (tableWidth / 30f / SAMPLE_STEP)
                .coerceAtLeast(3f)

        val expectedArea =
            Math.PI.toFloat() *
            expectedDiameter * expectedDiameter / 4f

        val minCount = max(8, (expectedArea * 0.22f).toInt())
        val maxCount = max(minCount + 1, (expectedArea * 2.5f).toInt())

        val queue = IntArray(total)
        var bestScore = Float.NEGATIVE_INFINITY
        var bestPoint: Pair<Float, Float>? = null

        for (start in 0 until total) {
            if (!white[start] || visited[start]) continue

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
                        if (dx == 0 && dy == 0) continue

                        val nx = gx + dx
                        val ny = gy + dy

                        if (nx !in 0 until gridWidth ||
                            ny !in 0 until gridHeight
                        ) {
                            continue
                        }

                        val next = ny * gridWidth + nx

                        if (white[next] && !visited[next]) {
                            visited[next] = true
                            queue[tail++] = next
                        }
                    }
                }
            }

            if (count !in minCount..maxCount) continue

            val boxWidth = maxGX - minGX + 1
            val boxHeight = maxGY - minGY + 1

            if (boxWidth <= 0 || boxHeight <= 0) continue

            val ratio = boxWidth.toFloat() / boxHeight.toFloat()

            if (ratio !in 0.60f..1.40f) continue

            val fill =
                count.toFloat() / (boxWidth * boxHeight).toFloat()

            if (fill < 0.35f) continue

            val averageDiameter = (boxWidth + boxHeight) * 0.5f
            val diameterError =
                abs(averageDiameter - expectedDiameter) /
                expectedDiameter

            if (diameterError > 0.85f) continue

            val centerX =
                left + (sumX.toFloat() / count) * SAMPLE_STEP

            val centerY =
                top + (sumY.toFloat() / count) * SAMPLE_STEP

            val score =
                fill - diameterError * 0.35f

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
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun schedulePredictionUpdate(bounds: TableBounds) {
        val cueX = lastBallX
        val cueY = lastBallY
        val ballsSnapshot = detectedBalls.toList()
        val handler = predictionHandler ?: return

        handler.removeCallbacksAndMessages(null)
        handler.post {
            if (ballsSnapshot.isEmpty()) {
                cachedGuides = emptyList()
                cachedSimulatedPaths = emptyList()
                overlay?.postInvalidate()
                return@post
            }

            val table = TrajectoryCalculator.Table(
                bounds.left, bounds.top, bounds.right, bounds.bottom
            )
            val targets = ballsSnapshot.map {
                TrajectoryCalculator.Ball(it.x, it.y, it.radius)
            }
            val cueIsValid = cueX.isFinite() && cueY.isFinite()
            val guides = if (cueIsValid) {
                TrajectoryCalculator.calculateAll(cueX, cueY, targets, table, 48)
            } else {
                emptyList()
            }
            cachedGuides = guides

            val medianRadius = ballsSnapshot.map { it.radius }.sorted()
                .let { it[it.size / 2] }
                .coerceAtLeast(2f)

            val simulationBalls = buildList {
                if (cueIsValid) {
                    add(BallPhysicsSimulator.Ball(0, cueX, cueY, medianRadius))
                }
                ballsSnapshot.forEachIndexed { index, ball ->
                    add(BallPhysicsSimulator.Ball(index + 1, ball.x, ball.y, ball.radius))
                }
            }
            val physicsTable = BallPhysicsSimulator.Table(
                bounds.left, bounds.top, bounds.right, bounds.bottom
            )
            val midX = (bounds.left + bounds.right) * 0.5f
            val midY = (bounds.top + bounds.bottom) * 0.5f
            val pocketRadius = medianRadius * 1.65f
            val pockets = listOf(
                BallPhysicsSimulator.Pocket(bounds.left, bounds.top, pocketRadius),
                BallPhysicsSimulator.Pocket(midX, bounds.top, pocketRadius),
                BallPhysicsSimulator.Pocket(bounds.right, bounds.top, pocketRadius),
                BallPhysicsSimulator.Pocket(bounds.left, bounds.bottom, pocketRadius),
                BallPhysicsSimulator.Pocket(midX, bounds.bottom, pocketRadius),
                BallPhysicsSimulator.Pocket(bounds.right, bounds.bottom, pocketRadius)
            )
            val config = BallPhysicsSimulator.Config(
                friction = 130f,
                railRestitution = 0.82f,
                ballRestitution = 0.96f,
                stopSpeed = 8f,
                stepSeconds = 1f / 90f,
                maxSeconds = 6f
            )

            // First try the cue-ball shot planner. Keep the longest real
            // object-ball movement produced by any candidate shot.
            val bestPathByBall = HashMap<Int, BallPhysicsSimulator.BallPath>()
            if (cueIsValid) {
                for (target in ballsSnapshot) {
                    val guide = guides
                        .filter {
                            kotlin.math.hypot(it.targetX - target.x, it.targetY - target.y) <
                                medianRadius * 1.5f
                        }
                        .minByOrNull { it.score } ?: continue

                    val dx = guide.ghostX - cueX
                    val dy = guide.ghostY - cueY
                    val length = kotlin.math.hypot(dx, dy)
                    if (length < medianRadius * 1.5f) continue

                    val result = BallPhysicsSimulator.simulate(
                        simulationBalls, 0,
                        dx / length * 520f, dy / length * 520f,
                        physicsTable, pockets, config
                    )
                    for (path in result.paths) {
                        if (path.id == 0 || path.points.size < 2) continue
                        val first = path.points.first()
                        val travelled = path.points.maxOf {
                            kotlin.math.hypot(it.first - first.first, it.second - first.second)
                        }
                        if (travelled >= medianRadius * 0.20f &&
                            travelled > (bestPathByBall[path.id]?.points?.let { pts ->
                                val p0 = pts.first()
                                pts.maxOf { p ->
                                    kotlin.math.hypot(p.first - p0.first, p.second - p0.second)
                                }
                            } ?: -1f)
                        ) {
                            bestPathByBall[path.id] = path
                        }
                    }
                }
            }

            // Guaranteed visible fallback: for every detected ball that did
            // not move in a cue-shot simulation, simulate that ball toward
            // its nearest pocket. This is an independent route estimate,
            // not a claim that all balls move in one real shot.
            for ((index, ball) in ballsSnapshot.withIndex()) {
                val id = index + 1
                if (bestPathByBall.containsKey(id)) continue

                val nearestPocket = pockets.minByOrNull {
                    kotlin.math.hypot(it.x - ball.x, it.y - ball.y)
                } ?: continue
                val dx = nearestPocket.x - ball.x
                val dy = nearestPocket.y - ball.y
                val length = kotlin.math.hypot(dx, dy)
                if (length < 1f) continue

                val independentBalls = ballsSnapshot.mapIndexed { ballIndex, other ->
                    BallPhysicsSimulator.Ball(
                        ballIndex + 1, other.x, other.y, other.radius
                    )
                }
                val result = BallPhysicsSimulator.simulate(
                    independentBalls, id,
                    dx / length * 360f, dy / length * 360f,
                    physicsTable, pockets, config
                )
                val path = result.paths.firstOrNull {
                    it.id == id && it.points.size >= 2
                }
                if (path != null) bestPathByBall[id] = path
            }

            cachedSimulatedPaths = bestPathByBall.values.sortedBy { it.id }
            Log.d(TAG, "Prediction update: balls=${ballsSnapshot.size}, guides=${guides.size}, paths=${cachedSimulatedPaths.size}, cueValid=$cueIsValid")
            overlay?.postInvalidate()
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
                detectedBalls,
                tableBounds,
                actualImageWidth,
                actualImageHeight,
                cachedGuides,
                cachedSimulatedPaths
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
            imageReader?.setOnImageAvailableListener(null, null)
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
        pendingBounds = null
        pendingBoundsFrames = 0
        missedTableFrames = 0
        ballDetectionFrameCounter = 0

        lastBallX = Float.NaN
        lastBallY = Float.NaN
        detectedBalls = emptyList()

        captureWidth = 1
        captureHeight = 1

        predictionHandler?.removeCallbacksAndMessages(null)
        predictionThread?.quitSafely()
        predictionThread = null
        predictionHandler = null
        cachedGuides = emptyList()
        cachedSimulatedPaths = emptyList()

        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null

        super.onDestroy()
    }

    private class AimOverlayView(
        context: Context,
        private val getData: () -> OverlayData
    ) : View(context) {

        private val ballPaint = Paint(
            Paint.ANTI_ALIAS_FLAG
        ).apply {
            color = Color.CYAN
            style = Paint.Style.STROKE
            strokeWidth = 5f
        }

        private val tablePaint = Paint(
            Paint.ANTI_ALIAS_FLAG
        ).apply {
            color = Color.GREEN
            style = Paint.Style.STROKE
            strokeWidth = 5f
        }

        private val detectedBallPaint = Paint(
            Paint.ANTI_ALIAS_FLAG
        ).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }

        // Separate visual channels: cue aim, object-ball path and bank marker.
        private val cueAimPaint = Paint(
            Paint.ANTI_ALIAS_FLAG
        ).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 4f
            pathEffect = android.graphics.DashPathEffect(
                floatArrayOf(16f, 9f), 0f
            )
        }

        private val objectPathPaint = Paint(
            Paint.ANTI_ALIAS_FLAG
        ).apply {
            color = Color.CYAN
            style = Paint.Style.STROKE
            strokeWidth = 4f
            pathEffect = null
        }

        private val bankMarkerPaint = Paint(
            Paint.ANTI_ALIAS_FLAG
        ).apply {
            color = Color.MAGENTA
            style = Paint.Style.STROKE
            strokeWidth = 4f
            pathEffect = android.graphics.DashPathEffect(
                floatArrayOf(8f, 7f), 0f
            )
        }

        private val pocketMarkerPaint = Paint(
            Paint.ANTI_ALIAS_FLAG
        ).apply {
            color = Color.GREEN
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }

        private val predictionPathPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.YELLOW
            style = Paint.Style.STROKE
            strokeWidth = 4f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            alpha = 220
        }

        private val stopPointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.YELLOW
            style = Paint.Style.FILL
            alpha = 240
        }

        private val stopLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textAlign = Paint.Align.CENTER
            textSize = 20f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }

        private val simulatedBallColors = intArrayOf(
            Color.WHITE, Color.CYAN, Color.MAGENTA, Color.rgb(255, 145, 0),
            Color.rgb(80, 220, 110), Color.rgb(170, 120, 255),
            Color.rgb(255, 90, 110), Color.rgb(80, 180, 255),
            Color.rgb(230, 220, 70), Color.rgb(255, 120, 210),
            Color.rgb(170, 230, 180), Color.rgb(255, 190, 90),
            Color.rgb(130, 210, 220), Color.rgb(210, 170, 255),
            Color.rgb(220, 220, 220), Color.rgb(180, 140, 100)
        )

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

            // MediaProjection can deliver a landscape Image buffer while the
            // game and overlay are displayed in portrait. Rotate coordinates
            // for drawing instead of stretching landscape bounds into portrait.
            val rotated = data.imageWidth > data.imageHeight && width < height
            val drawWidth = if (rotated) data.imageHeight else data.imageWidth
            val drawHeight = if (rotated) data.imageWidth else data.imageHeight
            val scaleX = width.toFloat() / drawWidth.toFloat()
            val scaleY = height.toFloat() / drawHeight.toFloat()

            fun drawX(x: Float, y: Float): Float =
                (if (rotated) y else x) * scaleX

            fun drawY(x: Float, y: Float): Float =
                (if (rotated) data.imageWidth.toFloat() - x else y) * scaleY

            canvas.save()

            // Diagnostic panel removed to keep the gameplay overlay clear.

            // Table-boundary rectangle intentionally hidden.

            // Draw an independent, colour-coded prediction for every ball.
            // Ball 0 is the cue ball; IDs 1..N map to detected object balls.
            data.simulatedPaths.forEach { simulated ->
                val ballColor = simulatedBallColors[
                    simulated.id.coerceIn(0, simulatedBallColors.lastIndex)
                ]
                predictionPathPaint.color = ballColor
                predictionPathPaint.alpha = if (simulated.id == 0) 245 else 220

                if (simulated.points.size >= 2) {
                    val path = android.graphics.Path()
                    simulated.points.forEachIndexed { index, point ->
                        val px = drawX(point.first, point.second)
                        val py = drawY(point.first, point.second)
                        if (index == 0) path.moveTo(px, py) else path.lineTo(px, py)
                    }
                    canvas.drawPath(path, predictionPathPaint)
                }

                // Mark the predicted resting point of every ball, including
                // balls that do not move in this simulated shot.
                if (!simulated.pocketed) {
                    val stopX = drawX(simulated.stopX, simulated.stopY)
                    val stopY = drawY(simulated.stopX, simulated.stopY)
                    stopPointPaint.color = ballColor
                    canvas.drawCircle(stopX, stopY, 9f * scaleX, stopPointPaint)
                    canvas.drawCircle(stopX, stopY, 15f * scaleX, pocketMarkerPaint)
                    if (simulated.id > 0) {
                        stopLabelPaint.textSize = 18f * scaleX
                        canvas.drawText(
                            simulated.id.toString(), stopX,
                            stopY - 20f * scaleX, stopLabelPaint
                        )
                    }
                } else {
                    // A small X indicates a ball predicted to enter a pocket.
                    val px = drawX(simulated.stopX, simulated.stopY)
                    val py = drawY(simulated.stopX, simulated.stopY)
                    val arm = 10f * scaleX
                    canvas.drawLine(px - arm, py - arm, px + arm, py + arm, predictionPathPaint)
                    canvas.drawLine(px - arm, py + arm, px + arm, py - arm, predictionPathPaint)
                }
            }
            predictionPathPaint.color = Color.YELLOW
            predictionPathPaint.alpha = 205
            stopPointPaint.color = Color.YELLOW

            // Show several ranked options faintly; emphasize the best route.
            data.guides.forEachIndexed { index, guide ->
                val alpha = if (index == 0) 245 else (70 - index * 4).coerceAtLeast(22)
                cueAimPaint.alpha = alpha
                objectPathPaint.alpha = alpha
                bankMarkerPaint.alpha = if (index == 0) 255 else alpha
                val cueStartX = drawX(guide.cueX, guide.cueY)
                val cueStartY = drawY(guide.cueX, guide.cueY)
                val ghostX = drawX(guide.ghostX, guide.ghostY)
                val ghostY = drawY(guide.ghostX, guide.ghostY)
                val targetX = drawX(guide.targetX, guide.targetY)
                val targetY = drawY(guide.targetX, guide.targetY)
                val pocketX = drawX(guide.pocketX, guide.pocketY)
                val pocketY = drawY(guide.pocketX, guide.pocketY)

                // Cue-ball travel to the ghost-ball contact point.
                canvas.drawLine(cueStartX, cueStartY, ghostX, ghostY, cueAimPaint)
                // Object-ball route to the pocket, including a one-rail bank.
                if (guide.bankX != null && guide.bankY != null) {
                    val bankX = drawX(guide.bankX, guide.bankY)
                    val bankY = drawY(guide.bankX, guide.bankY)
                    canvas.drawLine(targetX, targetY, bankX, bankY, objectPathPaint)
                    canvas.drawLine(bankX, bankY, pocketX, pocketY, objectPathPaint)
                    if (index == 0) {
                        canvas.drawCircle(bankX, bankY,
                            max(9f, guide.radius * 0.8f) * scaleX, bankMarkerPaint)
                    }
                } else {
                    canvas.drawLine(targetX, targetY, pocketX, pocketY, objectPathPaint)
                }

                if (index == 0) {
                    // Ghost-ball contact ring and destination pocket marker.
                    canvas.drawCircle(ghostX, ghostY,
                        max(11f, guide.radius * 1.05f) * scaleX, cueAimPaint)
                    canvas.drawCircle(pocketX, pocketY,
                        max(10f, guide.radius * 0.9f) * scaleX, pocketMarkerPaint)
                }
            }
            cueAimPaint.alpha = 255
            objectPathPaint.alpha = 255
            bankMarkerPaint.alpha = 255

            // Draw candidate object-ball detections; these are vision estimates,
            // not yet AI classifications or verified trajectory targets.
            for (ball in data.balls) {
                detectedBallPaint.color = ball.color
                canvas.drawCircle(
                    drawX(ball.x, ball.y),
                    drawY(ball.x, ball.y),
                    max(12f, ball.radius + 8f) * scaleX,
                    detectedBallPaint
                )
            }

            // Mark the detected cue ball.
            val ballX = data.ballX
            val ballY = data.ballY

            if (ballX.isFinite() && ballY.isFinite()) {
                val cueX = drawX(ballX, ballY)
                val cueY = drawY(ballX, ballY)
                val cueRadius = 24f * scaleX
                val cueCross = 34f * scaleX
                canvas.drawCircle(cueX, cueY, cueRadius, ballPaint)
                canvas.drawLine(
                    cueX - cueCross, cueY,
                    cueX + cueCross, cueY,
                    ballPaint
                )
                canvas.drawLine(
                    cueX, cueY - cueCross,
                    cueX, cueY + cueCross,
                    ballPaint
                )
            }

            canvas.restore()
        }
    }
}
