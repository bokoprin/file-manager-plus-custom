package com.shinsuke.filemanager

import android.content.Context
import android.graphics.Color
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.OverScroller
import androidx.core.content.ContextCompat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs

class GlMediaGridView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : GLSurfaceView(context, attrs), FastScrollTarget {

    private data class VisibleWindow(
        val firstIdx: Int,
        val lastIdx: Int,
        val gen: Int,
        val highSpeed: Boolean,
        val dir: Int
    )

    private class UploadJob(
        val tileDim: Int,
        val layers: IntArray,
        val hashes: LongArray,
        val hitMask: ByteArray,
        val count: Int,
        val buf: ByteBuffer,
        val epoch: Int
    )

    private class LayerPool(private var capacity: Int) {
        private var slotToHash = LongArray(capacity)
        private val hashToLayer = ConcurrentHashMap<Long, Int>(capacity)
        private var cursor = 0

        @Synchronized
        fun setCapacity(newCap: Int) {
            capacity = newCap.coerceAtLeast(1)
            if (slotToHash.size != capacity) {
                slotToHash = LongArray(capacity)
            } else {
                slotToHash.fill(0L)
            }
            hashToLayer.clear()
            cursor = 0
        }

        @Synchronized
        fun clear() {
            hashToLayer.clear()
            slotToHash.fill(0L)
            cursor = 0
        }

        fun lookup(hash: Long): Int = hashToLayer[hash] ?: -1

        fun contains(hash: Long): Boolean = hashToLayer.containsKey(hash)

        @Synchronized
        fun allocLayers(count: Int, outLayers: IntArray) {
            var filled = 0
            for (s in 0 until capacity) {
                if (slotToHash[s] == 0L) {
                    outLayers[filled++] = s
                    if (filled == count) break
                }
            }
            while (filled < count) {
                val s = cursor
                cursor = (cursor + 1) % capacity
                val old = slotToHash[s]
                if (old != 0L) {
                    hashToLayer.remove(old, s)
                    slotToHash[s] = 0L
                }
                outLayers[filled++] = s
            }
        }

        @Synchronized
        fun commitHits(hashes: LongArray, layers: IntArray, hitMask: ByteArray, count: Int) {
            for (i in 0 until count) {
                val layer = layers[i]
                val old = slotToHash[layer]
                if (old != 0L) {
                    hashToLayer.remove(old, layer)
                    slotToHash[layer] = 0L
                }
                if (hitMask[i].toInt() != 0) {
                    val h = hashes[i]
                    slotToHash[layer] = h
                    hashToLayer[h] = layer
                }
            }
        }
    }

    private companion object {
        const val ULTRA_DIM = 32
        const val ULTRA_LAYERS = 2048
        const val MICRO_DIM = 64
        const val MICRO_LAYERS = 1536
        const val BATCH_MAX = 128
        const val MAX_INSTANCES = 512
        const val FLOATS_PER_INSTANCE = 6
    }

    private val density = resources.displayMetrics.density
    private val padH = 2f * density
    private val cellGap = 1f * density

    @Volatile private var entries: List<GridEntry> = emptyList()
    @Volatile private var mode: Int = MediaBrowserActivity.M_IMAGES
    @Volatile private var span: Int = 4
    @Volatile private var selectedKeys: Set<String> = emptySet()

    var onItemClick: ((MediaRow) -> Unit)? = null
    var onItemLongClick: ((MediaRow) -> Unit)? = null
    var onPinchSpanDelta: ((Int) -> Unit)? = null
    var onScrollChanged: (() -> Unit)? = null
    var onGlInitFailed: (() -> Unit)? = null
    @Volatile private var rendererAttached = false

    @Volatile private var scrollYPos = 0f
    private var scrollDir = 0
    private val scroller = OverScroller(context)
    private var highSpeed = false
    private var isPinching = false
    private var pinchScale = 1f
    private var lastMoveTimeNs = 0L

    private val dataGen = AtomicInteger(0)
    private val glEpoch = AtomicInteger(0)
    private val windowRef = AtomicReference<VisibleWindow?>(null)
    private val wakeSem = Semaphore(1)
    private val destroyed = AtomicBoolean(false)
    private val inFlightDecodes = ConcurrentHashMap.newKeySet<Long>()
    private val failedHashes = ConcurrentHashMap.newKeySet<Long>()

