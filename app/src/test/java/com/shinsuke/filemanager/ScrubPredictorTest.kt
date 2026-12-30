package com.shinsuke.filemanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrubPredictorTest {

    @Test
    fun highSpeed120Hz_360ItemsPerSec_predicts103_106_109() {
        val predictor = ScrubPredictor(maxItems = 1000)
        val t0 = 1_000_000_000L
        val t1 = t0 + 100_000_000L // 0.1s
        // 0.1s で 36枚移動 = 360枚/秒（最初は平滑化 0.4x なので数回入れて安定化）
        predictor.record(64f, t0)
        for (i in 1..10) {
            predictor.record(64f + i * 3.0f, t0 + i * 8_333_333L)
        }
        // posF = 94 + 6 = 100 付近で 360枚/秒を確認
        val pred = ScrubPredictor(maxItems = 1000)
        var t = t0
        var p = 40f
        pred.record(p, t)
        repeat(20) {
            t += 8_333_333L
            p += 3.0f
            pred.record(p, t)
        }
        val candidates = pred.predictIndices(
            posF = 100f,
            framePeriodSec = 1f / 120f,
            prepP95Sec = 0.025f,
            highSpeed = true
        )
        assertEquals(100, candidates[0])
        assertTrue("Expected ~103 in $candidates", candidates.contains(103))
        assertTrue("Expected ~106 in $candidates", candidates.contains(106))
        assertTrue("Expected ~109 in $candidates", candidates.contains(109))
        // 重複なし・clamp済み
        assertEquals(candidates.size, candidates.toSet().size)
        assertTrue(candidates.all { it in 0..999 })
    }

    @Test
    fun directionReversal_resetsVelocitySign() {
        val pred = ScrubPredictor(maxItems = 500)
        var t = 1_000_000_000L
        var p = 100f
        pred.record(p, t)
        repeat(5) {
            t += 16_000_000L
            p += 5f
            pred.record(p, t)
        }
        assertTrue(pred.currentVelocity() > 0f)
        // 反転
        t += 16_000_000L
        p -= 6f
        val velAfterFlip = pred.record(p, t)
        assertTrue("Velocity should turn negative after reversal, was $velAfterFlip", velAfterFlip < 0f)
        assertEquals(-1, pred.currentDir())
    }

    @Test
    fun boundsClamping_and_deduplication() {
        val pred = ScrubPredictor(maxItems = 5)
        pred.record(0f, 1_000_000_000L)
        pred.record(4f, 1_016_000_000L)
        val cands = pred.predictIndices(4f, 1f / 120f, 0.02f, highSpeed = true)
        assertEquals(4, cands.first())
        assertTrue(cands.all { it in 0..4 })
        assertEquals(cands.size, cands.toSet().size)
    }

    @Test
    fun latencyTracker_computesP95() {
        val tracker = PrepLatencyTracker(100)
        for (i in 1..100) {
            tracker.recordUs(i * 1000L) // 1ms..100ms
        }
        val p95 = tracker.p95Sec()
        assertTrue("Expected ~0.095s, got $p95", p95 in 0.093f..0.097f)
    }
}
