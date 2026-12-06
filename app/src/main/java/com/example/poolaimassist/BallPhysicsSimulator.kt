package com.example.poolaimassist

import kotlin.math.hypot
import kotlin.math.max

/**
 * Approximate 2-D pool-shot simulator. Coordinates and velocities are in
 * table-screen pixels and pixels/second. Spin and cloth anisotropy are omitted.
 */
internal object BallPhysicsSimulator {
    data class Ball(val id: Int, val x: Float, val y: Float, val radius: Float)
    data class Table(val left: Float, val top: Float, val right: Float, val bottom: Float)
    data class Pocket(val x: Float, val y: Float, val captureRadius: Float)
    data class Config(
        val friction: Float = 95f,
        val railRestitution: Float = 0.82f,
        val ballRestitution: Float = 0.96f,
        val stopSpeed: Float = 7f,
        val stepSeconds: Float = 1f / 120f,
        val maxSeconds: Float = 12f
    )
    data class BallPath(
        val id: Int,
        val points: List<Pair<Float, Float>>,
        val stopX: Float,
        val stopY: Float,
        val pocketed: Boolean
    )
    data class Result(val paths: List<BallPath>, val simulatedSeconds: Float, val settled: Boolean)

    private data class Body(
        val id: Int, var x: Float, var y: Float, val radius: Float,
        var vx: Float, var vy: Float, var pocketed: Boolean = false,
        val points: MutableList<Pair<Float, Float>> = mutableListOf()
    )

    fun simulate(
        balls: List<Ball>, cueBallId: Int, cueVelocityX: Float, cueVelocityY: Float,
        table: Table, pockets: List<Pocket>, config: Config = Config()
    ): Result {
        val dt = config.stepSeconds.coerceIn(1f / 500f, 1f / 30f)
        if (balls.isEmpty() || balls.none { it.id == cueBallId } ||
            !cueVelocityX.isFinite() || !cueVelocityY.isFinite() ||
            table.right <= table.left || table.bottom <= table.top || config.maxSeconds <= 0f
        ) return Result(emptyList(), 0f, true)

        val bodies = balls.filter {
            it.x.isFinite() && it.y.isFinite() && it.radius.isFinite() && it.radius > 0f
        }.distinctBy { it.id }.map {
            Body(it.id, it.x, it.y, it.radius,
                if (it.id == cueBallId) cueVelocityX else 0f,
                if (it.id == cueBallId) cueVelocityY else 0f
            ).also { body -> body.points.add(body.x to body.y) }
        }
        if (bodies.none { it.id == cueBallId }) return Result(emptyList(), 0f, true)

        val maxSteps = (config.maxSeconds / dt).toInt().coerceAtLeast(1)
        var elapsed = 0f
        var settled = false
        for (step in 1..maxSteps) {
            for (body in bodies) {
                if (body.pocketed) continue
                val speed = hypot(body.vx, body.vy)
                if (speed > 0f) {
                    val next = max(0f, speed - max(0f, config.friction) * dt)
                    body.vx *= next / speed
                    body.vy *= next / speed
                }
                body.x += body.vx * dt
                body.y += body.vy * dt
                rails(body, table, config.railRestitution)
                if (pockets.any { hypot(body.x - it.x, body.y - it.y) <= it.captureRadius }) {
                    body.pocketed = true
                    body.vx = 0f
                    body.vy = 0f
                }
            }
            repeat(3) {
                for (i in bodies.indices) for (j in i + 1 until bodies.size) {
                    val a = bodies[i]
                    val b = bodies[j]
                    if (!a.pocketed && !b.pocketed) collide(a, b, config.ballRestitution)
                }
            }
            if (step % 3 == 0) bodies.filter { !it.pocketed }.forEach {
                it.points.add(it.x to it.y)
            }
            elapsed = step * dt
            if (bodies.all { it.pocketed || hypot(it.vx, it.vy) < config.stopSpeed }) {
                settled = true
                break
            }
        }
        val paths = bodies.map {
            if (!it.pocketed && it.points.lastOrNull() != (it.x to it.y)) it.points.add(it.x to it.y)
            BallPath(it.id, it.points.toList(), it.x, it.y, it.pocketed)
        }
        return Result(paths, elapsed, settled)
    }

    private fun rails(b: Body, t: Table, restitution: Float) {
        val e = restitution.coerceIn(0f, 1f)
        val l = t.left + b.radius; val r = t.right - b.radius
        val top = t.top + b.radius; val bottom = t.bottom - b.radius
        if (b.x < l) { b.x = l; if (b.vx < 0f) b.vx = -b.vx * e }
        if (b.x > r) { b.x = r; if (b.vx > 0f) b.vx = -b.vx * e }
        if (b.y < top) { b.y = top; if (b.vy < 0f) b.vy = -b.vy * e }
        if (b.y > bottom) { b.y = bottom; if (b.vy > 0f) b.vy = -b.vy * e }
    }

    private fun collide(a: Body, b: Body, restitution: Float) {
        val dx = b.x - a.x; val dy = b.y - a.y
        val distance = hypot(dx, dy); val minimum = a.radius + b.radius
        if (distance <= 0f || distance >= minimum) return
        val nx = dx / distance; val ny = dy / distance
        val overlap = minimum - distance
        a.x -= nx * overlap * 0.5f; a.y -= ny * overlap * 0.5f
        b.x += nx * overlap * 0.5f; b.y += ny * overlap * 0.5f
        val relative = (a.vx - b.vx) * nx + (a.vy - b.vy) * ny
        if (relative <= 0f) return
        val impulse = (1f + restitution.coerceIn(0f, 1f)) * relative * 0.5f
        a.vx -= impulse * nx; a.vy -= impulse * ny
        b.vx += impulse * nx; b.vy += impulse * ny
    }
}
