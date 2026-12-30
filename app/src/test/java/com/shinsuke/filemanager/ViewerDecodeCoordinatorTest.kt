package com.shinsuke.filemanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ViewerDecodeCoordinatorTest {

    @Test
    fun p0_2_currentMidRequest_survivesPrefetchClear_underSaturatedWorkers() {
        val cache = ConcurrentHashMap<String, String>()
        val gate = CountDownLatch(1)
        val currentDone = CountDownLatch(1)
        val currentResult = AtomicReference<String?>(null)

        val currentExec = Executors.newSingleThreadExecutor()
        val prefetchQueue = LinkedBlockingDeque<Runnable>()
        val prefetchExec = ThreadPoolExecutor(3, 3, 30L, TimeUnit.SECONDS, prefetchQueue)
        val latestCurrent = LatestSlotExecutor(currentExec)

        val coord = CoalescedDecodeCoordinator<String>(
            decode = { key ->
                if (key.startsWith("blocker")) {
                    gate.await(5, TimeUnit.SECONDS)
                }
                "mid:$key"
            },
            onCacheWrite = { k, v -> cache[k] = v }
        )

        try {
            // 3つの先読みワーカーをラッチで完全に塞ぐ
            repeat(3) { i ->
                coord.request("blocker-$i", prefetchExec) {}
            }
            // 6回目の現在位置を投入し、その後で先読みキューを全消去しても現在要求が消えないことを確認
            val targetKey = "img-6"
            latestCurrent.submit {
                coord.request(targetKey, currentExec) { res ->
                    currentResult.set(res)
                    currentDone.countDown()
                }
            }
            prefetchQueue.clear()
            gate.countDown()

            assertTrue("Current mid request must finish after prefetch clear", currentDone.await(5, TimeUnit.SECONDS))
            assertEquals("mid:img-6", currentResult.get())
            assertEquals("mid:img-6", cache[targetKey])
        } finally {
            gate.countDown()
            currentExec.shutdownNow()
            prefetchExec.shutdownNow()
        }
    }

    @Test
    fun p0_2_latestSlotReplacesStaleUnstartedCurrentRequest() {
        val firstStarted = CountDownLatch(1)
        val firstGate = CountDownLatch(1)
        val executed = ConcurrentHashMap.newKeySet<String>()
        val allDone = CountDownLatch(2)
        val exec = Executors.newSingleThreadExecutor()
        val slot = LatestSlotExecutor(exec)

        try {
            slot.submit {
                executed.add("pos-1")
                firstStarted.countDown()
                firstGate.await(5, TimeUnit.SECONDS)
                allDone.countDown()
            }
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
            // pos-2, pos-3 は未着手のまま pos-4 に置換される
            slot.submit { executed.add("pos-2"); allDone.countDown() }
            slot.submit { executed.add("pos-3"); allDone.countDown() }
            slot.submit { executed.add("pos-4"); allDone.countDown() }
            firstGate.countDown()

            assertTrue(allDone.await(5, TimeUnit.SECONDS))
            assertTrue(executed.contains("pos-1"))
            assertTrue(executed.contains("pos-4"))
            assertFalse("Stale pos-2 should be dropped", executed.contains("pos-2"))
            assertFalse("Stale pos-3 should be dropped", executed.contains("pos-3"))
        } finally {
            firstGate.countDown()
            exec.shutdownNow()
        }
    }

    @Test
    fun p0_3_bindThenIdleThenOldDecodeComplete_deliversFullWithoutExtraInteraction() {
        val cache = ConcurrentHashMap<String, String>()
        val decodeCalls = AtomicInteger(0)
        val decodeGate = CountDownLatch(1)
        val idleSubscriberDone = CountDownLatch(1)
        val bindSubscriberDone = CountDownLatch(1)
        val idleReceived = AtomicReference<String?>(null)
        val bindReceived = AtomicReference<String?>(null)
        val exec: ExecutorService = Executors.newSingleThreadExecutor()

        val coord = CoalescedDecodeCoordinator<String>(
            decode = { key ->
                decodeCalls.incrementAndGet()
                decodeGate.await(5, TimeUnit.SECONDS)
                "full:$key"
            },
            onCacheWrite = { k, v -> cache[k] = v }
        )

        try {
            // 1. onBindViewHolder が full 要求を投入
            val started = coord.request("item-10", exec) { res ->
                bindReceived.set(res)
                bindSubscriberDone.countDown()
            }
            assertTrue(started)

            // 2. IDLE 確定時の ensureCurrentFull が同じキーに合流（新規デコードは増えない）
            val startedAgain = coord.request("item-10", exec) { res ->
                idleReceived.set(res)
                idleSubscriberDone.countDown()
            }
            assertFalse("Same key must coalesce into existing decode", startedAgain)

            // 3. 遅延していた旧デコードが完了すると、双方の購読者に届く
            decodeGate.countDown()
            assertTrue(bindSubscriberDone.await(5, TimeUnit.SECONDS))
            assertTrue(idleSubscriberDone.await(5, TimeUnit.SECONDS))
            assertEquals("full:item-10", bindReceived.get())
            assertEquals("full:item-10", idleReceived.get())
            assertEquals("Decode must run only once", 1, decodeCalls.get())
            assertEquals(0, coord.inFlightCount())
            assertNotNull(cache["item-10"])
        } finally {
            decodeGate.countDown()
            exec.shutdownNow()
        }
    }

    @Test
    fun p0_3_qualityGuard_rejectsDowngradeForSameKey() {
        assertFalse(
            "MUST NOT overwrite FULL with MID for same key",
            ViewerDisplayGuard.shouldApply("k1", ViewerQualityTier.FULL, "k1", ViewerQualityTier.MID)
        )
        assertFalse(
            "MUST NOT overwrite MID with FIT_THUMB for same key",
            ViewerDisplayGuard.shouldApply("k1", ViewerQualityTier.MID, "k1", ViewerQualityTier.FIT_THUMB)
        )
        assertTrue(
            "Upgrade from MID to FULL must be allowed",
            ViewerDisplayGuard.shouldApply("k1", ViewerQualityTier.MID, "k1", ViewerQualityTier.FULL)
        )
        assertTrue(
            "New image key may start at SQUARE/FIT_THUMB",
            ViewerDisplayGuard.shouldApply("k1", ViewerQualityTier.FULL, "k2", ViewerQualityTier.FIT_THUMB)
        )
    }
}
