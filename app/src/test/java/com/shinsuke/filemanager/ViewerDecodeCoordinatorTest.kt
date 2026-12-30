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

    @Test
    fun h01_sameKeyInClearedPrefetchQueue_reRequestedAsCurrent_completesAndCleansInFlight() {
        val gate = CountDownLatch(1)
        val firstWorkerStarted = CountDownLatch(1)
        val targetDone = CountDownLatch(1)
        val targetResult = AtomicReference<String?>(null)
        val decodeCount = AtomicInteger(0)

        val prefetchQueue = LinkedBlockingDeque<Runnable>()
        val prefetchExec = ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, prefetchQueue)
        val currentQueue = LinkedBlockingDeque<Runnable>()
        val currentExec = ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, currentQueue)

        val coord = CoalescedDecodeCoordinator<String>(
            decode = { key ->
                decodeCount.incrementAndGet()
                if (key == "blocker") {
                    firstWorkerStarted.countDown()
                    gate.await(5, TimeUnit.SECONDS)
                }
                "mid:$key"
            },
            onCacheWrite = { _, _ -> }
        )

        try {
            // 1. ワーカーを塞ぐ
            coord.request("blocker", prefetchExec, prefetchQueue) {}
            assertTrue(firstWorkerStarted.await(5, TimeUnit.SECONDS))

            // 2. targetKey を先読みキューで待機させる
            assertTrue(coord.request("target", prefetchExec, prefetchQueue, subscriber = null))
            assertTrue(coord.isInFlight("target"))

            // 3. 一体キャンセル（生 clear() の代替）を実行
            val cancelled = coord.cancelAllQueued(onlyQueue = prefetchQueue)
            assertEquals(1, cancelled)
            assertFalse("Cancelled queued entry must be removed from inFlight", coord.isInFlight("target"))

            // 4. 同じ targetKey を現在位置として再要求すると確実に完了し inFlightCount==0 になる
            assertTrue(coord.requestOrPromote("target", currentExec, currentQueue) { res ->
                targetResult.set(res)
                targetDone.countDown()
            })
            assertTrue(targetDone.await(5, TimeUnit.SECONDS))
            assertEquals("mid:target", targetResult.get())

            gate.countDown()
            // blocker の完了待ち
            val deadline = System.currentTimeMillis() + 3000L
            while (coord.inFlightCount() > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertEquals(0, coord.inFlightCount())
        } finally {
            gate.countDown()
            prefetchExec.shutdownNow()
            currentExec.shutdownNow()
        }
    }

    @Test
    fun h01_requestOrPromote_movesQueuedPrefetchToPriorityExecutorAndKeepsSubscribers() {
        val gate = CountDownLatch(1)
        val firstWorkerStarted = CountDownLatch(1)
        val prefetchSubDone = CountDownLatch(1)
        val prioritySubDone = CountDownLatch(1)
        val prefetchResult = AtomicReference<String?>(null)
        val priorityResult = AtomicReference<String?>(null)

        val prefetchQueue = LinkedBlockingDeque<Runnable>()
        val prefetchExec = ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, prefetchQueue)
        val priorityQueue = LinkedBlockingDeque<Runnable>()
        val priorityExec = ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, priorityQueue)

        val coord = CoalescedDecodeCoordinator<String>(
            decode = { key ->
                if (key == "blocker") {
                    firstWorkerStarted.countDown()
                    gate.await(5, TimeUnit.SECONDS)
                }
                "val:$key"
            },
            onCacheWrite = { _, _ -> }
        )

        try {
            coord.request("blocker", prefetchExec, prefetchQueue) {}
            assertTrue(firstWorkerStarted.await(5, TimeUnit.SECONDS))

            // 先読みキュー上で待機中の target に購読者を追加
            coord.request("target", prefetchExec, prefetchQueue) { res ->
                prefetchResult.set(res)
                prefetchSubDone.countDown()
            }
            // blocker が止まったままでも priorityExec へ昇格して即完了することを確認
            coord.requestOrPromote("target", priorityExec, priorityQueue) { res ->
                priorityResult.set(res)
                prioritySubDone.countDown()
            }
            assertTrue("Promoted request must complete even while prefetch worker is blocked", prioritySubDone.await(5, TimeUnit.SECONDS))
            assertTrue("Original subscriber must also be notified after promotion", prefetchSubDone.await(5, TimeUnit.SECONDS))
            assertEquals("val:target", priorityResult.get())
            assertEquals("val:target", prefetchResult.get())
        } finally {
            gate.countDown()
            prefetchExec.shutdownNow()
            priorityExec.shutdownNow()
        }
    }

    @Test
    fun hR01_concurrentPromoteAndPrefetch_neverDropsCurrentSubscriber() {
        val rounds = 200
        val prefetchQueue = LinkedBlockingDeque<Runnable>()
        val prefetchExec = ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, prefetchQueue)
        val priorityQueue = LinkedBlockingDeque<Runnable>()
        val priorityExec = ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, priorityQueue)

        try {
            repeat(rounds) { i ->
                val key = "race-$i"
                val gate = CountDownLatch(1)
                val workerReady = CountDownLatch(1)
                val currentDone = CountDownLatch(1)
                val currentVal = AtomicReference<String?>(null)

                val coord = CoalescedDecodeCoordinator<String>(
                    decode = { k ->
                        if (k == "block-$i") {
                            workerReady.countDown()
                            gate.await(2, TimeUnit.SECONDS)
                        }
                        "ok:$k"
                    },
                    onCacheWrite = { _, _ -> }
                )

                coord.request("block-$i", prefetchExec, prefetchQueue, subscriber = null)
                assertTrue(workerReady.await(2, TimeUnit.SECONDS))
                coord.request(key, prefetchExec, prefetchQueue, subscriber = null)

                val raceThread = Thread {
                    coord.request(key, prefetchExec, prefetchQueue, subscriber = null)
                }
                raceThread.start()
                coord.requestOrPromote(key, priorityExec, priorityQueue) { res ->
                    currentVal.set(res)
                    currentDone.countDown()
                }
                raceThread.join(2000)

                assertTrue("Round $i: promoted request must complete even with concurrent prefetch", currentDone.await(3, TimeUnit.SECONDS))
                assertEquals("ok:$key", currentVal.get())
                gate.countDown()
                val deadline = System.currentTimeMillis() + 2000L
                while (coord.inFlightCount() > 0 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(5)
                }
                assertEquals("Round $i: inFlight must drain to 0", 0, coord.inFlightCount())
            }
        } finally {
            prefetchExec.shutdownNow()
            priorityExec.shutdownNow()
        }
    }
}
