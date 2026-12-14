package com.example.poolaimassist

import org.junit.Assert.assertEquals
import org.junit.Test

class BallVisionClassifierTest {
    @Test fun neutralBallIsCueBall() {
        assertEquals(BallVisionClassifier.BallType.CUE,
            BallVisionClassifier.classify(emptyList(), 0.9f, 0.02f))
    }

    @Test fun darkBallIsEightBall() {
        assertEquals(BallVisionClassifier.BallType.EIGHT,
            BallVisionClassifier.classify(listOf(12f, 14f), 0.05f, 0.7f))
    }

    @Test fun neutralBandMakesStripedBall() {
        assertEquals(BallVisionClassifier.BallType.STRIPED,
            BallVisionClassifier.classify(listOf(25f, 28f, 30f), 0.35f, 0.02f))
    }

    @Test fun saturatedBallIsSolid() {
        assertEquals(BallVisionClassifier.BallType.SOLID,
            BallVisionClassifier.classify(listOf(28f, 30f, 31f), 0.08f, 0.01f))
    }

    @Test fun hueMeanWrapsAcrossRedBoundary() {
        val hue = BallVisionClassifier.averageHue(listOf(1f, 178f))
        assert(hue < 5f || hue > 175f)
    }
}
