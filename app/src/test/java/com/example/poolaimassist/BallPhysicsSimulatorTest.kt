package com.example.poolaimassist

import org.junit.Assert.assertTrue
import org.junit.Test

class BallPhysicsSimulatorTest {

    @Test
    fun movingCueBallAdvancesAndProducesPath() {
        val result = BallPhysicsSimulator.simulate(
            balls = listOf(BallPhysicsSimulator.Ball(0, 100f, 100f, 10f)),
            cueBallId = 0,
            cueVelocityX = 100f,
            cueVelocityY = 0f,
            table = BallPhysicsSimulator.Table(0f, 0f, 300f, 200f),
            pockets = emptyList(),
            config = BallPhysicsSimulator.Config(
                friction = 0f,
                rollingResistance = 0f,
                spinDecay = 0f,
                stopSpeed = 1f,
                stepSeconds = 1f / 180f,
                maxSeconds = 1f
            )
        )

        val cuePath = result.paths.single()
        assertTrue(cuePath.points.size > 2)
        assertTrue("Cue ball should advance in the direction of its velocity", cuePath.stopX > 180f)

    fun cueCollisionTransfersMotionToObjectBall() {
        val result = BallPhysicsSimulator.simulate(
            balls = listOf(
                BallPhysicsSimulator.Ball(0, 100f, 100f, 10f),
                BallPhysicsSimulator.Ball(1, 130f, 100f, 10f)
            ),
            cueBallId = 0,
            cueVelocityX = 100f,
            cueVelocityY = 0f,
            table = BallPhysicsSimulator.Table(0f, 0f, 300f, 200f),
            pockets = emptyList(),
            config = BallPhysicsSimulator.Config(
                friction = 0f,
                rollingResistance = 0f,
                spinDecay = 0f,
                stopSpeed = 1f,
                stepSeconds = 1f / 180f,
                maxSeconds = 1f
            )
        )

        val objectPath = result.paths.single { it.id == 1 }
        assertTrue(
            "A head-on cue collision should move the object ball",
            objectPath.stopX > 130f
        )
    }

    @Test
    fun ballEnteringPocketIsMarkedPocketed() {
        val result = BallPhysicsSimulator.simulate(
            balls = listOf(BallPhysicsSimulator.Ball(0, 100f, 100f, 10f)),
            cueBallId = 0,
            cueVelocityX = 80f,
            cueVelocityY = 0f,
            table = BallPhysicsSimulator.Table(0f, 0f, 300f, 200f),
            pockets = listOf(BallPhysicsSimulator.Pocket(110f, 100f, 18f)),
            config = BallPhysicsSimulator.Config(
                friction = 0f,
                rollingResistance = 0f,
                spinDecay = 0f,
                stopSpeed = 1f,
                stepSeconds = 1f / 180f,
                maxSeconds = 1f
            )
        )

        assertTrue("Ball should be captured by the pocket", result.paths.single().pocketed)
    }
}