    private val tier0Layers = LayerPool(ULTRA_LAYERS)
    private val tier1Layers = LayerPool(MICRO_LAYERS)
    private val uploadQueue = ConcurrentLinkedQueue<UploadJob>()
    private val freeDirectBufs = ConcurrentLinkedQueue<ByteBuffer>().apply {
        repeat(4) {
            add(ByteBuffer.allocateDirect(BATCH_MAX * MICRO_DIM * MICRO_DIM * 2).order(ByteOrder.nativeOrder()))
        }
    }

    private val needBuf = ArrayList<Long>(512)
    private val needDecodeBuf = ArrayList<MediaRow>(64)

    private val loaderThread = Thread({
        val appCtx = context.applicationContext
        val tmpHashes = LongArray(BATCH_MAX)
        val tmpLayers = IntArray(BATCH_MAX)
        val tmpMask = ByteArray(BATCH_MAX)
        while (!destroyed.get()) {
            try {
                wakeSem.acquire()
                wakeSem.drainPermits()
            } catch (_: InterruptedException) {
                break
            }
            if (destroyed.get()) break
            val w = windowRef.get() ?: continue
            val snapshot = entries
            if (snapshot.isEmpty() || w.gen != dataGen.get()) continue
            val epoch = glEpoch.get()

            val padBefore = when {
                w.dir < 0 -> (span * 8).coerceAtLeast(48)
                w.dir > 0 -> (span * 2).coerceAtLeast(16)
                else -> (span * 4).coerceAtLeast(32)
            }
            val padAfter = when {
                w.dir > 0 -> (span * 8).coerceAtLeast(48)
                w.dir < 0 -> (span * 2).coerceAtLeast(16)
                else -> (span * 4).coerceAtLeast(32)
            }
            val from = (w.firstIdx - padBefore).coerceAtLeast(0)
            val to = (w.lastIdx + padAfter).coerceAtMost(snapshot.size - 1)

            needBuf.clear()
            for (i in from..to) {
                if (w.gen != dataGen.get()) break
                val item = snapshot[i] as? GridEntry.MediaItem ?: continue
                val h = ThumbEngine.thumbHash(mode, item.row)
                if (!tier0Layers.contains(h) && !tier1Layers.contains(h)) {
                    needBuf.add(h)
                }
            }
            if (needBuf.isNotEmpty() && w.gen == dataGen.get()) {
                enqueueMmapBatches(ULTRA_DIM, tier0Layers, needBuf, tmpHashes, tmpLayers, tmpMask, epoch)
            }

            if (!w.highSpeed && w.gen == dataGen.get()) {
                val visFrom = w.firstIdx.coerceAtLeast(0)
                val visTo = (w.lastIdx + span * 2).coerceAtMost(snapshot.size - 1)
                needBuf.clear()
                needDecodeBuf.clear()
                for (i in visFrom..visTo) {
                    if (w.gen != dataGen.get()) break
                    val item = snapshot[i] as? GridEntry.MediaItem ?: continue
                    val h = ThumbEngine.thumbHash(mode, item.row)
                    if (!tier1Layers.contains(h)) {
                        needBuf.add(h)
                    }
                }
                if (needBuf.isNotEmpty() && w.gen == dataGen.get()) {
                    enqueueMmapBatches(MICRO_DIM, tier1Layers, needBuf, tmpHashes, tmpLayers, tmpMask, epoch)
                }
                for (i in visFrom..w.lastIdx.coerceAtMost(snapshot.size - 1)) {
                    if (w.gen != dataGen.get()) break
                    val item = snapshot[i] as? GridEntry.MediaItem ?: continue
                    val h = ThumbEngine.thumbHash(mode, item.row)
                    if (!tier1Layers.contains(h) && !failedHashes.contains(h) && inFlightDecodes.add(h)) {
                        needDecodeBuf.add(item.row)
                        if (needDecodeBuf.size >= 64) break
                    }
                }
                for (row in needDecodeBuf) {
                    val h = ThumbEngine.thumbHash(mode, row)
                    ThumbEngine.decodeAndCacheForAtlas(appCtx, mode, row) { ok ->
                        inFlightDecodes.remove(h)
                        if (!ok && !highSpeed) {
                            failedHashes.add(h)
                        }
                        signalLoader()
                    }
                }
            }
        }
    }, "GlGridLoader").apply {
        isDaemon = true
    }

