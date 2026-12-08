package com.example.poolaimassist

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min

/**
 * Conservative screen-space pool shot planner.
 *
 * It intentionally returns only direct-pocket shots. Bank shots are disabled
 * until the table rails and pocket mouths can be calibrated reliably from the
 * captured game image. A missing guide is safer than a misleading random line.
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

    /**
     * Selects the most plausible direct shot to one of the six pockets.
     * [limit] is retained for API compatibility; the overlay should request one.
     */
    fun calculateAll(
        cueX: Float,
        cueY: Float,
        detected: List<Ball>,
        table: Table,
        limit: Int = 1
    ): List<Guide> {
        if (!cueX.isFinite() || !cueY.isFinite() || limit <= 0) return emptyList()

        val width = table.right - table.left
        val height = table.bottom - table.top
        if (!width.isFinite() || !height.isFinite() ||
            width <= 0f || height <= 0f
        ) return emptyList()

        val balls = detected.filter {
            it.x.isFinite() && it.y.isFinite() &&
                it.radius.isFinite() && it.radius in 2f..min(width, height) * 0.08f &&
                it.x in table.left..table.right &&
                it.y in table.top..table.bottom
        }
        if (balls.isEmpty()) return emptyList()

        val cue = Point(cueX, cueY)
        val medianRadius = balls.map { it.radius }.sorted()[balls.size / 2]
            .coerceIn(4f, min(width, height) * 0.04f)

        // Remove the white cue ball and any duplicate detection close to it.
        val targets = balls.filter {
            distance(cue, Point(it.x, it.y)) > medianRadius * 2.2f
        }
        if (targets.isEmpty()) return emptyList()

        // Approximate pocket centers just inside the playable cloth boundary.
        val pocketInsetX = (medianRadius * 1.15f).coerceAtMost(width * 0.04f)
        val pocketInsetY = (medianRadius * 1.15f).coerceAtMost(height * 0.04f)
        val centerX = (table.left + table.right) * 0.5f
        val pockets = listOf(
            Point(table.left + pocketInsetX, table.top + pocketInsetY),
            Point(centerX, table.top + pocketInsetY),
            Point(table.right - pocketInsetX, table.top + pocketInsetY),
            Point(table.left + pocketInsetX, table.bottom - pocketInsetY),
            Point(centerX, table.bottom - pocketInsetY),
            Point(table.right - pocketInsetX, table.bottom - pocketInsetY)
        )

        val candidates = ArrayList<Guide>()
        for (targetBall in targets) {
            val target = Point(targetBall.x, targetBall.y)
            for (pocket in pockets) {
                addDirectCandidate(
                    candidates, cue, target, pocket,
                    medianRadius, targetBall.radius, balls, table
                )
            }
        }

        return candidates.sortedBy { it.score }.take(limit)
    }

    private fun addDirectCandidate(
        out: MutableList<Guide>,
        cue: Point,
        target: Point,
        pocket: Point,
        cueRadius: Float,
        targetRadius: Float,
        balls: List<Ball>,
        table: Table
    ) {
        val objectLength = distance(target, pocket)
        if (objectLength < cueRadius * 2.5f) return

        // The cue ball's center must contact the target one combined diameter
        // behind it, opposite the target-to-pocket direction.
        val ux = (pocket.x - target.x) / objectLength
        val uy = (pocket.y - target.y) / objectLength
        val contactDistance = cueRadius + targetRadius
        val ghost = Point(
            target.x - ux * contactDistance,
            target.y - uy * contactDistance
        )

        if (ghost.x !in (table.left + cueRadius)..(table.right - cueRadius) ||
            ghost.y !in (table.top + cueRadius)..(table.bottom - cueRadius)
        ) return

        val cueLength = distance(cue, ghost)
        if (cueLength < cueRadius * 0.65f) return

        // A very thin cut is too sensitive to imperfect screen detection.
        val approachAngle = atan2(ghost.y - cue.y, ghost.x - cue.x)
        val objectAngle = atan2(pocket.y - target.y, pocket.x - target.x)
        val cutAngle = abs(normalizeAngle(approachAngle - objectAngle))
        if (cutAngle > MAX_CUT_ANGLE) return

        // Reject paths that pass through another detected ball.
        if (isBlocked(cue, ghost, balls, cueRadius, target, cue)) return
        if (isBlocked(target, pocket, balls, targetRadius, target, cue)) return

        // Favor a clear, reasonably straight shot. Penalize extreme cuts and
        // very long travel so the selected line is stable between frames.
        val totalTravel = cueLength + objectLength
        val score = totalTravel +
            cutAngle * cueRadius * CUT_ANGLE_WEIGHT +
            if (cueLength < cueRadius * 2f) -cueRadius * 0.35f else 0f

        out.add(
            Guide(
                cue.x, cue.y,
                target.x, target.y,
                ghost.x, ghost.y,
                pocket.x, pocket.y,
                (cueRadius + targetRadius) * 0.5f,
                score = score
            )
        )
    }

    private fun isBlocked(
        start: Point,
        end: Point,
        balls: List<Ball>,
        movingRadius: Float,
        target: Point,
        cue: Point
    ): Boolean {
        return balls.any { ball ->
            val center = Point(ball.x, ball.y)
            val isTarget = distance(center, target) < movingRadius * 1.1f
            val isCue = distance(center, cue) < movingRadius * 1.1f
            if (isTarget || isCue) {
                false
            } else {
                val requiredClearance = (movingRadius + ball.radius) * 0.88f
                pointSegmentDistance(center, start, end) < requiredClearance
            }
        }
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
        return hypot(
            p.x - (a.x + t * dx),
            p.y - (a.y + t * dy)
        )
    }

    private fun normalizeAngle(angle: Float): Float {
        var value = angle
        val pi = Math.PI.toFloat()
        val twoPi = (2.0 * Math.PI).toFloat()
        while (value > pi) value -= twoPi
        while (value < -pi) value += twoPi
        return value
    }

    private const val MAX_CUT_ANGLE = 1.30f // about 74.5 degrees
    private const val CUT_ANGLE_WEIGHT = 4.5f
}
