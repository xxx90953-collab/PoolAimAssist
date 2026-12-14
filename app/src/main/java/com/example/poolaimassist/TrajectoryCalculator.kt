package com.example.poolaimassist

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.max

/**
 * Screen-space shot planner. It uses exact ray/circle contact and an unfolded
 * rectangular table to generate direct and multi-cushion object-ball routes.
 */
internal object TrajectoryCalculator {
    data class Ball(val x: Float, val y: Float, val radius: Float)
    data class Table(val left: Float, val top: Float, val right: Float, val bottom: Float)
    data class AimPrediction(
        val hitX: Float, val hitY: Float,
        val targetDirX: Float, val targetDirY: Float,
        val cueDeflectX: Float, val cueDeflectY: Float,
        val hitBall: Boolean,
        val targetX: Float? = null, val targetY: Float? = null
    )
    data class Guide(
        val cueX: Float, val cueY: Float,
        val targetX: Float, val targetY: Float,
        val ghostX: Float, val ghostY: Float,
        val pocketX: Float, val pocketY: Float,
        val radius: Float,
        val bankX: Float? = null,
        val bankY: Float? = null,
        val score: Float = Float.POSITIVE_INFINITY,
        val bankPoints: List<Pair<Float, Float>> = emptyList(),
        val cutAngleDegrees: Float = Float.NaN,
        val tangentEndX: Float? = null,
        val tangentEndY: Float? = null
    ) {
        val isBankShot: Boolean get() = bankPoints.isNotEmpty() || (bankX != null && bankY != null)
    }

    private data class Point(val x: Float, val y: Float)
    private data class ObjectRoute(val points: List<Point>, val rebounds: Int)

