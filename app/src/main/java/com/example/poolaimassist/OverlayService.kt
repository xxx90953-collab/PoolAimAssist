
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
        val simulatedPaths: List<BallPhysicsSimulator.BallPath>,
        val status: String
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
    private var analysisStatus: String = "جاري بدء التحليل"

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

    // Short temporal grace periods prevent one bad capture frame from
    // deleting the cue position or every shot guide.
    private var cueMissedFrames = 0
    private var emptyBallDetectionFrames = 0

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
            analysisStatus = "تم العثور على الطاولة؛ أبحث عن الكرة البيضاء"

            // Track the cue ball on every accepted frame. Keep this path
            // lightweight so expensive multi-ball segmentation cannot hold
            // the crosshair behind the captured screen.
            val point = findWhiteBallCandidate(image, bounds)

            if (point != null) {
                cueMissedFrames = 0
                val oldX = lastBallX
                val oldY = lastBallY
                if (oldX.isFinite() && oldY.isFinite()) {
                    val jump = kotlin.math.hypot(point.first - oldX, point.second - oldY)
                    val ballScale = min(bounds.right - bounds.left, bounds.bottom - bounds.top) / 45f
                    // Smooth small detector jitter, but accept a genuine reposition immediately.
                    val weight = if (jump > ballScale * 2.5f) 1f else 0.68f
                    lastBallX = oldX + (point.first - oldX) * weight
                    lastBallY = oldY + (point.second - oldY) * weight
                } else {
                    lastBallX = point.first
                    lastBallY = point.second
                }
                analysisStatus = "تم تثبيت الكرة البيضاء؛ أفحص الكرات الأخرى"
            } else {
                cueMissedFrames++
                if (cueMissedFrames <= 8 && lastBallX.isFinite() && lastBallY.isFinite()) {
                    // Hold the last confirmed cue location for about half a second.
                    // This avoids blanking all routes because of glare or one missed frame.
                    analysisStatus = "أثبت موقع الكرة البيضاء..."
                } else {
                    lastBallX = Float.NaN
                    lastBallY = Float.NaN
                    cachedGuides = emptyList()
                    cachedSimulatedPaths = emptyList()
                    analysisStatus = "لم يتم تثبيت موقع الكرة البيضاء"
                }
            }

            overlay?.postInvalidate()

            // Re-detect object balls periodically. Keep the last confirmed set
            // briefly when a single segmentation pass returns no candidates.
            ballDetectionFrameCounter++
            if (ballDetectionFrameCounter % 4 == 0) {
                val detectionStartedAt = SystemClock.elapsedRealtime()
                val newlyDetected = detectBalls(image, bounds)
                if (newlyDetected.isNotEmpty()) {
                    detectedBalls = newlyDetected
                    emptyBallDetectionFrames = 0
                } else {
                    emptyBallDetectionFrames++
                    if (emptyBallDetectionFrames >= 3) {
                        detectedBalls = emptyList()
                    }
                }

                // Publish the detector result immediately on the capture thread.
                // Do not leave the user-facing label stuck at "checking balls"
                // while the prediction thread is waiting or processing routes.
                analysisStatus = when {
                    !lastBallX.isFinite() -> "أبحث عن الكرة البيضاء"
                    detectedBalls.isEmpty() ->
                        "تم تحديد البيضاء؛ لم أتعرف على الكرات الأخرى"
                    else ->
                        "تم تحديد البيضاء؛ اكتشفت " + detectedBalls.size + " كرة"
                }
                overlay?.postInvalidate()

                val detectionDuration = SystemClock.elapsedRealtime() - detectionStartedAt
                Log.d(TAG, "Detection frame: cueValid=" + lastBallX.isFinite() +
                    ", newCandidates=" + newlyDetected.size +
                    ", objectBalls=" + detectedBalls.size +
                    ", emptyPasses=" + emptyBallDetectionFrames +
                    ", detectionMs=" + detectionDuration +
                    ", image=" + image.width + "x" + image.height +
                    ", table=" + bounds)
                schedulePredictionUpdate(bounds)
            }
        } else {
            analysisStatus = if (openCvReady) "لم أتعرف على حدود الطاولة" else "محرك الرؤية غير جاهز"
            lastBallX = Float.NaN
            lastBallY = Float.NaN
            cueMissedFrames = 0
            detectedBalls = emptyList()
            emptyBallDetectionFrames = 0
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
        val gray = Mat()
        val edges = Mat()
        val edgeClosed = Mat()
        val mask = Mat()
        val cleaned = Mat()
        val hierarchy = Mat()
        val closeKernel = Imgproc.getStructuringElement(
            Imgproc.MORPH_ELLIPSE, Size(15.0, 15.0)
        )
        val openKernel = Imgproc.getStructuringElement(
            Imgproc.MORPH_ELLIPSE, Size(3.0, 3.0)
        )
        val edgeKernel = Imgproc.getStructuringElement(
            Imgproc.MORPH_RECT, Size(17.0, 17.0)
        )
        val contours = ArrayList<MatOfPoint>()

        try {
            rgba.put(0, 0, packed)
            Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
            Imgproc.cvtColor(rgb, hsv, Imgproc.COLOR_RGB2HSV)

            // First pass is hue-independent and accepts muted cloth colours.
            // Geometry, not a particular blue/green felt hue, chooses the table.
            Core.inRange(
                hsv,
                Scalar(0.0, 12.0, 30.0),
                Scalar(179.0, 255.0, 255.0),
                mask
            )

            Imgproc.morphologyEx(mask, cleaned, Imgproc.MORPH_CLOSE, closeKernel)
            Imgproc.morphologyEx(cleaned, mask, Imgproc.MORPH_OPEN, openKernel)
            Imgproc.findContours(
                mask, contours, hierarchy,
                Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE
            )

            val screenArea = smallWidth.toDouble() * smallHeight.toDouble()
            val screenShort = min(smallWidth, smallHeight).toDouble()
            val screenLong = max(smallWidth, smallHeight).toDouble()

            fun scoreContour(contour: MatOfPoint, minimumRectangularity: Double): Pair<Double, TableBounds>? {
                val contourArea = Imgproc.contourArea(contour)
                if (contourArea < screenArea * 0.025) return null
                val rect = Imgproc.boundingRect(contour)
                if (rect.width <= 0 || rect.height <= 0) return null

                val longSide = max(rect.width, rect.height).toDouble()
                val shortSide = min(rect.width, rect.height).toDouble()
                val ratio = longSide / shortSide
                val areaFraction = rect.width.toDouble() * rect.height.toDouble() / screenArea

                if (ratio !in 1.30..2.85) return null
                if (areaFraction !in 0.09..0.86) return null
                if (longSide < screenLong * 0.32 || shortSide < screenShort * 0.22) return null

                val rectangularity = (contourArea / (rect.width.toDouble() * rect.height.toDouble()))
                    .coerceIn(0.0, 1.0)
                if (rectangularity < minimumRectangularity) return null

                val centerX = rect.x + rect.width / 2.0
                val centerY = rect.y + rect.height / 2.0
                if (centerX < smallWidth * 0.06 || centerX > smallWidth * 0.94 ||
                    centerY < smallHeight * 0.06 || centerY > smallHeight * 0.94
                ) return null

                val ratioScore = 1.0 - (abs(ratio - 2.0) / 2.0).coerceIn(0.0, 0.7)
                val centerOffsetX = abs(centerX - smallWidth * 0.5) / smallWidth
                val centerOffsetY = abs(centerY - smallHeight * 0.5) / smallHeight
                val centerScore = 1.0 - (centerOffsetX + centerOffsetY).coerceIn(0.0, 0.8)
                val score = areaFraction * rectangularity * ratioScore * centerScore

                val scaleX = width.toFloat() / smallWidth.toFloat()
                val scaleY = height.toFloat() / smallHeight.toFloat()
                val bounds = TableBounds(
                    (rect.x * scaleX).coerceAtLeast(0f),
                    (rect.y * scaleY).coerceAtLeast(0f),
                    ((rect.x + rect.width) * scaleX).coerceAtMost(width.toFloat()),
                    ((rect.y + rect.height) * scaleY).coerceAtMost(height.toFloat())
                )
                return score to bounds
            }

            var bestScore = Double.NEGATIVE_INFINITY
            var bestBounds: TableBounds? = null
            for (contour in contours) {
                val candidate = scoreContour(contour, 0.30) ?: continue
                if (candidate.first > bestScore) {
                    bestScore = candidate.first
                    bestBounds = candidate.second
                }
            }

            // Fallback for neutral/grey felt: detect the table's large closed
            // rectangular edge in grayscale instead of relying on cloth saturation.
            if (bestBounds == null) {
                for (contour in contours) contour.release()
                contours.clear()

                Imgproc.cvtColor(rgb, gray, Imgproc.COLOR_RGB2GRAY)
                Imgproc.GaussianBlur(gray, gray, Size(5.0, 5.0), 0.0)
                Imgproc.Canny(gray, edges, 32.0, 96.0)
                Imgproc.morphologyEx(
                    edges, edgeClosed, Imgproc.MORPH_CLOSE, edgeKernel
                )
                Imgproc.findContours(
                    edgeClosed, contours, hierarchy,
                    Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE
                )

                bestScore = Double.NEGATIVE_INFINITY
                for (contour in contours) {
                    val candidate = scoreContour(contour, 0.12) ?: continue
                    if (candidate.first > bestScore) {
                        bestScore = candidate.first
                        bestBounds = candidate.second
                    }
                }
                if (bestBounds != null) {
                    Log.d(TAG, "Table bounds found by grayscale-edge fallback: $bestBounds")
                }
            }

            if (bestBounds == null) {
                Log.d(TAG, "No plausible table rectangle found by colour or edge detection")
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
            gray.release()
            edges.release()
            edgeClosed.release()
            mask.release()
            cleaned.release()
            hierarchy.release()
            closeKernel.release()
            openKernel.release()
            edgeKernel.release()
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
        val gray = Mat()
        val blurred = Mat()
        val circles = Mat()
        var roiHsv: Mat? = null
        var grayRoi: Mat? = null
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
            Imgproc.cvtColor(rgb, gray, Imgproc.COLOR_RGB2GRAY)

            val left = (bounds.left * scale).toInt().coerceIn(0, frameWidth - 2)
            val top = (bounds.top * scale).toInt().coerceIn(0, frameHeight - 2)
            val right = (bounds.right * scale).toInt().coerceIn(left + 2, frameWidth)
            val bottom = (bounds.bottom * scale).toInt().coerceIn(top + 2, frameHeight)
            val rect = org.opencv.core.Rect(left, top, right - left, bottom - top)
            val hsvRoi = Mat(hsv, rect)
            roiHsv = hsvRoi
            // The circular fallback below depends on this grayscale ROI.
            // It was declared but never assigned, which silently disabled
            // Hough detection for object balls and left guides empty.
            grayRoi = Mat(gray, rect)

            // Estimate felt colour from four interior patches instead of
            // the exact table centre, where the opening rack or 8-ball may sit.
            val sampleH = ArrayList<Double>()
            val sampleS = ArrayList<Double>()
            val sampleV = ArrayList<Double>()
            for (fractionY in listOf(0.22, 0.78)) {
                for (fractionX in listOf(0.22, 0.78)) {
                    val centerX = (hsvRoi.cols() * fractionX).toInt()
                    val centerY = (hsvRoi.rows() * fractionY).toInt()
                    for (dy in -4..4 step 2) {
                        for (dx in -4..4 step 2) {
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
            // Read the HSV matrix in one JNI call. Calling Mat.get(y,x)
            // for every pixel caused hundreds of thousands of JNI crossings
            // per detection frame and could starve the capture thread.
            val roiWidth = hsvRoi.cols()
            val roiHeight = hsvRoi.rows()
            val hsvBytes = ByteArray(roiWidth * roiHeight * 3)
            hsvRoi.get(0, 0, hsvBytes)
            val maskBytes = ByteArray(roiWidth * roiHeight)
            for (pixelIndex in 0 until roiWidth * roiHeight) {
                val offset = pixelIndex * 3
                val hue = (hsvBytes[offset].toInt() and 0xFF).toDouble()
                val saturation = (hsvBytes[offset + 1].toInt() and 0xFF).toDouble()
                val value = (hsvBytes[offset + 2].toInt() and 0xFF).toDouble()
                val hueDeltaRaw = abs(hue - clothH)
                val hueDelta = min(hueDeltaRaw, 180.0 - hueDeltaRaw)
                val satDelta = abs(saturation - clothS)
                val valueDelta = abs(value - clothV)

                val vividBall = hueDelta > 9.0 &&
                    (satDelta > 22.0 || valueDelta > 28.0)
                val whiteBall = saturation < 85.0 && value > 178.0 && clothV < 220.0
                val darkBall = value < 58.0 && clothV > 65.0
                if (vividBall || whiteBall || darkBall) {
                    maskBytes[pixelIndex] = 0xFF.toByte()
                }
            }
            mask.put(0, 0, maskBytes)

            Imgproc.morphologyEx(mask, clean, Imgproc.MORPH_OPEN, kernel)
            Imgproc.morphologyEx(clean, mask, Imgproc.MORPH_CLOSE, kernel)
            Imgproc.findContours(
                mask, contours, hierarchy,
                Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE
            )

            val tableShortSide = min(right - left, bottom - top).toDouble()
            // Ball radius is about 1/45 of the short playing-surface dimension,
            // regardless of whether the captured table is portrait or landscape.
            val expectedRadius = tableShortSide / 45.0
            // A real game ball has a tightly constrained apparent size.
            // Wide limits admitted table texture and UI fragments as fake balls.
            val minRadius = max(2.5, expectedRadius * 0.48)
            val maxRadius = max(minRadius + 1.0, expectedRadius * 1.75)
            val found = ArrayList<BallPoint>()

            for (contour in contours) {
                val area = Imgproc.contourArea(contour)
                if (area < Math.PI * minRadius * minRadius * 0.52) continue
                if (area > Math.PI * maxRadius * maxRadius * 1.55) continue

                val rectBox = Imgproc.boundingRect(contour)
                if (rectBox.width <= 0 || rectBox.height <= 0) continue
                val aspect = rectBox.width.toDouble() / rectBox.height.toDouble()
                if (aspect !in 0.58..1.65) continue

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
                    val circleFill = area / (Math.PI * radius * radius)
                    if (circularity < 0.42) continue
                    if (circleFill !in 0.38..1.38) continue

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

                    val color = classifyBallColor(hsvRoi, center.x, center.y, radius)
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

            // If colour segmentation fragments balls or misses stripes,
            // use circular geometry as a fallback. Candidates still need a
            // centre colour that differs from the felt to reject table marks.
            // Always merge the circle detector with colour segmentation.
            // Segmentation can return 3+ partial balls while still missing
            // striped or low-contrast balls; the old <3 gate skipped Hough
            // precisely in that situation.
            if (grayRoi != null) {
                Imgproc.GaussianBlur(grayRoi, blurred, Size(7.0, 7.0), 1.5)
                // At the downscaled 960px frame, pool balls can be only
                // 7-13px in radius. A high Hough accumulator threshold (24)
                // misses most of them; use a more permissive threshold and
                // validate candidates against the table-felt samples below.
                val minCircleRadius = max(2, (expectedRadius * 0.44).toInt())
                val maxCircleRadius = max(minCircleRadius + 1, (expectedRadius * 1.85).toInt())
                Imgproc.HoughCircles(
                    blurred, circles, Imgproc.HOUGH_GRADIENT,
                    1.15, max(5.0, expectedRadius * 1.30),
                    72.0, 11.0, minCircleRadius, maxCircleRadius
                )
                for (i in 0 until circles.cols()) {
                    val circle = circles.get(0, i) ?: continue
                    if (circle.size < 3) continue
                    val cx = circle[0]
                    val cy = circle[1]
                    val radius = circle[2]
                    val px = cx.toInt().coerceIn(0, roiHsv.cols() - 1)
                    val py = cy.toInt().coerceIn(0, roiHsv.rows() - 1)
                    val center = roiHsv.get(py, px) ?: continue
                    if (center.size < 3) continue
                    val hueDeltaRaw = abs(center[0] - clothH)
                    val hueDelta = min(hueDeltaRaw, 180.0 - hueDeltaRaw)
                    // Use a tolerant colour-distance test after Hough has
                    // already constrained the candidate to a pool-ball-sized circle.
                    // Striped balls can have a white/dark centre patch, so the
                    // old thresholds rejected valid circles when their centre
                    // happened to land on a stripe or a highlight.
                    val differsFromFelt =
                        (hueDelta > 3.0 && (abs(center[1] - clothS) > 6.0 ||
                            abs(center[2] - clothV) > 8.0)) ||
                        (center[1] < 150.0 && center[2] > 118.0) ||
                        (center[2] < 130.0)
                    if (!differsFromFelt) continue

                    val absoluteX = (left + cx) / scale
                    val absoluteY = (top + cy) / scale
                    val absoluteRadius = radius / scale
                    val duplicate = found.any {
                        val dx = it.x - absoluteX.toFloat()
                        val dy = it.y - absoluteY.toFloat()
                        val minDistance = max(it.radius, absoluteRadius.toFloat()) * 1.25f
                        dx * dx + dy * dy < minDistance * minDistance
                    }
                    if (duplicate) continue
                    found.add(
                        BallPoint(
                            absoluteX.toFloat(),
                            absoluteY.toFloat(),
                            absoluteRadius.toFloat(),
                            classifyBallColor(roiHsv, cx, cy, radius)
                        )
                    )
                }
            }

            // Keep the strongest geometrically valid candidates only.
            // Prefer candidates whose radius matches the expected physical
            // ball size; large table graphics and UI fragments are less likely
            // to displace genuine balls from the limited candidate list.
            val expectedRadiusInImagePixels = (expectedRadius / scale).toFloat()
            val result = found
                .sortedBy { abs(it.radius - expectedRadiusInImagePixels) }
                .take(24)
            Log.d(TAG, "Object-ball detector: mergedCandidates=${result.size}, houghMerged=true, roi=${roiWidth}x${roiHeight}, expectedRadius=$expectedRadius")
            return result
        } catch (e: Exception) {
            Log.e(TAG, "Ball segmentation failed", e)
            return emptyList()
        } finally {
            roiHsv?.release()
            grayRoi?.release()
            rgba.release()
            rgb.release()
            hsv.release()
            gray.release()
            blurred.release()
            circles.release()
            mask.release()
            clean.release()
            hierarchy.release()
            kernel.release()
            for (contour in contours) contour.release()
        }
    }

    private fun classifyBallColor(hsv: Mat, centerX: Double, centerY: Double, radius: Double): Int {
        val sampleHues = ArrayList<Float>(24)
        var neutral = 0
        var dark = 0
        var sampled = 0
        val step = max(1, (radius / 5.0).toInt())
        val sampleRadius = radius * 0.58
        var y = -sampleRadius.toInt()
        while (y <= sampleRadius.toInt()) {
            var x = -sampleRadius.toInt()
            while (x <= sampleRadius.toInt()) {
                if (x * x + y * y <= sampleRadius * sampleRadius) {
                    val px = (centerX + x).toInt().coerceIn(0, hsv.cols() - 1)
                    val py = (centerY + y).toInt().coerceIn(0, hsv.rows() - 1)
                    val pixel = hsv.get(py, px)
                    if (pixel != null && pixel.size >= 3) {
                        sampled++
                        val saturation = pixel[1]
                        val value = pixel[2]
                        if (value < 48.0) dark++
                        else if (saturation < 72.0) neutral++
                        else sampleHues.add(pixel[0].toFloat())
                    }
                }
                x += step
            }
            y += step
        }
        val neutralRatio = if (sampled == 0) 0f else neutral.toFloat() / sampled
        val darkRatio = if (sampled == 0) 0f else dark.toFloat() / sampled
        val type = BallVisionClassifier.classify(sampleHues, neutralRatio, darkRatio)
        val hue = BallVisionClassifier.averageHue(sampleHues)
        return when (type) {
            BallVisionClassifier.BallType.CUE -> Color.WHITE
            BallVisionClassifier.BallType.EIGHT -> Color.BLACK
            BallVisionClassifier.BallType.STRIPED -> Color.HSVToColor(floatArrayOf(hue * 2f, 220f, 255f))
            BallVisionClassifier.BallType.SOLID -> Color.HSVToColor(floatArrayOf(hue * 2f, 255f, 230f))
            BallVisionClassifier.BallType.UNKNOWN -> Color.CYAN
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
                    darkest >= 160 &&
                    brightest - darkest <= 85
            }
        }

        // Use the short table dimension so ball size remains correct in
        // both portrait and landscape captures.
        val expectedDiameter =
            (min(tableWidth, tableHeight) / (22.5f * SAMPLE_STEP))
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

        // The connected-component detector is fast, but screen effects can
        // split the white cue ball into fragments. Use a circle-based fallback
        // only when the primary detector found no plausible white component.
        return bestPoint ?: findWhiteBallByHough(image, bounds)
    }

    private fun findWhiteBallByHough(
        image: Image,
        bounds: TableBounds
    ): Pair<Float, Float>? {
        if (!openCvReady) return null

        val plane = image.planes[0]
        val buffer = plane.buffer.duplicate()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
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
        val gray = Mat()
        val hsv = Mat()
        val blurred = Mat()
        val circles = Mat()
        var grayRoi: Mat? = null
        var hsvRoi: Mat? = null

        try {
            rgba.put(0, 0, packed)
            Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
            Imgproc.cvtColor(rgb, gray, Imgproc.COLOR_RGB2GRAY)
            Imgproc.cvtColor(rgb, hsv, Imgproc.COLOR_RGB2HSV)

            val left = (bounds.left * scale).toInt().coerceIn(0, frameWidth - 2)
            val top = (bounds.top * scale).toInt().coerceIn(0, frameHeight - 2)
            val right = (bounds.right * scale).toInt().coerceIn(left + 2, frameWidth)
            val bottom = (bounds.bottom * scale).toInt().coerceIn(top + 2, frameHeight)
            val rect = org.opencv.core.Rect(left, top, right - left, bottom - top)
            grayRoi = Mat(gray, rect)
            hsvRoi = Mat(hsv, rect)

            Imgproc.GaussianBlur(grayRoi, blurred, Size(9.0, 9.0), 2.0)

            val expectedRadius = min(right - left, bottom - top) / 45.0
            val minRadius = max(2.0, expectedRadius * 0.52).toInt()
            val maxRadius = max(minRadius + 1, (expectedRadius * 1.55).toInt())
            Imgproc.HoughCircles(
                blurred,
                circles,
                Imgproc.HOUGH_GRADIENT,
                1.2,
                max(8.0, expectedRadius * 1.45),
                100.0,
                22.0,
                minRadius,
                maxRadius
            )

            var bestScore = Double.NEGATIVE_INFINITY
            var best: Pair<Float, Float>? = null
            for (i in 0 until circles.cols()) {
                val circle = circles.get(0, i) ?: continue
                if (circle.size < 3) continue
                val cx = circle[0]
                val cy = circle[1]
                val px = cx.toInt().coerceIn(0, hsvRoi.cols() - 1)
                val py = cy.toInt().coerceIn(0, hsvRoi.rows() - 1)
                val center = hsvRoi.get(py, px) ?: continue
                if (center.size < 3) continue

                // A cue-ball centre is bright and weakly saturated. Reject
                // coloured balls and most table highlights before ranking.
                val saturation = center[1]
                val value = center[2]
                if (saturation > 95.0 || value < 145.0) continue

                val score = value - saturation * 0.65
                if (score > bestScore) {
                    bestScore = score
                    best = Pair(
                        ((left + cx) / scale).toFloat(),
                        ((top + cy) / scale).toFloat()
                    )
                }
            }
            return best
        } catch (e: Exception) {
            Log.e(TAG, "Hough cue-ball fallback failed", e)
            return null
        } finally {
            grayRoi?.release()
            hsvRoi?.release()
            rgba.release()
            rgb.release()
            gray.release()
            hsv.release()
            blurred.release()
            circles.release()
        }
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
                analysisStatus = if (cueX.isFinite() && cueY.isFinite())
                    "تم تحديد البيضاء؛ لا توجد كرات هدف مكتشفة"
                else
                    "أبحث عن الكرة البيضاء"
                cachedGuides = emptyList()
                cachedSimulatedPaths = emptyList()
                overlay?.postInvalidate()
                return@post
            }

            val table = TrajectoryCalculator.Table(
                bounds.left, bounds.top, bounds.right, bounds.bottom
            )
            val cueIsValid = cueX.isFinite() && cueY.isFinite()
            // Exclude the separately tracked white cue ball from object targets.
            // This prevents a second "target" line from starting at the cue itself.
            val cueRadius = ballsSnapshot.map { it.radius }.sorted()
                .let { if (it.isEmpty()) 0f else it[it.size / 2] }
            val targets = ballsSnapshot.filter { ball ->
                !cueIsValid || kotlin.math.hypot(ball.x - cueX, ball.y - cueY) >
                    max(ball.radius, cueRadius) * 1.8f
            }.map {
                TrajectoryCalculator.Ball(it.x, it.y, it.radius)
            }
            val guides = if (cueIsValid) {
                // Plan up to six distinct object-ball routes, including multiple rails.
                TrajectoryCalculator.calculateAll(
                    cueX, cueY, targets, table, limit = 6, maxCushionRebounds = 3
                )
            } else {
                emptyList()
            }
            cachedGuides = guides

            // Simulate the best clear route from the cue ball through all detected
            // object balls. The initial speed is a visual-model assumption, not a
            // measured cue power; zero spin is used until strike offset is calibrated.
            val bestGuide = guides.firstOrNull()
            val simulatedPaths = if (cueIsValid && bestGuide != null) {
                val dx = bestGuide.ghostX - cueX
                val dy = bestGuide.ghostY - cueY
                val length = kotlin.math.hypot(dx, dy)
                if (length > 0.001f) {
                    val cueRadiusForSimulation = cueRadius.coerceAtLeast(3f)
                    val simulationBalls = ArrayList<BallPhysicsSimulator.Ball>()
                    simulationBalls.add(
                        BallPhysicsSimulator.Ball(0, cueX, cueY, cueRadiusForSimulation)
                    )
                    ballsSnapshot.filter {
                        kotlin.math.hypot(it.x - cueX, it.y - cueY) >
                            max(it.radius, cueRadiusForSimulation) * 1.8f
                    }.forEachIndexed { index, ball ->
                        simulationBalls.add(
                            BallPhysicsSimulator.Ball(index + 1, ball.x, ball.y, ball.radius)
                        )
                    }
                    val radius = cueRadiusForSimulation
                    val pocketRadius = radius * 2.2f
                    val pockets = listOf(
                        BallPhysicsSimulator.Pocket(bounds.left, bounds.top, pocketRadius),
                        BallPhysicsSimulator.Pocket((bounds.left + bounds.right) * 0.5f, bounds.top, pocketRadius),
                        BallPhysicsSimulator.Pocket(bounds.right, bounds.top, pocketRadius),
                        BallPhysicsSimulator.Pocket(bounds.left, bounds.bottom, pocketRadius),
                        BallPhysicsSimulator.Pocket((bounds.left + bounds.right) * 0.5f, bounds.bottom, pocketRadius),
                        BallPhysicsSimulator.Pocket(bounds.right, bounds.bottom, pocketRadius)
                    )
                    BallPhysicsSimulator.simulate(
                        balls = simulationBalls,
                        cueBallId = 0,
                        cueVelocityX = dx / length * 900f,
                        cueVelocityY = dy / length * 900f,
                        table = BallPhysicsSimulator.Table(
                            bounds.left, bounds.top, bounds.right, bounds.bottom
                        ),
                        pockets = pockets,
                        config = BallPhysicsSimulator.Config(),
                        cueSpin = BallPhysicsSimulator.Spin()
                    ).paths
                } else emptyList()
            } else emptyList()
            cachedSimulatedPaths = simulatedPaths

            analysisStatus = when {
                !cueIsValid -> "لم يتم تثبيت موقع الكرة البيضاء"
                targets.isEmpty() -> "كشف " + ballsSnapshot.size + " كرة؛ لا توجد كرة هدف"
                guides.isEmpty() -> "كشف " + targets.size + " كرة هدف؛ تعذر رسم المسار"
                else -> "كشف " + targets.size + " كرة هدف؛ رسم " + guides.size + " خطوط"
            }
            Log.d(TAG, "Prediction update: balls=${ballsSnapshot.size}, guides=${guides.size}, paths=${simulatedPaths.size}, cueValid=$cueIsValid")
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
                cachedSimulatedPaths,
                analysisStatus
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
        cueMissedFrames = 0
        emptyBallDetectionFrames = 0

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

        // Always-visible provisional guide. It is used only when the
        // trajectory planner has no complete route; its colour distinguishes
        // it from a physically calculated shot path.
        private val fallbackAimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 145, 0)
            style = Paint.Style.STROKE
            strokeWidth = 6f
            strokeCap = Paint.Cap.ROUND
            alpha = 245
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

            if (width <= 0 || height <= 0) return

            canvas.save()

            // Draw the service/analysis state even before the first captured
            // frame arrives. Previously the 1x1 initial frame dimensions made
            // onDraw return here, leaving the overlay completely invisible.
            // Compact diagnostic label: the overlay must never look completely blank.
            val density = resources.displayMetrics.density
            val statusBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(190, 12, 18, 28)
                style = Paint.Style.FILL
            }
            val statusText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 15f * density
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            }
            val label = data.status
            val labelWidth = statusText.measureText(label).coerceAtMost(width * 0.88f)
            val left = 10f * density
            val top = 12f * density
            val right = (left + labelWidth + 24f * density).coerceAtMost(width - left)
            val bottom = top + 34f * density
            canvas.drawRoundRect(left, top, right, bottom, 10f, 10f, statusBg)
            canvas.drawText(label, left + 12f * density,
                top + 23f * density, statusText)

            // Keep the diagnostic label visible even when MediaProjection
            // has not delivered a usable frame yet; trajectory coordinates
            // cannot be rendered until real image dimensions are available.
            if (data.imageWidth <= 1 || data.imageHeight <= 1) {
                canvas.restore()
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

            // Persistent long aiming rays: one for every detected object ball.
            // Each ray starts at the cue ball, passes through that target's center,
            // and continues to the inner table boundary. These are geometric guides,
            // not simulated collision paths; they remain visible while balls are still.
            val persistentRayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 5.5f * density
                strokeCap = Paint.Cap.ROUND
                alpha = 235
            }
            val table = data.bounds
            if (table != null && data.ballX.isFinite() && data.ballY.isFinite()) {
                val inset = max(2f, data.balls.firstOrNull()?.radius ?: 2f)
                val leftBound = table.left + inset
                val rightBound = table.right - inset
                val topBound = table.top + inset
                val bottomBound = table.bottom - inset
                val rayColors = intArrayOf(
                    Color.rgb(255, 145, 0), Color.CYAN, Color.YELLOW,
                    Color.GREEN, Color.MAGENTA, Color.rgb(80, 180, 255),
                    Color.rgb(255, 90, 110), Color.rgb(170, 120, 255)
                )
                data.balls.forEachIndexed { index, target ->
                    val dx = target.x - data.ballX
                    val dy = target.y - data.ballY
                    val length = kotlin.math.hypot(dx, dy)
                    if (length < max(8f, target.radius * 1.8f)) return@forEachIndexed
                    val ux = dx / length
                    val uy = dy / length
                    var exitDistance = Float.POSITIVE_INFINITY
                    if (ux > 0.0001f) exitDistance = min(exitDistance, (rightBound - data.ballX) / ux)
                    if (ux < -0.0001f) exitDistance = min(exitDistance, (leftBound - data.ballX) / ux)
                    if (uy > 0.0001f) exitDistance = min(exitDistance, (bottomBound - data.ballY) / uy)
                    if (uy < -0.0001f) exitDistance = min(exitDistance, (topBound - data.ballY) / uy)
                    if (exitDistance.isFinite() && exitDistance > 0f) {
                        persistentRayPaint.color = rayColors[index % rayColors.size]
                        canvas.drawLine(
                            drawX(data.ballX, data.ballY),
                            drawY(data.ballX, data.ballY),
                            drawX(data.ballX + ux * exitDistance, data.ballY + uy * exitDistance),
                            drawY(data.ballX + ux * exitDistance, data.ballY + uy * exitDistance),
                            persistentRayPaint
                        )
                    }
                }
            }

            // Draw several distinct target routes. Each route gets its own
            // stable color so alternatives remain visually distinguishable. Each route gets its own
            // stable color so alternatives remain visually distinguishable.
            // Canvas widths are physical pixels, so scale strokes with
            // display density. A 4px line was barely 1.3dp on high-density
            // phones and looked like no line at all.
            cueAimPaint.strokeWidth = 4.5f * density
            objectPathPaint.strokeWidth = 5.0f * density
            bankMarkerPaint.strokeWidth = 4.0f * density
            pocketMarkerPaint.strokeWidth = 3.5f * density

            val routeColors = intArrayOf(
                Color.CYAN, Color.YELLOW, Color.GREEN,
                Color.MAGENTA, Color.rgb(255, 145, 0), Color.rgb(80, 180, 255)
            )
            data.guides.take(6).forEachIndexed { index, guide ->
                val routeColor = routeColors[index % routeColors.size]
                val alpha = if (index == 0) 245 else 205
                cueAimPaint.color = routeColor
                objectPathPaint.color = routeColor
                bankMarkerPaint.color = routeColor
                cueAimPaint.alpha = alpha
                objectPathPaint.alpha = alpha
                bankMarkerPaint.alpha = alpha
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
                // Object-ball route through every calculated cushion contact.
                val bankPoints = if (guide.bankPoints.isNotEmpty()) {
                    guide.bankPoints
                } else if (guide.bankX != null && guide.bankY != null) {
                    listOf(guide.bankX to guide.bankY)
                } else {
                    emptyList()
                }
                var segmentStartX = targetX
                var segmentStartY = targetY
                bankPoints.forEach { bank ->
                    val bankX = drawX(bank.first, bank.second)
                    val bankY = drawY(bank.first, bank.second)
                    canvas.drawLine(segmentStartX, segmentStartY, bankX, bankY, objectPathPaint)
                    if (index == 0) {
                        canvas.drawCircle(bankX, bankY,
                            max(8f, guide.radius * 0.72f) * scaleX, bankMarkerPaint)
                    }
                    segmentStartX = bankX
                    segmentStartY = bankY
                }
                canvas.drawLine(segmentStartX, segmentStartY, pocketX, pocketY, objectPathPaint)

                if (index == 0) {
                    // Ghost-ball contact ring and destination pocket marker.
                    canvas.drawCircle(ghostX, ghostY,
                        max(11f, guide.radius * 1.05f) * scaleX, cueAimPaint)
                    // 90-degree tangent reference and cut-angle readout.
                    val tangentX = guide.tangentEndX
                    val tangentY = guide.tangentEndY
                    if (tangentX != null && tangentY != null) {
                        canvas.drawLine(
                            ghostX, ghostY,
                            drawX(tangentX, tangentY), drawY(tangentX, tangentY),
                            bankMarkerPaint
                        )
                    }
                    if (guide.cutAngleDegrees.isFinite()) {
                        statusText.textSize = 14f * density
                        statusText.color = Color.WHITE
                        canvas.drawText(
                            String.format(java.util.Locale.US, "Cut: %.1f°", guide.cutAngleDegrees),
                            ghostX + 12f * density,
                            ghostY - 12f * density,
                            statusText
                        )
                    }
                    canvas.drawCircle(pocketX, pocketY,
                        max(10f, guide.radius * 0.9f) * scaleX, pocketMarkerPaint)
                }
            }
            // No fallback ray is drawn when the planner has no valid route.
            // This prevents a single orange line from implying a calculated shot.
            
            // Draw the simulated motion of every ball, not only the cue ball.
            // Ball id 0 is the cue; ids 1..N are the detected object balls.
            // These paths include post-collision motion and cushion rebounds.
            val simulationColors = intArrayOf(
                Color.WHITE, Color.CYAN, Color.MAGENTA, Color.rgb(255, 145, 0),
                Color.rgb(80, 220, 110), Color.rgb(170, 120, 255),
                Color.rgb(255, 90, 110), Color.rgb(80, 180, 255),
                Color.rgb(230, 220, 70), Color.rgb(255, 120, 210)
            )
            data.simulatedPaths.forEach { ballPath ->
                val points = ballPath.points
                if (points.size < 2) return@forEach
                predictionPathPaint.color =
                    simulationColors[ballPath.id.mod(simulationColors.size)]
                predictionPathPaint.strokeWidth =
                    (if (ballPath.id == 0) 4.5f else 3.5f) * density
                predictionPathPaint.alpha = if (ballPath.id == 0) 245 else 220
                predictionPathPaint.pathEffect =
                    if (ballPath.id == 0) android.graphics.DashPathEffect(
                        floatArrayOf(10f * density, 7f * density), 0f
                    ) else null

                for (i in 0 until points.size - 1) {
                    val a = points[i]
                    val b = points[i + 1]
                    // Ignore stationary duplicate samples so they do not
                    // create misleading dots when a ball never gets hit.
                    if (kotlin.math.hypot(b.first - a.first, b.second - a.second) < 0.75f) {
                        continue
                    }
                    canvas.drawLine(
                        drawX(a.first, a.second), drawY(a.first, a.second),
                        drawX(b.first, b.second), drawY(b.first, b.second),
                        predictionPathPaint
                    )
                }
                if (points.size > 1) {
                    val first = points.first()
                    val last = points.last()
                    val travelled = kotlin.math.hypot(
                        last.first - first.first, last.second - first.second
                    )
                    if (travelled >= 1.5f && !ballPath.pocketed) {
                        stopPointPaint.color = predictionPathPaint.color
                        canvas.drawCircle(
                            drawX(last.first, last.second),
                            drawY(last.first, last.second),
                            4f * density,
                            stopPointPaint
                        )
                    }
                }
            }
            predictionPathPaint.pathEffect = null
            predictionPathPaint.alpha = 220
            predictionPathPaint.color = Color.YELLOW
            stopPointPaint.color = Color.YELLOW



            cueAimPaint.alpha = 255
            objectPathPaint.alpha = 255
            bankMarkerPaint.alpha = 255
            cueAimPaint.color = Color.WHITE
            objectPathPaint.color = Color.CYAN
            bankMarkerPaint.color = Color.MAGENTA

            // Do not draw raw candidate detections: uncertain vision candidates
            // must never appear as random circles on the table.

            // Cue-ball marker intentionally hidden. The overlay shows
            // calculated trajectory guides only, never a crosshair or circle.

            canvas.restore()
        }
    }
}
