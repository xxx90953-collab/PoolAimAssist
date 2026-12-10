package com.example.poolaimassist

import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Fixed-step 2-D pool simulator with rolling/sliding friction, ball spin,
 * tangential collision impulses and repeated cushion rebounds.
 *
 * Coordinates are screen pixels; velocity is pixels/second. Spin values are
 * angular rates in radians/second. This is a calibrated-model framework:
 * live cue elevation, strike offset and game-specific cloth parameters are
 * not observable from the current screen detector.
 */
internal object BallPhysicsSimulator {
    data class Ball(
        val id: Int,
        val x: Float,
        val y: Float,
        val radius: Float,
        val mass: Float = 1f
    )

    data class Table(val left: Float, val top: Float, val right: Float, val bottom: Float)
    data class Pocket(val x: Float, val y: Float, val captureRadius: Float)

    data class Spin(
        val sideRadiansPerSecond: Float = 0f,
        val topRadiansPerSecond: Float = 0f
    )

    data class Config(
        // Sliding friction acceleration in screen pixels/second^2.
        val friction: Float = 85f,
        val rollingResistance: Float = 24f,
        val spinDecay: Float = 1.8f,
        val railRestitution: Float = 0.84f,
        val ballRestitution: Float = 0.96f,
        val clothFriction: Float = 0.16f,
        val railFriction: Float = 0.12f,
        val sideSpinCurve: Float = 0.0007f,
        val stopSpeed: Float = 5f,
        val stepSeconds: Float = 1f / 180f,
        val maxSeconds: Float = 10f
    )

    data class BallPath(
        val id: Int,
        val points: List<Pair<Float, Float>>,
        val stopX: Float,
        val stopY: Float,
        val pocketed: Boolean
    )

    data class Result(
        val paths: List<BallPath>,
        val simulatedSeconds: Float,
        val settled: Boolean
    )

    private data class Body(
        val id: Int,
        var x: Float,
        var y: Float,
        val radius: Float,
        val mass: Float,
        var vx: Float,
        var vy: Float,
        var omegaX: Float = 0f,
        var omegaY: Float = 0f,
        var omegaZ: Float = 0f,
        var pocketed: Boolean = false,
        val points: MutableList<Pair<Float, Float>> = mutableListOf()
    ) {
        val inertia: Float get() = 0.4f * mass * radius * radius
    }

