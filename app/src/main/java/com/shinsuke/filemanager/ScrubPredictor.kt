package com.shinsuke.filemanager

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * ビューアの横スクロール予測器（P1-A）。
 * 端数を含む現在位置と時刻から平滑化した速度（枚/秒）を算出し、
 * 現在・次1/2/3フレーム・準備完了予想時・予測停止位置の順に重複なし候補を返す。
 */
internal class ScrubPredictor(
    @Volatile private var maxItems: Int
) {
    private var lastPosF = Float.NaN
    private var lastTimeNs = 0L
    private var smoothedVel = 0f // items / sec
    private var lastDir = 0

    fun updateMaxItems(count: Int) {
        maxItems = count.coerceAtLeast(0)
    }

    fun reset() {
        lastPosF = Float.NaN
        lastTimeNs = 0L
        smoothedVel = 0f
        lastDir = 0
    }

    /**
     * 入力位置を記録し、平滑化速度（枚/秒）を返す。
     * 反転時は予測速度をリセットする。
     */
    fun record(posF: Float, timeNs: Long): Float {
        if (lastPosF.isNaN() || lastTimeNs == 0L || timeNs <= lastTimeNs) {
            lastPosF = posF
            lastTimeNs = timeNs
            return smoothedVel
        }
        val dtSec = ((timeNs - lastTimeNs) / 1_000_000_000f).coerceIn(0.001f, 0.25f)
        val delta = posF - lastPosF
        val instVel = delta / dtSec
        val dir = when {
            delta > 0.05f -> 1
            delta < -0.05f -> -1
            else -> lastDir
        }
        if (lastDir != 0 && dir != 0 && dir != lastDir) {
            // 反転時は予測をリセットする
            smoothedVel = instVel * 0.5f
        } else {
            smoothedVel = smoothedVel * 0.6f + instVel * 0.4f
        }
        lastDir = dir
        lastPosF = posF
        lastTimeNs = timeNs
        return smoothedVel
    }

    fun currentVelocity(): Float = smoothedVel

    fun currentDir(): Int = lastDir

    /**
     * 次に画面へ出る候補位置リスト（重複排除・0..maxItems-1へclamp）。
     * 順序: 現在 → 次1/2/3フレーム → 準備完了予想時 → 予測停止位置 → 逆方向直近少数枚。
     * 速度倍率を二重に掛けないこと（posF は既に倍率適用後の実座標）。
     */
    fun predictIndices(
        posF: Float,
        framePeriodSec: Float,
        prepP95Sec: Float,
        highSpeed: Boolean,
        maxCandidates: Int = 16
    ): List<Int> {
        if (maxItems <= 0) return emptyList()
        val maxIdx = maxItems - 1
        val out = LinkedHashSet<Int>(maxCandidates)
        fun addClamped(idx: Int) {
            if (out.size >= maxCandidates) return
            out.add(idx.coerceIn(0, maxIdx))
        }

        val cur = posF.roundToInt().coerceIn(0, maxIdx)
        addClamped(cur)

        val v = smoothedVel
        val absV = abs(v)
        val tFrame = framePeriodSec.coerceIn(1f / 240f, 1f / 30f)
        val tPrep = prepP95Sec.coerceIn(0.004f, 0.25f)

        if (absV >= 5f) {
            // 次の 1, 2, 3 フレーム
            for (f in 1..3) {
                addClamped((posF + v * tFrame * f).roundToInt())
            }
            // 準備完了予想時
            addClamped((posF + v * tPrep).roundToInt())
            // 予測停止位置（減速時間目安 0.35秒の三角近似）
            val stopPos = (posF + v * 0.175f).roundToInt()
            addClamped(stopPos)
            if (highSpeed) {
                // 準備完了予想〜停止付近を間引いて補完
                val midLook = (posF + v * (tPrep + 0.06f)).roundToInt()
                addClamped(midLook)
                val step = if (v > 0f) 1 else -1
                var s = 1
                while (out.size < maxCandidates && s <= 6) {
                    addClamped((posF + v * tFrame * (3 + s)).roundToInt())
                    s++
                }
                // 切り返し用の直近逆方向2枚
                addClamped(cur - step)
                addClamped(cur - step * 2)
            } else {
                val d = if (v >= 0f) 1 else -1
                for (step in 1..6) {
                    addClamped(cur + step * d)
                    addClamped(cur - step * d)
                }
            }
        } else {
            val d = if (lastDir == 0) 1 else lastDir
            for (step in 1..8) {
                addClamped(cur + step * d)
                addClamped(cur - step * d)
            }
        }
        return out.toList()
    }
}

/**
 * 固定長リングバッファで直近の準備時間（マイクロ秒）の p95 を算出する軽量トラッカー。
 */
internal class PrepLatencyTracker(private val capacity: Int = 64) {
    private val samples = LongArray(capacity)
    private var count = 0
    private var cursor = 0

    @Synchronized
    fun recordUs(us: Long) {
        if (us < 0L) return
        samples[cursor] = us
        cursor = (cursor + 1) % capacity
        if (count < capacity) count++
    }

    @Synchronized
    fun p95Sec(defaultSec: Float = 0.016f): Float {
        if (count == 0) return defaultSec
        val copy = samples.copyOf(count)
        copy.sort()
        val idx = ((count - 1) * 95) / 100
        return (copy[idx] / 1_000_000f).coerceIn(0.002f, 0.25f)
    }
}
