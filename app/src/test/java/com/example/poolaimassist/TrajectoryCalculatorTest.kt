package com.example.poolaimassist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrajectoryCalculatorTest {

    @Test
    fun raycastFindsFirstBallContact() {
        val result = TrajectoryCalculator.predictShot(
            cueX = 0f,
            cueY = 0f,
            cueRadius = 10f,
            dirX = 1f,
            dirY = 0f,
            balls = listOf(
                TrajectoryCalculator.Ball(30f, 0f, 10f),
                TrajectoryCalculator.Ball(60f, 0f, 10f)
            )
        )
        assertTrue(result.hitBall)
        assertEquals(10f, result.hitX, 0.01f)
        assertEquals(0f, result.hitY, 0.01f)
        assertEquals(30f, result.targetX!!, 0.01f)
    }

    @Test
    fun plannerIncludesBankShotWhenReboundsAreAllowed() {
        val guides = TrajectoryCalculator.calculateAll(
            cueX = 50f,
            cueY = 100f,
            detected = listOf(TrajectoryCalculator.Ball(150f, 100f, 10f)),
            table = TrajectoryCalculator.Table(0f, 0f, 300f, 200f),
            limit = 100,
            maxCushionRebounds = 2
        )
        assertTrue("Planner should include a cushion route", guides.any { it.bankPoints.isNotEmpty() })
        assertTrue("Bank routes should have finite scores", guides.filter { it.bankPoints.isNotEmpty() }.all { it.score.isFinite() })
        assertTrue("Every guide should include a finite cut angle", guides.all { it.cutAngleDegrees.isFinite() })
        assertTrue("Tangent endpoint should be available", guides.all { it.tangentEndX != null && it.tangentEndY != null })
    }
}