    fun simulate(
        balls: List<Ball>,
        cueBallId: Int,
        cueVelocityX: Float,
        cueVelocityY: Float,
        table: Table,
        pockets: List<Pocket>,
        config: Config = Config(),
        cueSpin: Spin = Spin()
    ): Result {
        val dt = config.stepSeconds.coerceIn(1f / 500f, 1f / 30f)
        if (balls.isEmpty() || balls.none { it.id == cueBallId } ||
            !cueVelocityX.isFinite() || !cueVelocityY.isFinite() ||
            table.right <= table.left || table.bottom <= table.top ||
            !config.maxSeconds.isFinite() || config.maxSeconds <= 0f
        ) return Result(emptyList(), 0f, true)

        val bodies = balls.asSequence()
            .filter {
                it.x.isFinite() && it.y.isFinite() && it.radius.isFinite() &&
                    it.radius > 0f && it.mass.isFinite() && it.mass > 0f
            }
            .distinctBy { it.id }
            .map { ball ->
                val moving = ball.id == cueBallId
                val speed = hypot(cueVelocityX, cueVelocityY)
                val ux = if (moving && speed > 0.0001f) cueVelocityX / speed else 0f
                val uy = if (moving && speed > 0.0001f) cueVelocityY / speed else 0f
                Body(
                    ball.id, ball.x, ball.y, ball.radius, ball.mass,
                    if (moving) cueVelocityX else 0f,
                    if (moving) cueVelocityY else 0f,
                    // Rolling angular velocity plus the requested top/back-spin offset.
                    omegaX = if (moving) -uy * cueSpin.topRadiansPerSecond else 0f,
                    omegaY = if (moving) ux * cueSpin.topRadiansPerSecond else 0f,
                    omegaZ = if (moving) cueSpin.sideRadiansPerSecond else 0f
                ).also { it.points.add(it.x to it.y) }
            }.toList()

        if (bodies.none { it.id == cueBallId }) return Result(emptyList(), 0f, true)

        val maxSteps = (config.maxSeconds / dt).toInt().coerceAtLeast(1)
        var elapsed = 0f
        var settled = false

        for (step in 1..maxSteps) {
            for (body in bodies) {
                if (body.pocketed) continue

                applyClothForces(body, dt, config)
                body.x += body.vx * dt
                body.y += body.vy * dt

                // Capture before rail clamping so pocket mouths remain open.
                if (pockets.any {
                    hypot(body.x - it.x, body.y - it.y) <= it.captureRadius
                }) {
                    body.pocketed = true
                    body.vx = 0f
                    body.vy = 0f
                    continue
                }

                collideRails(body, table, config)
                if (pockets.any {
                    hypot(body.x - it.x, body.y - it.y) <= it.captureRadius
                }) {
                    body.pocketed = true
                    body.vx = 0f
                    body.vy = 0f
                }
            }

            // Multiple solver passes stabilize simultaneous ball contacts.
            repeat(4) {
                for (i in bodies.indices) {
                    for (j in i + 1 until bodies.size) {
                        val a = bodies[i]
                        val b = bodies[j]
                        if (!a.pocketed && !b.pocketed) {
                            collideBalls(a, b, config)
                        }
                    }
                }
            }

            if (step % 3 == 0) {
                bodies.filter { !it.pocketed }.forEach {
                    it.points.add(it.x to it.y)
                }
            }

            elapsed = step * dt
            if (bodies.all {
                it.pocketed ||
                    (hypot(it.vx, it.vy) < config.stopSpeed &&
                     kotlin.math.abs(it.omegaZ) < 0.35f)
            }) {
                settled = true
                break
            }
        }

        val paths = bodies.map { body ->
            if (!body.pocketed && body.points.lastOrNull() != (body.x to body.y)) {
                body.points.add(body.x to body.y)
            }
            BallPath(body.id, body.points.toList(), body.x, body.y, body.pocketed)
        }
        return Result(paths, elapsed, settled)
    }

    private fun applyClothForces(body: Body, dt: Float, config: Config) {
        val inertia = body.inertia.coerceAtLeast(0.0001f)
        val slipX = body.vx - body.radius * body.omegaY
        val slipY = body.vy + body.radius * body.omegaX
        val effectiveMass = 1f / body.mass + body.radius * body.radius / inertia
        if (effectiveMass > 0f && effectiveMass.isFinite()) {
            val maxImpulse = max(0f, config.friction) * body.mass * dt
            val jx = (-slipX / effectiveMass).coerceIn(-maxImpulse, maxImpulse)
            val jy = (-slipY / effectiveMass).coerceIn(-maxImpulse, maxImpulse)
            body.vx += jx / body.mass
            body.vy += jy / body.mass
            body.omegaY -= body.radius * jx / inertia
            body.omegaX += body.radius * jy / inertia
        }

        // Rolling resistance slows the center-of-mass motion after sliding settles.
        val speed = hypot(body.vx, body.vy)
        if (speed > 0.0001f) {
            val next = max(0f, speed - max(0f, config.rollingResistance) * dt)
            body.vx *= next / speed
            body.vy *= next / speed
        }

        // Small cloth swerve term for side-spin; kept deliberately conservative.
        if (speed > 0.001f && body.omegaZ != 0f) {
            val curveAcceleration = (body.omegaZ * speed * config.sideSpinCurve)
                .coerceIn(-config.friction * 0.15f, config.friction * 0.15f)
            body.vx += (-body.vy / max(speed, 0.001f)) * curveAcceleration * dt
            body.vy += (body.vx / max(speed, 0.001f)) * curveAcceleration * dt
        }
        body.omegaZ *= exp(-max(0f, config.spinDecay) * dt)
    }

    private fun collideRails(body: Body, table: Table, config: Config) {
        val left = table.left + body.radius
        val right = table.right - body.radius
        val top = table.top + body.radius
        val bottom = table.bottom - body.radius

        if (body.x < left) {
            body.x = left
            railImpulse(body, 1f, 0f, config)
        } else if (body.x > right) {
            body.x = right
            railImpulse(body, -1f, 0f, config)
        }
        if (body.y < top) {
            body.y = top
            railImpulse(body, 0f, 1f, config)
        } else if (body.y > bottom) {
            body.y = bottom
            railImpulse(body, 0f, -1f, config)
        }
    }