    private fun enqueueMmapBatches(
        tileDim: Int,
        pool: LayerPool,
        hashes: List<Long>,
        @Suppress("UNUSED_PARAMETER") tmpHashes: LongArray,
        @Suppress("UNUSED_PARAMETER") tmpLayers: IntArray,
        @Suppress("UNUSED_PARAMETER") tmpMask: ByteArray,
        epoch: Int
    ) {
        var idx = 0
        val n = hashes.size
        while (idx < n) {
            val buf = freeDirectBufs.poll() ?: break
            val count = (n - idx).coerceAtMost(BATCH_MAX)
            val bHashes = LongArray(count)
            val bMask = ByteArray(count)
            for (i in 0 until count) bHashes[i] = hashes[idx + i]
            buf.clear()
            val hits = FmCore.fillDirectBufferFromMmap(bHashes, tileDim, buf, bMask)
            if (hits <= 0) {
                freeDirectBufs.offer(buf)
                idx += count
                continue
            }
            val bLayers = IntArray(hits)
            pool.allocLayers(hits, bLayers)
            val assignedLayers = IntArray(count)
            var li = 0
            for (i in 0 until count) {
                if (bMask[i].toInt() != 0) {
                    assignedLayers[i] = bLayers[li++]
                }
            }
            uploadQueue.offer(UploadJob(tileDim, assignedLayers, bHashes, bMask, count, buf, epoch))
            if (rendererAttached) requestRender()
            idx += count
        }
    }

