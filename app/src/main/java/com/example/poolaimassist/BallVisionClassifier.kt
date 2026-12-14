package com.example.poolaimassist

import kotlin.math.cos
import kotlin.math.sin

/**
 * Lightweight HSV-based billiard-ball appearance classifier.
 * OpenCV hue is expressed on [0, 179]; neutral pixels are used to recognize
 * white stripes, while dark-pixel coverage helps identify the eight ball.
 */
internal object BallVisionClassifier {
    enum class BallType { CUE, EIGHT, SOLID, STRIPED, UNKNOWN }

    fun classify(hues: List<Float>, neutralRatio: Float, darkRatio: Float): BallType {
        if (darkRatio >= 0.42f && neutralRatio < 0.38f) return BallType.EIGHT
        if (hues.isEmpty()) {
            return if (neutralRatio >= 0.62f) BallType.CUE else BallType.UNKNOWN
        }
        if (neutralRatio >= 0.28f) return BallType.STRIPED
        return BallType.SOLID
    }

    /** Circular mean avoids treating red hues near 0 and 179 as far apart. */
    fun averageHue(hues: List<Float>): Float {
        if (hues.isEmpty()) return 0f
        var x = 0.0
        var y = 0.0
        for (hue in hues) {
            val angle = hue.coerceIn(0f, 179f) * (2.0 * Math.PI / 180.0)
            x += cos(angle)
            y += sin(angle)
        }
        var degrees = Math.toDegrees(kotlin.math.atan2(y, x))
        if (degrees < 0.0) degrees += 360.0
        return (degrees / 2.0).toFloat()
    }
}
