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
    data class AimPrediction(
        val hitX: Float,
        val hitY: Float,
        val targetDirX: Float,
        val targetDirY: Float,
        val cueDeflectX: Float,
        val cueDeflectY: Float,
        val hitBall: Boolean,
        val targetX: Float? = null,
        val targetY: Float? = null
    )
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

    /**
     * Finds the first ball touched by the cue-ball center along a normalized
     * ray. Uses an analytic ray/circle intersection rather than 2px stepping,
     * so contact points remain stable at different screen resolutions.
     */
    fun predictShot(
        cueX: Float,
        cueY: Float,
        cueRadius: Float,
        dirX: Float,
        dirY: Float,
        balls: List<Ball>,
        maxDistance: Float = 1500f
    ): AimPrediction {
        val directionLength = hypot(dirX, dirY)
        if (!cueX.isFinite() || !cueY.isFinite() || !cueRadius.isFinite() ||
            cueRadius <= 0f || !directionLength.isFinite() || directionLength <= 0.0001f ||
            !maxDistance.isFinite() || maxDistance <= 0f
        ) return AimPrediction(cueX, cueY, 0f, 0f, 0f, 0f, false)

        val ux = dirX / directionLength
        val uy = dirY / directionLength
        var nearest = Float.POSITIVE_INFINITY
        var hit: Ball? = null
        for (target in balls) {
            if (!target.x.isFinite() || !target.y.isFinite() ||
                !target.radius.isFinite() || target.radius <= 0f
            ) continue
            val ox = cueX - target.x
            val oy = cueY - target.y
            val radius = cueRadius + target.radius
            val b = 2f * (ox * ux + oy * uy)
            val cc = ox * ox + oy * oy - radius * radius
            val discriminant = b * b - 4f * cc
            if (discriminant < 0f) continue
            val root = kotlin.math.sqrt(discriminant)
            val t1 = (-b - root) * 0.5f
            val t2 = (-b + root) * 0.5f
            val t = when {
                t1 > 0.001f -> t1
                t2 > 0.001f -> t2
                else -> continue
            }
            if (t < nearest && t <= maxDistance) {
                nearest = t
                hit = target
            }
        }

        if (hit == null) {
            return AimPrediction(
                cueX + ux * maxDistance, cueY + uy * maxDistance,
                0f, 0f, 0f, 0f, false
            )
        }
        val hitX = cueX + ux * nearest
        val hitY = cueY + uy * nearest
        val nxRaw = hit.x - hitX
        val nyRaw = hit.y - hitY
        val normalLength = hypot(nxRaw, nyRaw)
        if (normalLength <= 0.0001f) {
            return AimPrediction(hitX, hitY, 0f, 0f, 0f, 0f, true, hit.x, hit.y)
        }
        val nx = nxRaw / normalLength
        val ny = nyRaw / normalLength
        val dot = ux * nx + uy * ny
        return AimPrediction(
            hitX, hitY, nx, ny,
            ux - dot * nx, uy - dot * ny,
            true, hit.x, hit.y
        )
    }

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
                addRouteCandidate(
                    candidates, cue, target, pocket, ball, balls, ballRadius,
                    table, bankPoint = null
                )

                // One-cushion bank candidates: mirror the pocket across each
                // rail, intersect the target-to-mirrored-pocket ray with that
                // rail, then validate both real path segments.
                val rails = listOf(
                    table.left + ball.radius to 0,
                    table.right - ball.radius to 1,
                    table.top + ball.radius to 2,
                    table.bottom - ball.radius to 3
                )
                for ((rail, side) in rails) {
                    val mirrored = when (side) {
                        0 -> Point(2f * rail - pocket.x, pocket.y)
                        1 -> Point(2f * rail - pocket.x, pocket.y)
                        2 -> Point(pocket.x, 2f * rail - pocket.y)
                        else -> Point(pocket.x, 2f * rail - pocket.y)
                    }
                    val dx = mirrored.x - target.x
                    val dy = mirrored.y - target.y
                    val t = when (side) {
                        0, 1 -> if (abs(dx) < 0.0001f) Float.NaN else (rail - target.x) / dx
                        else -> if (abs(dy) < 0.0001f) Float.NaN else (rail - target.y) / dy
                    }
                    if (!t.isFinite() || t <= 0f || t >= 1f) continue
                    val hit = Point(target.x + dx * t, target.y + dy * t)
                    val inside = when (side) {
                        0, 1 -> hit.y > table.top + ball.radius * 2f &&
                            hit.y < table.bottom - ball.radius * 2f
                        else -> hit.x > table.left + ball.radius * 2f &&
                            hit.x < table.right - ball.radius * 2f
                    }
                    if (!inside) continue
                    addRouteCandidate(
                        candidates, cue, target, pocket, ball, balls, ballRadius,
                        table, bankPoint = hit
                    )
                }
            }
        }
        // If strict obstruction/geometry scoring rejects every candidate,
        // still provide a geometrically valid direct guide for each detected
        // target. This fallback is only used when the normal planner found
        // absolutely no route; it never invents a target position.
        if (candidates.isEmpty()) {
            for (ball in targets) {
                val target = Point(ball.x, ball.y)
                val pocket = pockets.minByOrNull { distance(target, it) } ?: continue
                val dx = pocket.x - target.x
                val dy = pocket.y - target.y
                val length = hypot(dx, dy)
                if (!length.isFinite() || length <= 0.001f) continue
                val ux = dx / length
                val uy = dy / length
                val contact = ballRadius + ball.radius
                val ghost = Point(
                    (target.x - ux * contact).coerceIn(table.left + ballRadius, table.right - ballRadius),
                    (target.y - uy * contact).coerceIn(table.top + ballRadius, table.bottom - ballRadius)
                )
                candidates.add(
                    Guide(
                        cue.x, cue.y, target.x, target.y,
                        ghost.x, ghost.y, pocket.x, pocket.y,
                        (ballRadius + ball.radius) * 0.5f,
                        score = distance(cue, ghost) + length
                    )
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

    private fun addRouteCandidate(
        candidates: MutableList<Guide>,
        cue: Point,
        target: Point,
        pocket: Point,
        ball: Ball,
        balls: List<Ball>,
        ballRadius: Float,
        table: Table,
        bankPoint: Point?
    ) {
        val firstEnd = bankPoint ?: pocket
        val objectLength = distance(target, firstEnd) +
            (if (bankPoint != null) distance(bankPoint, pocket) else 0f)
        if (objectLength < ballRadius) return

        val ux = (firstEnd.x - target.x) / distance(target, firstEnd)
        val uy = (firstEnd.y - target.y) / distance(target, firstEnd)
        val contact = ballRadius + ball.radius.coerceAtLeast(ballRadius * 0.65f)
        val rawGhost = Point(target.x - ux * contact, target.y - uy * contact)
        val ghost = Point(
            rawGhost.x.coerceIn(table.left + ballRadius, table.right - ballRadius),
            rawGhost.y.coerceIn(table.top + ballRadius, table.bottom - ballRadius)
        )
        val cueLength = distance(cue, ghost)
        val cueDirX = if (cueLength > 0.0001f) (ghost.x - cue.x) / cueLength else 0f
        val cueDirY = if (cueLength > 0.0001f) (ghost.y - cue.y) / cueLength else 0f
        val prediction = predictShot(
            cue.x, cue.y, ballRadius, cueDirX, cueDirY, balls,
            (cueLength + ballRadius * 2f).coerceAtLeast(ballRadius)
        )
        val predictionMissPenalty = if (
            !prediction.hitBall || prediction.targetX == null || prediction.targetY == null ||
            distance(Point(prediction.targetX, prediction.targetY), target) > ball.radius * 0.75f
        ) ballRadius * 5f else 0f
        val approach = atan2(ghost.y - cue.y, ghost.x - cue.x)
        val objectAngle = atan2(firstEnd.y - target.y, firstEnd.x - target.x)
        val cut = abs(normalizeAngle(approach - objectAngle))
        val cueBlock = blocked(cue, ghost, balls, ballRadius, target, cue)
        val firstObjectBlock = blocked(target, firstEnd, balls, ball.radius, target, cue)
        val secondObjectBlock = bankPoint != null &&
            blocked(bankPoint, pocket, balls, ball.radius, target, cue)
        val obstaclePenalty =
            (if (cueBlock) ballRadius * 7f else 0f) +
            (if (firstObjectBlock) ballRadius * 7f else 0f) +
            (if (secondObjectBlock) ballRadius * 7f else 0f)
        // Bank routes carry a small preference penalty because cushion speed,
        // spin and pocket jaws are not yet calibrated from live game footage.
        val bankPenalty = if (bankPoint != null) ballRadius * 1.4f else 0f
        val score = cueLength + objectLength + cut * ballRadius * 1.8f +
            obstaclePenalty + bankPenalty + predictionMissPenalty

        candidates.add(
            Guide(
                cue.x, cue.y, target.x, target.y, ghost.x, ghost.y,
                pocket.x, pocket.y, (ballRadius + ball.radius) * 0.5f,
                bankX = bankPoint?.x, bankY = bankPoint?.y, score = score
            )
        )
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
