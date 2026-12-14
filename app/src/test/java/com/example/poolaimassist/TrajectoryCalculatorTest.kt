package com.example.poolaimassist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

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
    fun plannerProducesGuideWithCorrectGhostBallSeparation() {
        val guides = TrajectoryCalculator.calculateAll(
            cueX = 50f,
            cueY = 100f,
            detected = listOf(TrajectoryCalculator.Ball(150f, 100f, 10f)),
            table = TrajectoryCalculator.Table(0f, 0f, 300f, 200f),
            limit = 6,
            maxCushionRebounds = 3
        )

        assertFalse("A clear table should produce at least one shot guide", guides.isEmpty())
        val best = guides.first()
        val separation = hypot(best.ghostX - best.targetX, best.ghostY - best.targetY)
        assertEquals(best.radius * 2f, separation, 0.75f)
        assertTrue(best.score.isFinite())
    }

    @Test
    fun plannerRejectsInvalidTable() {
        val guides = TrajectoryCalculator.calculateAll(
            50f, 50f,
            listOf(TrajectoryCalculator.Ball(100f, 100f, 10f)),
            TrajectoryCalculator.Table(10f, 10f, 10f, 200f)
        )

        assertTrue(guides.isEmpty())
    }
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

        assertTrue("Planner should include at least one cushion route", guides.any { it.bankPoints.isNotEmpty() })
        assertTrue("Bank routes should have finite scores", guides.filter { it.bankPoints.isNotEmpty() }.all { it.score.isFinite() })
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
        assertTrue("Planner should include at least one cushion route", guides.any { it.bankPoints.isNotEmpty() })
        assertTrue("Bank routes should have finite scores", guides.filter { it.bankPoints.isNotEmpty() }.all { it.score.isFinite() })
    }
}
