package com.shinsuke.filemanager

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 画質階級（大きいほど高画質）。既に同等以上の画質が表示されている場合、低画質で上書きしない。
 */
internal enum class ViewerQualityTier(val rank: Int) {
    NONE(0),
    SQUARE(1),
    FIT_THUMB(2),
    MID(3),
    FULL(4);

    fun canUpgradeTo(next: ViewerQualityTier): Boolean = next.rank >= this.rank
}

/**
 * 同一キーのデコード実行を常に1件に集約し、複数購読者へ結果を配信する協調器。
 * 画面世代のチェックは購読者側（onResult内）で行い、実行自体の共有可否とは分離する。
 * P0-2 / P0-3 の双方で使用する。
 */
internal class CoalescedDecodeCoordinator<T : Any>(
    private val decode: (key: String) -> T?,
    private val onCacheWrite: (key: String, value: T) -> Unit
) {
    internal class Entry<T : Any>(
        val key: String,
        val token: Long,
        val subscribers: CopyOnWriteArrayList<(T?) -> Unit> = CopyOnWriteArrayList(),
        val started: AtomicBoolean = AtomicBoolean(false),
        @Volatile var cancelled: Boolean = false
    )

    private val tokenSeq = AtomicLong(0L)
    private val inFlight = ConcurrentHashMap<String, Entry<T>>()

    fun isInFlight(key: String): Boolean = inFlight.containsKey(key)

    fun inFlightCount(): Int = inFlight.size

    /**
     * 同一キーが既に実行中または待機中なら購読者を追加して false を返す（新規投入なし）。
     * 未投入なら新しい Entry を登録して executor に投入し true を返す。
     */
    fun request(
        key: String,
        executor: Executor,
        subscriber: (T?) -> Unit
    ): Boolean {
        while (true) {
            val existing = inFlight[key]
            if (existing != null && !existing.cancelled) {
                existing.subscribers.add(subscriber)
                // 追加直後に完了・削除されていた場合だけやり直す
                if (inFlight[key] === existing && !existing.cancelled) {
                    return false
                }
                existing.subscribers.remove(subscriber)
                continue
            }
            val token = tokenSeq.incrementAndGet()
            val created = Entry<T>(key, token)
            created.subscribers.add(subscriber)
            val prev = inFlight.putIfAbsent(key, created)
            if (prev != null) {
                continue
            }
            executor.execute {
                executeEntry(created)
            }
            return true
        }
    }

    /**
     * 未着手の先読み要求をキャンセルしてキューから外す際に使用する。
     * 現在要求（protectedKeys）に合致するものは破棄しない。
     */
    fun cancelIfNotStarted(key: String, protectedKeys: Set<String> = emptySet()): Boolean {
        if (key in protectedKeys) return false
        val entry = inFlight[key] ?: return false
        if (entry.started.get()) return false
        entry.cancelled = true
        val removed = inFlight.remove(key, entry)
        if (removed) {
            entry.subscribers.clear()
        }
        return removed
    }

    /**
     * 特定のトークンで登録されている場合のみ解除する（旧処理の finally 保護用）。
     */
    private fun executeEntry(entry: Entry<T>) {
        if (entry.cancelled) {
            inFlight.remove(entry.key, entry)
            return
        }
        entry.started.set(true)
        var result: T? = null
        try {
            result = decode(entry.key)
            if (result != null) {
                onCacheWrite(entry.key, result)
            }
        } catch (_: Throwable) {
            result = null
        } finally {
            inFlight.remove(entry.key, entry)
        }
        val subs = entry.subscribers.toList()
        entry.subscribers.clear()
        for (sub in subs) {
            sub(result)
        }
    }
}

/**
 * 最新1件の「現在位置」要求を専用スロットに保持し、先読みキューのクリアから完全に独立させる実行器。
 * 待機中の古い現在要求は新しい現在要求で置換されるが、既に実行中の1件は完了させる。
 */
internal class LatestSlotExecutor(
    private val backingExecutor: Executor
) {
    private val lock = Any()
    private var pendingTask: Runnable? = null
    private var running = false

    fun submit(task: Runnable) {
        val startNow: Boolean
        synchronized(lock) {
            pendingTask = task
            if (!running) {
                running = true
                startNow = true
            } else {
                startNow = false
            }
        }
        if (startNow) {
            backingExecutor.execute(drainRunnable)
        }
    }

    private val drainRunnable = Runnable {
        while (true) {
            val next = synchronized(lock) {
                val t = pendingTask
                pendingTask = null
                if (t == null) {
                    running = false
                }
                t
            } ?: return@Runnable
            try {
                next.run()
            } catch (_: Throwable) {
            }
        }
    }
}

/**
 * 表示スロット（ZoomImageView / scrubPreview）の現在表示キーと画質ランクを照合し、
 * 低画質による上書きや古いキーの誤表示を拒否する判定器。
 */
internal object ViewerDisplayGuard {
    fun shouldApply(
        displayedKey: String?,
        displayedTier: ViewerQualityTier,
        incomingKey: String,
        incomingTier: ViewerQualityTier
    ): Boolean {
        if (displayedKey != incomingKey) {
            // 新しい画像キーに切り替わった場合のみ任意画質を許可
            return true
        }
        return displayedTier.canUpgradeTo(incomingTier)
    }
}