    fun predictShot(
        cueX: Float, cueY: Float, cueRadius: Float,
        dirX: Float, dirY: Float, balls: List<Ball>,
        maxDistance: Float = 1500f
    ): AimPrediction {
        val length = hypot(dirX, dirY)
        if (!cueX.isFinite() || !cueY.isFinite() || !cueRadius.isFinite() ||
            cueRadius <= 0f || !length.isFinite() || length <= 0.0001f ||
            !maxDistance.isFinite() || maxDistance <= 0f
        ) return AimPrediction(cueX, cueY, 0f, 0f, 0f, 0f, false)

        val ux = dirX / length
        val uy = dirY / length
        var nearest = Float.POSITIVE_INFINITY
        var hit: Ball? = null
        for (target in balls) {
            if (!target.x.isFinite() || !target.y.isFinite() ||
                !target.radius.isFinite() || target.radius <= 0f) continue
            val ox = cueX - target.x
            val oy = cueY - target.y
            val expanded = cueRadius + target.radius
            val b = 2f * (ox * ux + oy * uy)
            val c = ox * ox + oy * oy - expanded * expanded
            val discriminant = b * b - 4f * c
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
        if (hit == null) return AimPrediction(
            cueX + ux * maxDistance, cueY + uy * maxDistance,
            0f, 0f, 0f, 0f, false
        )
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
        return AimPrediction(hitX, hitY, nx, ny, ux - dot * nx, uy - dot * ny,
            true, hit.x, hit.y)
    }

    fun calculate(cueX: Float, cueY: Float, detected: List<Ball>, table: Table): Guide? =
        calculateAll(cueX, cueY, detected, table, 1).firstOrNull()

    fun calculateAll(
        cueX: Float, cueY: Float, detected: List<Ball>, table: Table,
        limit: Int = 1, maxCushionRebounds: Int = 3
    ): List<Guide> {
        val width = table.right - table.left
        val height = table.bottom - table.top
        if (!cueX.isFinite() || !cueY.isFinite() || width <= 0f ||
            height <= 0f || limit <= 0 || maxCushionRebounds < 0
        ) return emptyList()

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
        val centerX = (table.left + table.right) * 0.5f
        val pockets = listOf(
            Point(table.left + insetX, table.top + insetY),
            Point(centerX, table.top + insetY),
            Point(table.right - insetX, table.top + insetY),
            Point(table.left + insetX, table.bottom - insetY),
            Point(centerX, table.bottom - insetY),
            Point(table.right - insetX, table.bottom - insetY)
        )

        val candidates = ArrayList<Guide>()
        for (ball in targets) {
            val target = Point(ball.x, ball.y)
            for (pocket in pockets) {
                val routes = buildObjectRoutes(target, pocket, ball.radius, table,
                    maxCushionRebounds.coerceIn(0, 4))
                for (route in routes) {
                    addRouteCandidate(candidates, cue, target, pocket, ball, balls,
                        ballRadius, table, route)
                }
            }
        }

        // Keep distinct pocket and cushion routes for the same object ball.
        // Deduplicating by target alone silently discarded every bank-shot guide
        // whenever a cheaper direct route to that ball was also available.
        return candidates.sortedBy { it.score }
            .distinctBy { guide ->
                val banks = guide.bankPoints.joinToString("|") { (x, y) ->
                    "${x.toInt()},${y.toInt()}"
                }
                "${guide.targetX.toInt()}:${guide.targetY.toInt()}:" +
                    "${guide.pocketX.toInt()}:${guide.pocketY.toInt()}:$banks"
            }
            .take(limit)
    }

    /**
     * Reflects the pocket into neighbouring mirrored table tiles. A straight
     * line in the unfolded plane maps to a path with any number of rail bounces.
     */
    private fun buildObjectRoutes(
        start: Point, pocket: Point, radius: Float, table: Table, maxBanks: Int
    ): List<ObjectRoute> {
        val left = table.left + radius
        val right = table.right - radius
        val top = table.top + radius
        val bottom = table.bottom - radius
        val w = right - left
        val h = bottom - top
        if (w <= 0f || h <= 0f) return emptyList()

        fun image(value: Float, low: Float, span: Float, tile: Int): Float {
            val local = value - low
            return low + tile * span + if (tile % 2 == 0) local else span - local
        }
        fun fold(value: Float, low: Float, span: Float): Float {
            val rawTile = floor((value - low) / span).toInt()
            val local = value - (low + rawTile * span)
            return if (rawTile % 2 == 0) low + local else low + span - local
        }

        val routes = ArrayList<ObjectRoute>()
        for (tileX in -maxBanks..maxBanks) {
            for (tileY in -maxBanks..maxBanks) {
                val imagePocket = Point(
                    image(pocket.x, left, w, tileX),
                    image(pocket.y, top, h, tileY)
                )
                val dx = imagePocket.x - start.x
                val dy = imagePocket.y - start.y
                val length = hypot(dx, dy)
                if (length <= 0.001f) continue

                val crossings = ArrayList<Pair<Float, Point>>()
                if (abs(dx) > 0.00001f) {
                    val minTile = floor((min(start.x, imagePocket.x) - left) / w).toInt()
                    val maxTile = floor((max(start.x, imagePocket.x) - left) / w).toInt()
                    for (k in minTile..maxTile) {
                        val boundary = left + k * w
                        val t = (boundary - start.x) / dx
                        if (t > 0.0001f && t < 0.9999f) {
                            val y = start.y + dy * t
                            val railX = if (k % 2 == 0) left else right
                            crossings.add(t to Point(railX, fold(y, top, h)))
                        }
                    }
                }
                if (abs(dy) > 0.00001f) {
                    val minTile = floor((min(start.y, imagePocket.y) - top) / h).toInt()
                    val maxTile = floor((max(start.y, imagePocket.y) - top) / h).toInt()
                    for (k in minTile..maxTile) {
                        val boundary = top + k * h
                        val t = (boundary - start.y) / dy
                        if (t > 0.0001f && t < 0.9999f) {
                            val x = start.x + dx * t
                            val railY = if (k % 2 == 0) top else bottom
                            crossings.add(t to Point(fold(x, left, w), railY))
                        }
                    }
                }

                val ordered = crossings.sortedBy { it.first }
                val points = ArrayList<Point>()
                points.add(start)
                for ((_, p) in ordered) {
                    if ((points.lastOrNull()?.let { distance(it, p) } ?: 100f) > radius * 0.4f) {
                        points.add(p)
                    }
                }
                points.add(pocket)
                val banks = points.size - 2
                if (banks > maxBanks) continue
                if (points.zipWithNext().any { (a, b) -> distance(a, b) < radius * 1.2f }) continue
                val signature = points.drop(1).dropLast(1).joinToString("|") {
                    "${it.x.toInt()},${it.y.toInt()}"
                }
                if (routes.none {
                    it.points.drop(1).dropLast(1).joinToString("|") { p ->
                        "${p.x.toInt()},${p.y.toInt()}"
                    } == signature
                }) routes.add(ObjectRoute(points, banks))
            }
        }
        return routes
    }

    private fun addRouteCandidate(
        candidates: MutableList<Guide>,
        cue: Point,
        target: Point,
        pocket: Point,
        ball: Ball,
        balls: List<Ball>,
        cueRadius: Float,
        table: Table,
        route: ObjectRoute
    ) {
        val firstEnd = route.points.getOrNull(1) ?: return
        val objectLength = route.points.zipWithNext().sumOf { (a, b) ->
            distance(a, b).toDouble()
        }.toFloat()
        if (objectLength < cueRadius) return

        val objectDx = firstEnd.x - target.x
        val objectDy = firstEnd.y - target.y
        val firstLength = hypot(objectDx, objectDy)
        if (firstLength <= 0.001f) return
        val ux = objectDx / firstLength
        val uy = objectDy / firstLength
        val contact = cueRadius + ball.radius.coerceAtLeast(cueRadius * 0.65f)
        val ghost = Point(
            (target.x - ux * contact).coerceIn(table.left + cueRadius, table.right - cueRadius),
            (target.y - uy * contact).coerceIn(table.top + cueRadius, table.bottom - cueRadius)
        )
        val cueLength = distance(cue, ghost)
        val cueDx = ghost.x - cue.x
        val cueDy = ghost.y - cue.y
        val cueDirLength = hypot(cueDx, cueDy)
        if (cueDirLength <= 0.001f) return

        val cueBlocked = blocked(cue, ghost, balls, cueRadius, target, cue)
        val objectBlocked = route.points.zipWithNext().any { (a, b) ->
            blocked(a, b, balls, ball.radius, target, cue)
        }
        val prediction = predictShot(cue.x, cue.y, cueRadius,
            cueDx / cueDirLength, cueDy / cueDirLength, balls,
            (cueLength + cueRadius * 2f).coerceAtLeast(cueRadius))
        val predictedTargetMiss = !prediction.hitBall ||
            prediction.targetX == null || prediction.targetY == null ||
            distance(Point(prediction.targetX, prediction.targetY), target) > ball.radius * 0.8f

        // Keep obstructed routes visible but strongly rank them below clear routes.
        val obstructionPenalty = (if (cueBlocked) cueRadius * 12f else 0f) +
            (if (objectBlocked) cueRadius * 12f else 0f) +
            (if (predictedTargetMiss) cueRadius * 8f else 0f)
        val cutPenalty = abs(
            (cueDy / cueDirLength) * uy - (cueDx / cueDirLength) * ux
        ) * cueRadius * 1.2f
        val bankPenalty = route.rebounds * cueRadius * 0.9f
        val score = cueLength + objectLength + obstructionPenalty + cutPenalty + bankPenalty
        val bankPoints = route.points.drop(1).dropLast(1).map { it.x to it.y }
        // Cut angle is the angle between cue travel and the object-ball route.
        // The tangent guide is perpendicular to the object-ball direction,
        // matching the 90-degree stun reference in the supplied trainer code.
        val aimUx = cueDx / cueDirLength
        val aimUy = cueDy / cueDirLength
        val dot = (aimUx * ux + aimUy * uy).coerceIn(-1f, 1f)
        val cutAngle = Math.toDegrees(kotlin.math.acos(dot).toDouble()).toFloat()
        var tangentX = -uy
        var tangentY = ux
        if (tangentX * aimUx + tangentY * aimUy < 0f) {
            tangentX = -tangentX
            tangentY = -tangentY
        }
        val tangentLength = cueRadius * 7f
        val tangentEndX = ghost.x + tangentX * tangentLength
        val tangentEndY = ghost.y + tangentY * tangentLength

        candidates.add(
            Guide(
                cue.x, cue.y, target.x, target.y, ghost.x, ghost.y,
                pocket.x, pocket.y, (cueRadius + ball.radius) * 0.5f,
                bankX = bankPoints.firstOrNull()?.first,
                bankY = bankPoints.firstOrNull()?.second,
                score = score,
                bankPoints = bankPoints,
                cutAngleDegrees = cutAngle,
                tangentEndX = tangentEndX,
                tangentEndY = tangentEndY
            )
        )
    }

    private fun blocked(
        start: Point, end: Point, balls: List<Ball>, movingRadius: Float,
        target: Point, cue: Point
    ): Boolean = balls.any { ball ->
        val p = Point(ball.x, ball.y)
        if (distance(p, target) < movingRadius * 1.15f ||
            distance(p, cue) < movingRadius * 1.15f
        ) false else pointSegmentDistance(p, start, end) <
            (movingRadius + ball.radius) * 0.72f
    }

    private fun distance(a: Point, b: Point): Float = hypot(a.x - b.x, a.y - b.y)

    private fun pointSegmentDistance(p: Point, a: Point, b: Point): Float {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val lengthSquared = dx * dx + dy * dy
        if (lengthSquared <= 0.0001f) return distance(p, a)
        val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / lengthSquared)
            .coerceIn(0f, 1f)
        return hypot(p.x - (a.x + t * dx), p.y - (a.y + t * dy))
    }
}
