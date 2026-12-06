package com.example.poolaimassist

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Lightweight 2-D direct-shot planner.
 *
 * Coordinates are in screen-capture pixels. This first Android implementation
 * plans unobstructed centre-pocket shots using the ghost-ball method. It does
 * not yet model spin, speed, cushion physics or a calibrated pocket map.
 */
internal object TrajectoryCalculator {

    data class Ball(val x: Float, val y: Float, val radius: Float)

    data class Table(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    )

    data class Guide(
        val cueX: Float,
        val cueY: Float,
        val targetX: Float,
        val targetY: Float,
        val ghostX: Float,
        val ghostY: Float,
        val pocketX: Float,
        val pocketY: Float,
        val radius: Float
    )

    private data class Point(val x: Float, val y: Float)

    fun calculate(
        cueX: Float,
        cueY: Float,
        detected: List<Ball>,
        table: Table
    ): Guide? {
        if (!cueX.isFinite() || !cueY.isFinite()) return null
        val width = table.right - table.left
        val height = table.bottom - table.top
        if (width <= 0f || height <= 0f) return null

        val balls = detected.filter {
            it.x.isFinite() && it.y.isFinite() &&
                it.radius.isFinite() && it.radius > 1f &&
                it.x >= table.left && it.x <= table.right &&
                it.y >= table.top && it.y <= table.bottom
        }
        if (balls.isEmpty()) return null

        // Ignore a detected circle that overlaps the known cue-ball position.
        val cue = Point(cueX, cueY)
        val radius = balls.map { it.radius }.sorted()[balls.size / 2]
            .coerceIn(5f, min(width, height) * 0.04f)
        val targets = balls.filter {
            distance(cue, Point(it.x, it.y)) > radius * 1.5f
        }
        if (targets.isEmpty()) return null

        val insetX = min(width * 0.5f, radius * 1.2f)
        val insetY = min(height * 0.5f, radius * 1.2f)
        val cx = (table.left + table.right) * 0.5f
        val pockets = listOf(
            Point(table.left + insetX, table.top + insetY),
            Point(cx, table.top + insetY),
            Point(table.right - insetX, table.top + insetY),
            Point(table.left + insetX, table.bottom - insetY),
            Point(cx, table.bottom - insetY),
            Point(table.right - insetX, table.bottom - insetY)
        )

        var best: Guide? = null
        var bestScore = Float.POSITIVE_INFINITY

        for (target in targets) {
            val targetPoint = Point(target.x, target.y)
            for (pocket in pockets) {
                val dx = targetPoint.x - pocket.x
                val dy = targetPoint.y - pocket.y
                val length = hypot(dx, dy)
                if (length < 1f) continue

                // Ghost centre sits one ball diameter behind the object ball.
                val ghost = Point(
                    targetPoint.x + dx / length * (radius * 2f),
                    targetPoint.y + dy / length * (radius * 2f)
                )
                if (ghost.x < table.left + radius || ghost.x > table.right - radius ||
                    ghost.y < table.top + radius || ghost.y > table.bottom - radius
                ) continue

                val cuePath = distance(cue, ghost)
                if (cuePath < radius) continue

                val blockedCue = balls.any { ball ->
                    val p = Point(ball.x, ball.y)
                    distance(p, cue) > radius * 1.5f &&
                        distance(p, targetPoint) > radius * 1.5f &&
                        pointSegmentDistance(p, cue, ghost) < radius * 1.85f
                }
                if (blockedCue) continue

                val blockedObject = balls.any { ball ->
                    val p = Point(ball.x, ball.y)
                    distance(p, targetPoint) > radius * 1.5f &&
                        pointSegmentDistance(p, targetPoint, pocket) < radius * 1.85f
                }
                if (blockedObject) continue

                val cueAngle = atan2(ghost.y - cue.y, ghost.x - cue.x)
                val objectAngle = atan2(pocket.y - targetPoint.y, pocket.x - targetPoint.x)
                val cut = abs(normalizeAngle(cueAngle - objectAngle))
                val score = cuePath + length * 0.72f + cut * radius * 5f

                if (score < bestScore) {
                    bestScore = score
                    best = Guide(
                        cueX, cueY,
                        targetPoint.x, targetPoint.y,
                        ghost.x, ghost.y,
                        pocket.x, pocket.y,
                        radius
                    )
                }
            }
        }
        return best
    }

    private fun distance(a: Point, b: Point): Float =
        hypot(a.x - b.x, a.y - b.y)

    private fun pointSegmentDistance(p: Point, a: Point, b: Point): Float {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val lengthSquared = dx * dx + dy * dy
        if (lengthSquared <= 0.0001f) return distance(p, a)
        val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / lengthSquared)
            .coerceIn(0f, 1f)
        return hypot(p.x - (a.x + t * dx), p.y - (a.y + t * dy))
    }

    private fun normalizeAngle(angle: Float): Float {
        var value = angle
        val pi = Math.PI.toFloat()
        val twoPi = (2.0 * Math.PI).toFloat()
        while (value > pi) value -= twoPi
        while (value < -pi) value += twoPi
        return value
    }
}