    private fun railImpulse(body: Body, nx: Float, ny: Float, config: Config) {
        val normalSpeed = body.vx * nx + body.vy * ny
        if (normalSpeed >= 0f) return

        val normalImpulse = -(1f + config.railRestitution.coerceIn(0f, 1f)) *
            normalSpeed * body.mass
        body.vx += normalImpulse / body.mass * nx
        body.vy += normalImpulse / body.mass * ny

        val tx = -ny
        val ty = nx
        val tangentSpeed = body.vx * tx + body.vy * ty - body.radius * body.omegaZ
        val inverseEffective = 1f / body.mass +
            body.radius * body.radius / body.inertia.coerceAtLeast(0.0001f)
        if (inverseEffective <= 0f) return
        val limit = max(0f, config.railFriction) * normalImpulse
        val tangentImpulse = (-tangentSpeed / inverseEffective).coerceIn(-limit, limit)
        body.vx += tangentImpulse / body.mass * tx
        body.vy += tangentImpulse / body.mass * ty
        body.omegaZ -= body.radius * tangentImpulse /
            body.inertia.coerceAtLeast(0.0001f)
    }

    private fun collideBalls(a: Body, b: Body, config: Config) {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val distance = hypot(dx, dy)
        val minimum = a.radius + b.radius
        if (distance >= minimum) return

        val nx: Float
        val ny: Float
        if (distance > 0.0001f) {
            nx = dx / distance
            ny = dy / distance
        } else {
            val relativeSpeed = hypot(a.vx - b.vx, a.vy - b.vy)
            if (relativeSpeed > 0.0001f) {
                nx = (a.vx - b.vx) / relativeSpeed
                ny = (a.vy - b.vy) / relativeSpeed
            } else {
                nx = if (a.id <= b.id) 1f else -1f
                ny = 0f
            }
        }

        val penetration = (minimum - distance).coerceAtLeast(0f)
        val correction = (penetration - 0.02f).coerceAtLeast(0f) * 0.5f
        a.x -= nx * correction
        a.y -= ny * correction
        b.x += nx * correction
        b.y += ny * correction

        val inverseMassSum = 1f / a.mass + 1f / b.mass
        if (!inverseMassSum.isFinite() || inverseMassSum <= 0f) return

        val relativeNormal = (b.vx - a.vx) * nx + (b.vy - a.vy) * ny
        if (relativeNormal < 0f) {
            val impulse = -(1f + config.ballRestitution.coerceIn(0f, 1f)) *
                relativeNormal / inverseMassSum
            a.vx -= impulse / a.mass * nx
            a.vy -= impulse / a.mass * ny
            b.vx += impulse / b.mass * nx
            b.vy += impulse / b.mass * ny

            // Tangential impulse transfers side spin and models cut-induced throw.
            val tx = -ny
            val ty = nx
            val tangentRelative =
                (b.vx - a.vx) * tx + (b.vy - a.vy) * ty -
                    a.radius * a.omegaZ - b.radius * b.omegaZ
            val tangentEffective = inverseMassSum +
                a.radius * a.radius / a.inertia.coerceAtLeast(0.0001f) +
                b.radius * b.radius / b.inertia.coerceAtLeast(0.0001f)
            if (tangentEffective > 0f) {
                val maxTangent = max(0f, config.clothFriction) * impulse
                val tangentImpulse = (-tangentRelative / tangentEffective)
                    .coerceIn(-maxTangent, maxTangent)
                a.vx -= tangentImpulse / a.mass * tx
                a.vy -= tangentImpulse / a.mass * ty
                b.vx += tangentImpulse / b.mass * tx
                b.vy += tangentImpulse / b.mass * ty
                a.omegaZ -= a.radius * tangentImpulse /
                    a.inertia.coerceAtLeast(0.0001f)
                b.omegaZ -= b.radius * tangentImpulse /
                    b.inertia.coerceAtLeast(0.0001f)
            }
        }
    }
}
