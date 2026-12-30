package com.shinsuke.filemanager

import java.util.concurrent.BlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
 *
 * H-01 / M-06 / M-09 対応:
 * - AtomicReference<State> で QUEUED → RUNNING / QUEUED → CANCELLED を CAS で排他遷移
 * - キャンセル時は inFlight からの解除と実キューからの Runnable 除去を一体実行（生 queue.clear() を廃止）
 * - 購読不要の先読みは subscriber = null を許容し、余計な配列コピーを排除
 */
internal class CoalescedDecodeCoordinator<T : Any>(
    private val decode: (key: String) -> T?,
    private val onCacheWrite: (key: String, value: T) -> Unit
) {
    internal enum class State {
        QUEUED,
        RUNNING,
        CANCELLED
    }

    internal class Entry<T : Any>(
        val key: String,
        val token: Long,
        val queue: BlockingQueue<Runnable>?
    ) {
        val state = AtomicReference(State.QUEUED)
        val subLock = Any()
        val subscribers = ArrayList<(T?) -> Unit>(2)
        @Volatile
        var runnable: Runnable? = null
    }

    private val tokenSeq = AtomicLong(0L)
    private val inFlight = ConcurrentHashMap<String, Entry<T>>()

    fun isInFlight(key: String): Boolean = inFlight.containsKey(key)

    fun inFlightCount(): Int = inFlight.size

    /**
     * 同一キーが既に実行中または待機中なら購読者を追加して false を返す（新規投入なし）。
     * 未投入なら新しい Entry を登録して executor に投入し true を返す。
     * queue を渡すと、キャンセル時に実キューからも Runnable を除去できる。
     */
    fun request(
        key: String,
        executor: Executor,
        queue: BlockingQueue<Runnable>? = null,
        extraSubscribers: List<(T?) -> Unit> = emptyList(),
        subscriber: ((T?) -> Unit)? = null
    ): Boolean {
        while (true) {
            val existing = inFlight[key]
            if (existing != null && existing.state.get() != State.CANCELLED) {
                if (subscriber == null && extraSubscribers.isEmpty()) {
                    return false
                }
                val added = synchronized(existing.subLock) {
                    if (inFlight[key] === existing && existing.state.get() != State.CANCELLED) {
                        if (subscriber != null) existing.subscribers.add(subscriber)
                        if (extraSubscribers.isNotEmpty()) existing.subscribers.addAll(extraSubscribers)
                        true
                    } else {
                        false
                    }
                }
                if (added) {
                    return false
                }
                continue
            }
            val token = tokenSeq.incrementAndGet()
            val created = Entry<T>(key, token, queue)
            if (extraSubscribers.isNotEmpty()) {
                created.subscribers.addAll(extraSubscribers)
            }
            if (subscriber != null) {
                created.subscribers.add(subscriber)
            }
            val task = Runnable { executeEntry(created) }
            created.runnable = task
            val prev = inFlight.putIfAbsent(key, created)
            if (prev != null) {
                continue
            }
            try {
                executor.execute(task)
            } catch (_: Throwable) {
                created.state.set(State.CANCELLED)
                inFlight.remove(key, created)
                synchronized(created.subLock) {
                    created.subscribers.clear()
                }
                return false
            }
            return true
        }
    }

    /**
     * 現在要求を優先キュー（priorityQueue / priorityExecutor）で確実に実行する。
     * 同一キーが別キューで未着手のまま待機中ならキャンセル・除去してから優先キューへ再投入する。
     * 既に実行中または同じ優先キューにある場合は購読者だけ合流する。
     */
    fun requestOrPromote(
        key: String,
        priorityExecutor: Executor,
        priorityQueue: BlockingQueue<Runnable>? = null,
        subscriber: ((T?) -> Unit)? = null
    ): Boolean {
        while (true) {
            val existing = inFlight[key]
            if (existing != null && existing.state.get() != State.CANCELLED) {
                val onDifferentQueue = existing.queue !== priorityQueue
                if (onDifferentQueue && existing.state.compareAndSet(State.QUEUED, State.CANCELLED)) {
                    val savedSubs = synchronized(existing.subLock) {
                        ArrayList(existing.subscribers).also { existing.subscribers.clear() }
                    }
                    // H-R01: remove -> request の非原子ウィンドウを避け、replace で原子的に昇格エントリへ置換する
                    val token = tokenSeq.incrementAndGet()
                    val promoted = Entry<T>(key, token, priorityQueue)
                    promoted.subscribers.addAll(savedSubs)
                    if (subscriber != null) {
                        promoted.subscribers.add(subscriber)
                    }
                    val task = Runnable { executeEntry(promoted) }
                    promoted.runnable = task
                    val replaced = inFlight.replace(key, existing, promoted)
                    existing.runnable?.let { existing.queue?.remove(it) }
                    if (replaced) {
                        try {
                            priorityExecutor.execute(task)
                        } catch (_: Throwable) {
                            promoted.state.set(State.CANCELLED)
                            inFlight.remove(key, promoted)
                            synchronized(promoted.subLock) {
                                promoted.subscribers.clear()
                            }
                            return false
                        }
                        return true
                    }
                    // 別スレッドが先に置換/削除した場合は再ループして現在の状態と優先キュー所属を再確認
                    continue
                }
                if (subscriber == null) return false
                val added = synchronized(existing.subLock) {
                    if (inFlight[key] === existing && existing.state.get() != State.CANCELLED) {
                        existing.subscribers.add(subscriber)
                        true
                    } else {
                        false
                    }
                }
                if (added) return false
                continue
            }
            return request(key, priorityExecutor, priorityQueue, subscriber = subscriber)
        }
    }

    /**
     * 未着手の先読み要求をキャンセルして inFlight と実キューの両方から外す。
     * 現在要求（protectedKeys）に合致するものは破棄しない。
     */
    fun cancelIfNotStarted(key: String, protectedKeys: Set<String> = emptySet()): Boolean {
        if (key in protectedKeys) return false
        val entry = inFlight[key] ?: return false
        return cancelEntry(entry)
    }

    /**
     * 生の queue.clear() の代わりに使用する。
     * 未着手かつ保護対象外の Entry のみを CAS でキャンセルし、inFlight と実キューから一体で除去する。
     */
    fun cancelAllQueued(
        protectedKeys: Set<String> = emptySet(),
        onlyQueue: BlockingQueue<Runnable>? = null
    ): Int {
        var cancelled = 0
        for (entry in inFlight.values) {
            if (entry.key in protectedKeys) continue
            if (onlyQueue != null && entry.queue !== onlyQueue) continue
            if (cancelEntry(entry)) cancelled++
        }
        return cancelled
    }

    private fun cancelEntry(entry: Entry<T>): Boolean {
        if (!entry.state.compareAndSet(State.QUEUED, State.CANCELLED)) {
            return false
        }
        val removed = inFlight.remove(entry.key, entry)
        entry.runnable?.let { entry.queue?.remove(it) }
        synchronized(entry.subLock) {
            entry.subscribers.clear()
        }
        return removed
    }

    private fun executeEntry(entry: Entry<T>) {
        if (!entry.state.compareAndSet(State.QUEUED, State.RUNNING)) {
            inFlight.remove(entry.key, entry)
            return
        }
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
        val subs = synchronized(entry.subLock) {
            if (entry.subscribers.isEmpty()) {
                emptyList()
            } else {
                ArrayList(entry.subscribers).also { entry.subscribers.clear() }
            }
        }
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
            return true
        }
        return displayedTier.canUpgradeTo(incomingTier)
    }
}
