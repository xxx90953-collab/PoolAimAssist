package com.example.poolaimassist

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min

/**
 * Practical screen-space shot planner.
 * Keeps a usable best route even when screen detection is a little noisy;
 * obstruction and cut angle affect ranking instead of deleting every route.
 */
internal object TrajectoryCalculator {
    data class Ball(val x: Float, val y: Float, val radius: Float)
    data class Table(val left: Float, val top: Float, val right: Float, val bottom: Float)
    data class Guide(
        val cueX: Float, val cueY: Float,
        val targetX: Float, val targetY: Float,
        val ghostX: Float, val ghostY: Float,
        val pocketX: Float, val pocketY: Float,
        val radius: Float,
        val bankX: Float? = null,
        val bankY: Float? = null,
        val score: Float = Float.POSITIVE_INFINITY
    ) {
        val isBankShot: Boolean get() = bankX != null && bankY != null
    }
    private data class Point(val x: Float, val y: Float)

    fun calculate(cueX: Float, cueY: Float, detected: List<Ball>, table: Table): Guide? =
        calculateAll(cueX, cueY, detected, table, 1).firstOrNull()

    fun calculateAll(
        cueX: Float, cueY: Float, detected: List<Ball>, table: Table, limit: Int = 1
    ): List<Guide> {
        val width = table.right - table.left
        val height = table.bottom - table.top
        if (!cueX.isFinite() || !cueY.isFinite() || width <= 0f || height <= 0f || limit <= 0) {
            return emptyList()
        }
        val balls = detected.filter {
            it.x.isFinite() && it.y.isFinite() && it.radius.isFinite() &&
                it.radius >= 2f && it.x >= table.left && it.x <= table.right &&
                it.y >= table.top && it.y <= table.bottom
        }
        if (balls.isEmpty()) return emptyList()

        val cue = Point(cueX, cueY)
        val radii = balls.map { it.radius }.sorted()
        val ballRadius = radii[radii.size / 2].coerceIn(3f, min(width, height) * 0.06f)
        val targets = balls.filter { distance(cue, Point(it.x, it.y)) > ballRadius * 1.35f }
        if (targets.isEmpty()) return emptyList()

        val insetX = (ballRadius * 0.65f).coerceAtMost(width * 0.025f)
        val insetY = (ballRadius * 0.65f).coerceAtMost(height * 0.025f)
        val cx = (table.left + table.right) * 0.5f
        val pockets = listOf(
            Point(table.left + insetX, table.top + insetY),
            Point(cx, table.top + insetY),
            Point(table.right - insetX, table.top + insetY),
            Point(table.left + insetX, table.bottom - insetY),
            Point(cx, table.bottom - insetY),
            Point(table.right - insetX, table.bottom - insetY)
        )

        val candidates = ArrayList<Guide>()
        for (ball in targets) {
            val target = Point(ball.x, ball.y)
            for (pocket in pockets) {
                val objectLength = distance(target, pocket)
                if (objectLength < ballRadius) continue
                val ux = (pocket.x - target.x) / objectLength
                val uy = (pocket.y - target.y) / objectLength
                val contact = ballRadius + ball.radius.coerceAtLeast(ballRadius * 0.65f)
                val rawGhost = Point(target.x - ux * contact, target.y - uy * contact)
                val ghost = Point(
                    rawGhost.x.coerceIn(table.left + ballRadius, table.right - ballRadius),
                    rawGhost.y.coerceIn(table.top + ballRadius, table.bottom - ballRadius)
                )
                val cueLength = distance(cue, ghost)
                val approach = atan2(ghost.y - cue.y, ghost.x - cue.x)
                val objectAngle = atan2(pocket.y - target.y, pocket.x - target.x)
                val cut = abs(normalizeAngle(approach - objectAngle))
                val cueBlock = blocked(cue, ghost, balls, ballRadius, target, cue)
                val objectBlock = blocked(target, pocket, balls, ball.radius, target, cue)
                val obstaclePenalty = (if (cueBlock) ballRadius * 7f else 0f) +
                    (if (objectBlock) ballRadius * 7f else 0f)
                val score = cueLength + objectLength + cut * ballRadius * 1.8f + obstaclePenalty
                candidates.add(
                    Guide(cue.x, cue.y, target.x, target.y, ghost.x, ghost.y,
                        pocket.x, pocket.y, (ballRadius + ball.radius) * 0.5f,
                        score = score)
                )
            }
        }
        // Keep the best pocket route for each distinct target ball. This avoids
        // drawing six overlapping alternatives for one ball while allowing
        // several independently detected balls to have visible guide lines.
        val bestPerTarget = candidates
            .sortedBy { it.score }
            .distinctBy { "${it.targetX.toInt()}:${it.targetY.toInt()}" }
        return bestPerTarget.take(limit)
    }

    private fun blocked(
        start: Point, end: Point, balls: List<Ball>, movingRadius: Float,
        target: Point, cue: Point
    ): Boolean = balls.any { ball ->
        val p = Point(ball.x, ball.y)
        if (distance(p, target) < movingRadius * 1.15f ||
            distance(p, cue) < movingRadius * 1.15f) false
        else pointSegmentDistance(p, start, end) <
            (movingRadius + ball.radius) * 0.72f
    }

    private fun distance(a: Point, b: Point): Float = hypot(a.x - b.x, a.y - b.y)

    private fun pointSegmentDistance(p: Point, a: Point, b: Point): Float {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val len2 = dx * dx + dy * dy
        if (len2 <= 0.0001f) return distance(p, a)
        val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / len2).coerceIn(0f, 1f)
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