    private val renderer = object : Renderer {
        private var program = 0
        private var uViewportLoc = 0
        private var uScrollYLoc = 0
        private var uTexUltraLoc = 0
        private var uTexMicroLoc = 0
        private var quadVbo = 0
        private var instVbo = 0
        private var vao = 0
        private var texUltra = 0
        private var texMicro = 0
        private var viewW = 1
        private var viewH = 1
        private val bgColor: Int = run {
            val tv = android.util.TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.colorBackground, tv, true) && tv.type in android.util.TypedValue.TYPE_FIRST_COLOR_INT..android.util.TypedValue.TYPE_LAST_COLOR_INT) {
                tv.data
            } else {
                0xFF121212.toInt()
            }
        }
        private val instanceFloats = FloatArray(MAX_INSTANCES * FLOATS_PER_INSTANCE)
        private val instanceBuf: FloatBuffer = ByteBuffer
            .allocateDirect(MAX_INSTANCES * FLOATS_PER_INSTANCE * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            glEpoch.incrementAndGet()
            tier0Layers.clear()
            tier1Layers.clear()
            while (true) {
                val job = uploadQueue.poll() ?: break
                freeDirectBufs.offer(job.buf)
            }

            GLES30.glClearColor(
                Color.red(bgColor) / 255f,
                Color.green(bgColor) / 255f,
                Color.blue(bgColor) / 255f,
                1f
            )
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2)

            val vsSrc = """
                #version 300 es
                layout(location = 0) in vec2 aQuad;
                layout(location = 1) in vec4 aRect;
                layout(location = 2) in float aLayer;
                layout(location = 3) in float aMode;
                uniform vec2 uViewport;
                uniform float uScrollY;
                out vec2 vUv;
                flat out float vLayer;
                flat out float vMode;
                void main() {
                    vec2 px = vec2(aRect.x + aQuad.x * aRect.z, (aRect.y - uScrollY) + aQuad.y * aRect.w);
                    vec2 ndc = vec2((px.x / uViewport.x) * 2.0 - 1.0, 1.0 - (px.y / uViewport.y) * 2.0);
                    gl_Position = vec4(ndc, 0.0, 1.0);
                    vUv = aQuad;
                    vLayer = aLayer;
                    vMode = aMode;
                }
            """.trimIndent()

            val fsSrc = """
                #version 300 es
                precision mediump float;
                precision mediump sampler2DArray;
                uniform sampler2DArray uTexUltra;
                uniform sampler2DArray uTexMicro;
                in vec2 vUv;
                flat in float vLayer;
                flat in float vMode;
                out vec4 fragColor;
                void main() {
                    int m = int(vMode + 0.5);
                    int tier = m & 3;
                    bool sel = (m & 4) != 0;
                    vec4 col;
                    if (tier == 2) {
                        col = texture(uTexMicro, vec3(vUv, vLayer));
                    } else if (tier == 1) {
                        col = texture(uTexUltra, vec3(vUv, vLayer));
                    } else {
                        col = vec4(0.149, 0.196, 0.220, 1.0);
                    }
                    if (sel) {
                        col = mix(col, vec4(0.129, 0.588, 0.953, 1.0), 0.38);
                    }
                    fragColor = col;
                }
            """.trimIndent()

            val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc)
            val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc)
            program = GLES30.glCreateProgram()
            GLES30.glAttachShader(program, vs)
            GLES30.glAttachShader(program, fs)
            GLES30.glLinkProgram(program)
            GLES30.glDeleteShader(vs)
            GLES30.glDeleteShader(fs)

            val linkStatus = IntArray(1)
            GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linkStatus, 0)
            if (program == 0 || linkStatus[0] == 0) {
                program = 0
                post { onGlInitFailed?.invoke() }
                return
            }

            uViewportLoc = GLES30.glGetUniformLocation(program, "uViewport")
            uScrollYLoc = GLES30.glGetUniformLocation(program, "uScrollY")
            uTexUltraLoc = GLES30.glGetUniformLocation(program, "uTexUltra")
            uTexMicroLoc = GLES30.glGetUniformLocation(program, "uTexMicro")

            val vaos = IntArray(1)
            GLES30.glGenVertexArrays(1, vaos, 0)
            vao = vaos[0]
            GLES30.glBindVertexArray(vao)

            val vbos = IntArray(2)
            GLES30.glGenBuffers(2, vbos, 0)
            quadVbo = vbos[0]
            instVbo = vbos[1]

            val quadData = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
            val quadBuf = ByteBuffer.allocateDirect(quadData.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            quadBuf.put(quadData).position(0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quadData.size * 4, quadBuf, GLES30.GL_STATIC_DRAW)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0)

            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, instVbo)
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, MAX_INSTANCES * FLOATS_PER_INSTANCE * 4, null, GLES30.GL_STREAM_DRAW)
            val stride = FLOATS_PER_INSTANCE * 4
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 4, GLES30.GL_FLOAT, false, stride, 0)
            GLES30.glVertexAttribDivisor(1, 1)

            GLES30.glEnableVertexAttribArray(2)
            GLES30.glVertexAttribPointer(2, 1, GLES30.GL_FLOAT, false, stride, 16)
            GLES30.glVertexAttribDivisor(2, 1)

            GLES30.glEnableVertexAttribArray(3)
            GLES30.glVertexAttribPointer(3, 1, GLES30.GL_FLOAT, false, stride, 20)
            GLES30.glVertexAttribDivisor(3, 1)
            GLES30.glBindVertexArray(0)

            val maxArr = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_MAX_ARRAY_TEXTURE_LAYERS, maxArr, 0)
            val gpuMaxLayers = if (maxArr[0] > 0) maxArr[0] else 256
            val uLayers = ULTRA_LAYERS.coerceAtMost(gpuMaxLayers)
            val mLayers = MICRO_LAYERS.coerceAtMost(gpuMaxLayers)
            tier0Layers.setCapacity(uLayers)
            tier1Layers.setCapacity(mLayers)

            val texs = IntArray(2)
            GLES30.glGenTextures(2, texs, 0)
            texUltra = texs[0]
            texMicro = texs[1]

            initTexArray(texUltra, ULTRA_DIM, uLayers)
            initTexArray(texMicro, MICRO_DIM, mLayers)
            if (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
                program = 0
                post { onGlInitFailed?.invoke() }
                return
            }
            updateVisibleWindow()
        }

        private fun initTexArray(texId: Int, dim: Int, layers: Int) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D_ARRAY, texId)
            GLES30.glTexStorage3D(GLES30.GL_TEXTURE_2D_ARRAY, 1, GLES30.GL_RGB565, dim, dim, layers)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D_ARRAY, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D_ARRAY, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D_ARRAY, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D_ARRAY, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        }

        private fun compileShader(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            return s
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            viewW = width.coerceAtLeast(1)
            viewH = height.coerceAtLeast(1)
            GLES30.glViewport(0, 0, viewW, viewH)
        }

        override fun onDrawFrame(gl: GL10?) {
            if (program == 0) {
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                return
            }
            val curEpoch = glEpoch.get()
            var uploadedTiles = 0
            while (uploadedTiles < 64) {
                val job = uploadQueue.poll() ?: break
                if (job.epoch == curEpoch) {
                    val isUltra = job.tileDim == ULTRA_DIM
                    val texId = if (isUltra) texUltra else texMicro
                    val itemBytes = job.tileDim * job.tileDim * 2
                    val pool = if (isUltra) tier0Layers else tier1Layers
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D_ARRAY, texId)
                    for (i in 0 until job.count) {
                        if (job.hitMask[i].toInt() == 0) continue
                        job.buf.limit((i + 1) * itemBytes)
                        job.buf.position(i * itemBytes)
                        GLES30.glTexSubImage3D(
                            GLES30.GL_TEXTURE_2D_ARRAY,
                            0,
                            0,
                            0,
                            job.layers[i],
                            job.tileDim,
                            job.tileDim,
                            1,
                            GLES30.GL_RGB,
                            GLES30.GL_UNSIGNED_SHORT_5_6_5,
                            job.buf
                        )
                        uploadedTiles++
                    }
                    pool.commitHits(job.hashes, job.layers, job.hitMask, job.count)
                }
                job.buf.clear()
                freeDirectBufs.offer(job.buf)
            }
            if (uploadQueue.isNotEmpty()) {
                requestRender()
            }

            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            val list = entries
            val sp = span
            if (list.isEmpty() || sp <= 0 || viewW <= 0) return
            val cs = (viewW - padH * 2f) / sp
            if (cs <= 0f) return

            val sy = scrollYPos
            val totalRows = (list.size + sp - 1) / sp
            val firstRow = (sy / cs).toInt().coerceIn(0, (totalRows - 1).coerceAtLeast(0))
            val lastRow = ((sy + viewH) / cs).toInt().coerceIn(firstRow, (totalRows - 1).coerceAtLeast(0))

            var instCount = 0
            val w = cs - cellGap * 2f
            for (r in firstRow..lastRow) {
                val y = r * cs + cellGap
                for (c in 0 until sp) {
                    val idx = r * sp + c
                    if (idx >= list.size || instCount >= MAX_INSTANCES) break
                    val item = list[idx] as? GridEntry.MediaItem ?: continue
                    val row = item.row
                    val h = ThumbEngine.thumbHash(mode, row)
                    val l1 = tier1Layers.lookup(h)
                    var tierMode = 0
                    var layer = 0f
                    if (l1 >= 0) {
                        tierMode = 2
                        layer = l1.toFloat()
                    } else {
                        val l0 = tier0Layers.lookup(h)
                        if (l0 >= 0) {
                            tierMode = 1
                            layer = l0.toFloat()
                        }
                    }
                    val rk = if (row.id >= 0) "id:${row.id}" else "p:${row.path ?: row.name}"
                    if (selectedKeys.contains(rk)) tierMode = tierMode or 4

                    val base = instCount * FLOATS_PER_INSTANCE
                    instanceFloats[base] = padH + c * cs + cellGap
                    instanceFloats[base + 1] = y
                    instanceFloats[base + 2] = w
                    instanceFloats[base + 3] = w
                    instanceFloats[base + 4] = layer
                    instanceFloats[base + 5] = tierMode.toFloat()
                    instCount++
                }
                if (instCount >= MAX_INSTANCES) break
            }

            if (instCount == 0) return

            GLES30.glUseProgram(program)
            GLES30.glUniform2f(uViewportLoc, viewW.toFloat(), viewH.toFloat())
            GLES30.glUniform1f(uScrollYLoc, sy)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D_ARRAY, texUltra)
            GLES30.glUniform1i(uTexUltraLoc, 0)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D_ARRAY, texMicro)
            GLES30.glUniform1i(uTexMicroLoc, 1)

            instanceBuf.clear()
            instanceBuf.put(instanceFloats, 0, instCount * FLOATS_PER_INSTANCE)
            instanceBuf.flip()

            GLES30.glBindVertexArray(vao)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, instVbo)
            GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, instCount * FLOATS_PER_INSTANCE * 4, instanceBuf)
            GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, instCount)
            GLES30.glBindVertexArray(0)
        }
    }

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            lastMoveTimeNs = System.nanoTime()
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            val now = System.nanoTime()
            val dtMs = ((now - lastMoveTimeNs) / 1_000_000L).coerceAtLeast(1L)
            val vel = abs(distanceY) * 1000f / dtMs
            lastMoveTimeNs = now

            val next = (scrollYPos + distanceY).coerceIn(0f, maxScrollY())
            if (next != scrollYPos) {
                scrollDir = if (next > scrollYPos) 1 else -1
                scrollYPos = next
                updateSpeedState(vel)
                updateVisibleWindow()
                onScrollChanged?.invoke()
                requestRender()
            }
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            val maxY = maxScrollY().toInt()
            if (maxY <= 0) return false
            setHighSpeedMode(abs(velocityY) > height * 2.5f)
            scroller.fling(0, scrollYPos.toInt(), 0, (-velocityY).toInt(), 0, 0, 0, maxY)
            postInvalidateOnAnimation()
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val row = hitTestRow(e.x, e.y) ?: return false
            onItemClick?.invoke(row)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            val row = hitTestRow(e.x, e.y) ?: return
            onItemLongClick?.invoke(row)
        }
    })

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            isPinching = true
            pinchScale = 1f
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            pinchScale *= detector.scaleFactor
            if (pinchScale < 0.82f) {
                onPinchSpanDelta?.invoke(1)
                pinchScale = 1f
            } else if (pinchScale > 1.22f) {
                onPinchSpanDelta?.invoke(-1)
                pinchScale = 1f
            }
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            isPinching = false
            pinchScale = 1f
        }
    })

    init {
        setEGLContextClientVersion(3)
        preserveEGLContextOnPause = true
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
        rendererAttached = true
        loaderThread.start()
    }

    fun setData(newEntries: List<GridEntry>, newMode: Int, newSpan: Int, newSelectedKeys: Set<String>) {
        entries = newEntries
        mode = newMode
        span = newSpan.coerceAtLeast(1)
        selectedKeys = newSelectedKeys
        dataGen.incrementAndGet()
        inFlightDecodes.clear()
        failedHashes.clear()
        scrollYPos = scrollYPos.coerceIn(0f, maxScrollY())
        updateVisibleWindow()
        requestRender()
    }

    fun setSelectedKeys(keys: Set<String>) {
        selectedKeys = keys
        requestRender()
    }

    fun setExternalFastScrolling(fast: Boolean) {
        setHighSpeedMode(fast)
        if (!fast) {
            updateVisibleWindow()
            requestRender()
        }
    }

    fun firstVisibleItemIndex(): Int {
        val rh = rowHeight()
        if (rh <= 0f || entries.isEmpty()) return 0
        val firstRow = (scrollYPos / rh).toInt().coerceAtLeast(0)
        return (firstRow * span).coerceIn(0, entries.size - 1)
    }

    fun scrollToItemIndex(pos: Int) {
        val rh = rowHeight()
        if (rh <= 0f || entries.isEmpty()) return
        val row = (pos.coerceIn(0, entries.size - 1)) / span
        val next = (row * rh).coerceIn(0f, maxScrollY())
        scrollDir = if (next > scrollYPos) 1 else if (next < scrollYPos) -1 else 0
        scrollYPos = next
        updateVisibleWindow()
        requestRender()
    }

    private fun rowHeight(): Float = if (width <= 0 || span <= 0) 0f else (width - padH * 2f) / span

    private fun totalRows(): Int = if (entries.isEmpty() || span <= 0) 0 else (entries.size + span - 1) / span

    private fun maxScrollY(): Float {
        val rh = rowHeight()
        if (rh <= 0f || height <= 0) return 0f
        return (totalRows() * rh - height).coerceAtLeast(0f)
    }

    private fun hitTestRow(x: Float, y: Float): MediaRow? {
        val rh = rowHeight()
        if (rh <= 0f || entries.isEmpty()) return null
        val col = ((x - padH) / rh).toInt().coerceIn(0, span - 1)
        val row = ((y + scrollYPos) / rh).toInt()
        val idx = row * span + col
        return (entries.getOrNull(idx) as? GridEntry.MediaItem)?.row
    }

    private fun updateSpeedState(velPxPerSec: Float) {
        val h = height.coerceAtLeast(1)
        if (velPxPerSec > h * 2.5f) setHighSpeedMode(true)
        else if (velPxPerSec < h * 0.8f) setHighSpeedMode(false)
    }

    private fun setHighSpeedMode(fast: Boolean) {
        if (highSpeed == fast) return
        highSpeed = fast
        ThumbEngine.setFastScrolling(fast)
        ThumbEngine.setScrolling(fast)
        if (!fast) inFlightDecodes.clear()
    }

    private fun updateVisibleWindow() {
        val rh = rowHeight()
        if (rh <= 0f || entries.isEmpty()) return
        val total = totalRows()
        val firstRow = (scrollYPos / rh).toInt().coerceIn(0, (total - 1).coerceAtLeast(0))
        val lastRow = ((scrollYPos + height) / rh).toInt().coerceIn(firstRow, (total - 1).coerceAtLeast(0))
        val firstIdx = (firstRow * span).coerceIn(0, entries.size - 1)
        val lastIdx = ((lastRow + 1) * span - 1).coerceIn(firstIdx, entries.size - 1)
        windowRef.set(VisibleWindow(firstIdx, lastIdx, dataGen.get(), highSpeed, scrollDir))
        signalLoader()
    }

    private fun signalLoader() {
        if (wakeSem.availablePermits() == 0) wakeSem.release()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        scrollYPos = scrollYPos.coerceIn(0f, maxScrollY())
        updateVisibleWindow()
        requestRender()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            isPinching = false
            pinchScale = 1f
        }
        scaleDetector.onTouchEvent(event)
        if (event.pointerCount >= 2 || isPinching) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                isPinching = false
            }
            return true
        }
        val handled = gestureDetector.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            if (scroller.isFinished && highSpeed) {
                setHighSpeedMode(false)
                updateVisibleWindow()
                requestRender()
            }
        }
        return handled || super.onTouchEvent(event)
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            val next = scroller.currY.toFloat().coerceIn(0f, maxScrollY())
            scrollDir = if (next > scrollYPos) 1 else if (next < scrollYPos) -1 else scrollDir
            scrollYPos = next
            updateSpeedState(scroller.currVelocity)
            updateVisibleWindow()
            onScrollChanged?.invoke()
            requestRender()
            postInvalidateOnAnimation()
        } else if (highSpeed && !isPinching) {
            scrollDir = 0
            setHighSpeedMode(false)
            updateVisibleWindow()
            requestRender()
        }
    }

    override fun onDetachedFromWindow() {
        destroyed.set(true)
        wakeSem.release()
        loaderThread.interrupt()
        super.onDetachedFromWindow()
    }

    // ---- FastScrollTarget ----

    override fun canFastScroll(): Boolean = maxScrollY() > 24f * density
    override fun fastScrollItemCount(): Int = entries.size
    override fun fastScrollSpanCount(): Int = span
    override fun fastScrollFraction(): Float {
        val m = maxScrollY()
        return if (m <= 0f) 0f else (scrollYPos / m).coerceIn(0f, 1f)
    }
    override fun fastScrollToPosition(pos: Int) {
        setHighSpeedMode(true)
        scrollToItemIndex(pos)
    }
    override fun stopFastScroll() {
        scroller.forceFinished(true)
    }
}
