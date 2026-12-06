package com.example.poolaimassist

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.max

/**
 * 2-D shot planner for screen-space billiards.
 *
 * Produces direct and one-cushion bank candidates. Candidate ranking is a
 * deterministic heuristic, not a trained machine-learning model. Coordinates
 * and pocket positions must be calibrated to the actual table image.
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
     * Returns up to [limit] ranked candidates. Each target ball is tested
     * against six pocket mouths, both directly and with a single cushion bank.
     */
    fun calculateAll(
        cueX: Float,
        cueY: Float,
        detected: List<Ball>,
        table: Table,
        limit: Int = 12
    ): List<Guide> {
        if (!cueX.isFinite() || !cueY.isFinite() || limit <= 0) return emptyList()
        val width = table.right - table.left
        val height = table.bottom - table.top
        if (width <= 0f || height <= 0f) return emptyList()

        val balls = detected.filter {
            it.x.isFinite() && it.y.isFinite() && it.radius.isFinite() && it.radius > 1f &&
                it.x in table.left..table.right && it.y in table.top..table.bottom
        }
        if (balls.isEmpty()) return emptyList()

        val cue = Point(cueX, cueY)
        val radius = balls.map { it.radius }.sorted()[balls.size / 2]
            .coerceIn(5f, min(width, height) * 0.04f)
        val targets = balls.filter { distance(cue, Point(it.x, it.y)) > radius * 1.5f }
        if (targets.isEmpty()) return emptyList()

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

        val candidates = ArrayList<Guide>()
        for (targetBall in targets) {
            val target = Point(targetBall.x, targetBall.y)
            for (pocket in pockets) {
                addCandidate(candidates, cue, target, pocket, null, balls, table, radius)
                for (rail in 0..3) {
                    val mirrored = mirror(pocket, table, rail)
                    val bank = intersectionWithRail(target, mirrored, table, rail) ?: continue
                    if (!insideRailSegment(bank, table, rail, radius)) continue
                    addCandidate(candidates, cue, target, pocket, bank, balls, table, radius)
                }
            }
        }

        return candidates
            .sortedBy { it.score }
            .distinctBy {
                listOf(
                    (it.targetX / (radius * 0.7f)).toInt(),
                    (it.targetY / (radius * 0.7f)).toInt(),
                    (it.pocketX / (radius * 1.5f)).toInt(),
                    if (it.isBankShot) 1 else 0
                )
            }
            .take(limit)
    }

    private fun addCandidate(
        out: MutableList<Guide>,
        cue: Point,
        target: Point,
        pocket: Point,
        bank: Point?,
        balls: List<Ball>,
        table: Table,
        radius: Float
    ) {
        val aimPoint = bank ?: pocket
        val objectLength = distance(target, aimPoint)
        if (objectLength < radius * 2f) return

        val ux = (aimPoint.x - target.x) / objectLength
        val uy = (aimPoint.y - target.y) / objectLength
        val ghost = Point(target.x - ux * radius * 2f, target.y - uy * radius * 2f)
        if (ghost.x < table.left + radius || ghost.x > table.right - radius ||
            ghost.y < table.top + radius || ghost.y > table.bottom - radius) return

        val cueLength = distance(cue, ghost)
        if (cueLength < radius) return

        if (isBlocked(cue, ghost, balls, radius, target)) return
        if (bank == null) {
            if (isBlocked(target, pocket, balls, radius, target)) return
        } else {
            if (isBlocked(target, bank, balls, radius, target)) return
            if (isBlocked(bank, pocket, balls, radius, target)) return
        }

        val cueAngle = kotlin.math.atan2(ghost.y - cue.y, ghost.x - cue.x)
        val objectAngle = kotlin.math.atan2(aimPoint.y - target.y, aimPoint.x - target.x)
        val cutAngle = abs(normalizeAngle(cueAngle - objectAngle))
        val travel = cueLength + distance(target, bank ?: pocket)
        val bankPenalty = if (bank == null) 0f else radius * 2.2f
        // Heuristic ranking: shorter paths, thinner cuts and bank complexity cost more.
        val score = travel + cutAngle * radius * 5f + bankPenalty
        out.add(
            Guide(
                cue.x, cue.y, target.x, target.y, ghost.x, ghost.y,
                pocket.x, pocket.y, radius,
                bank?.x, bank?.y, score
            )
        )
    }

    private fun isBlocked(
        start: Point,
        end: Point,
        balls: List<Ball>,
        radius: Float,
        target: Point
    ): Boolean = balls.any { ball ->
        val p = Point(ball.x, ball.y)
        distance(p, target) > radius * 1.5f &&
            distance(p, start) > radius * 1.5f &&
            distance(p, end) > radius * 1.5f &&
            pointSegmentDistance(p, start, end) < radius * 1.9f
    }

    // rail: 0 top, 1 right, 2 bottom, 3 left
    private fun mirror(p: Point, t: Table, rail: Int): Point = when (rail) {
        0 -> Point(p.x, 2f * t.top - p.y)
        1 -> Point(2f * t.right - p.x, p.y)
        2 -> Point(p.x, 2f * t.bottom - p.y)
        else -> Point(2f * t.left - p.x, p.y)
    }

    private fun intersectionWithRail(start: Point, end: Point, t: Table, rail: Int): Point? {
        val dx = end.x - start.x
        val dy = end.y - start.y
        return when (rail) {
            0, 2 -> {
                if (abs(dy) < 0.0001f) null else {
                    val y = if (rail == 0) t.top else t.bottom
                    val k = (y - start.y) / dy
                    if (k <= 0f || k >= 1f) null else Point(start.x + k * dx, y)
                }
            }
            else -> {
                if (abs(dx) < 0.0001f) null else {
                    val x = if (rail == 1) t.right else t.left
                    val k = (x - start.x) / dx
                    if (k <= 0f || k >= 1f) null else Point(x, start.y + k * dy)
                }
            }
        }
    }

    private fun insideRailSegment(p: Point, t: Table, rail: Int, r: Float): Boolean =
        when (rail) {
            0, 2 -> p.x >= t.left + r * 2f && p.x <= t.right - r * 2f
            else -> p.y >= t.top + r * 2f && p.y <= t.bottom - r * 2f
        }

    private fun distance(a: Point, b: Point): Float = hypot(a.x - b.x, a.y - b.y)

    private fun pointSegmentDistance(p: Point, a: Point, b: Point): Float {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val lengthSquared = dx * dx + dy * dy
        if (lengthSquared <= 0.0001f) return distance(p, a)
        val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / lengthSquared).coerceIn(0f, 1f)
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
