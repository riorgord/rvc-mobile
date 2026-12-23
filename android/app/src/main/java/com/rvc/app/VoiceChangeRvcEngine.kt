package com.rvc.app

import android.content.Context
import android.os.Process as AndroidProcess
import android.util.Log
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * m2:0/m2:1 替换线路引擎适配层（HookRvcBridge.Handler → 共享 RVCStream）。
 *
 * 数据路径:
 *   YouMe stub(原版变声接口) --RVC2 TCP 127.0.0.1:24682--> HookRvcBridge
 *     → 本适配器: PCM16(任意 fs/ch) → float mono → 48k → 按 370ms 攒满后 stream_push
 *     → RVCStream/DF3(48k→16k, 370ms 块) → 40k float → 按原 fs/ch PCM16
 *     → HookRvcBridge.sendOutput → relay → stub output() 写回音频缓冲。
 *
 * 内部处理使用共享的 rvc_api.stream_create/stream_push 与 RVCStream：
 *   - 创建后静音预热 6 块，之后保持热状态；onReset 只清本适配器的队列/累积器，
 *     绝不调用 Python clear_state；
 *   - 输入按 BLOCK_48K=370ms 整块推送；
 *   - 重采样/40k 输出转换沿用已验证的无状态线性重采样算法与顺序。
 *
 * 关键约束:
 *   - onInput 在桥接 I/O 线程回调，绝不在这里调 Python；只做入队 + 输出静音预填。
 *   - Python 只在处理线程调用；路由在 ViewModel 互斥，共用 rvc_api 的全局 _STREAM。
 *   - stub output FIFO 为空/不足时会把原始 PCM 透传（原声泄漏），因此保留外部
 *     lead 静音维护：onReset 立即发 LEAD_FRAMES 帧静音，输入到达时补足
 *     inputSamples + leadSamples；处理线程产出真实 40k 块后整块 sendOutput。
 *   - Python 引擎初始化/处理失败(engineError 非空)时停止 lead 静音补填与入队：
 *     不再用静音压住 stub，让其输出 FIFO 耗尽后 fail-open 透传原声（m2:4）。
 *   - generation: onReset 递增；队列里的旧代输入/处理中的旧代输出直接丢弃。
 *   - 所有发送都带当前 header(fs/ch/fmt/gen)；格式动态适配(16k/44.1k/48k, 单/多声道平均/复制)。
 */
class VoiceChangeRvcEngine(
    context: Context,
    private val pKey: Int = 0,
    private val pRms: Float = 0.75f,
    private val pIdx: Float = 0.5f,
    private val pProt: Float = 0.4f,
    private val pF0: String = "rmvpe",
    private val pBrightness: Int = 0,
    private val transport: RvcTransport,
) : RvcTransport.Handler {

    companion object {
        const val TAG = "RvcVcEngine"
        const val RVC_IN_RATE = 48000
        const val RVC_OUT_RATE = 40000
        const val RVC_F0_WIN = 64
        const val RVC_FUTURE = 12
        const val WARM_BLOCKS = 6
        const val BLOCK_48K = 17760 // 370ms @48k（与共享 RVCStream 一致）

        /** 输出静音预填/保持余量（帧数，按 20ms/帧折算）。 */
        const val LEAD_FRAMES = 5
        const val MAX_INPUT_QUEUE_FRAMES = 240
        const val MAX_INPUT_QUEUE_BYTES = 8 * 1024 * 1024
        const val MAX_OUTPUT_PAYLOAD = RvcTransport.MAX_PAYLOAD
    }

    /**
     * 致命失败回调（m3:0）：引擎初始化失败或处理异常时最多回调一次。
     * 回调发生在处理线程/初始化线程，调用方需自行切到目标线程并校验引擎身份。
     */
    @Volatile var onFatalError: ((String) -> Unit)? = null
    private val fatalErrorNotified = AtomicBoolean(false)

    private val appCtx = context.applicationContext
    private val earMonitor = EarMonitorSink(appCtx)
    private val lock = Object()

    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile private var lastThread: Thread? = null
    @Volatile private var engineReady = false
    @Volatile private var engineError: String? = null

    private data class InputChunk(
        val sampleRate: Int,
        val channels: Int,
        val format: Int,
        val generation: Int,
        val payload: ByteArray,
    )

    private data class ResetInfo(
        val sampleRate: Int,
        val channels: Int,
        val format: Int,
        val generation: Int,
    )

    private data class SessionStats(
        val gen: Int,
        val fs: Int,
        val ch: Int,
        val startNs: Long,
    )

    // ---- 同步状态（lock 保护） ----
    private val inQueue = ArrayDeque<InputChunk>()
    private var inQueueBytes = 0
    private var pendingReset: ResetInfo? = null
    private var pendingResetGen = -1
    private var active = false
    private var activeGen = -1
    private var activeFs = 0
    private var activeCh = 0
    private var activeFmt = 0
    /** 本次 reset 后收到的输入采样数（每声道）。 */
    private var inputSamples = 0L
    /** 本次 reset 后已发给 stub 的输出采样数（每声道，含静音预填/真实输出）。 */
    private var sentSamples = 0L
    /** 目标输出余量（每声道采样数）。 */
    private var leadSamples = 0L
    private val stats = SessionStats(0, 0, 0, 0)

    // 统计（lock 保护）
    private var inFrames = 0L
    private var outRealChunks = 0L
    private var outRealSamples = 0L
    private var outSilenceChunks = 0L
    private var outSilenceSamples = 0L
    private var droppedQueueFrames = 0L
    private var droppedStale = 0L
    private var droppedOldGen = 0L
    private var sendFailures = 0L
    private var pyCalls = 0L
    private var pyOutBlocks = 0L
    private var pyEmpty = 0L
    private var pyTotalMs = 0.0
    private var pyMaxMs = 0.0
    private var resets = 0L
    private var lastLogNs = 0L
    private var firstInputLoggedGen = -1
    private var firstRealLoggedGen = -1

    // ---- 处理线程私有（仅处理线程访问） ----
    private var api: PyObject? = null
    /** 48k 采样累积器：攒满 BLOCK_48K 再 stream_push。 */
    private val inAcc = FloatArray(BLOCK_48K)
    private var inAccLen = 0
    private var procResetGen = -1
    private var procOutFs = 0
    private var procOutCh = 0

    fun isEngineReady(): Boolean = engineReady
    fun lastEngineError(): String? = engineError
    fun isProcessorAlive(): Boolean = lastThread?.isAlive == true

    private fun notifyFatalError(message: String) {
        if (!fatalErrorNotified.compareAndSet(false, true)) return
        Log.e(TAG, "fatal engine error: $message")
        try {
            onFatalError?.invoke(message)
        } catch (t: Throwable) {
            Log.w(TAG, "fatal error callback failed: ${t.javaClass.simpleName}: ${t.message}", t)
        }
    }

    fun start() {
        synchronized(lock) {
            if (running) return
            running = true
            val t = Thread({ runProcessor() }, "RvcVcEngine-proc")
            t.isDaemon = true
            thread = t
            lastThread = t
            t.start()
        }
        Log.i(TAG, "started key=$pKey rms=$pRms idx=$pIdx prot=$pProt f0=$pF0 brightness=$pBrightness " +
                "role=${RoleManager.currentRoleDir(appCtx.filesDir, appCtx.getSharedPreferences("rvc_prefs", Context.MODE_PRIVATE)) ?: "files_dir"} " +
                "soc=${RoleManager.effectiveSoc()}")
    }

    fun stop() {
        var wasRunning = false
        synchronized(lock) {
            if (running) {
                wasRunning = true
                running = false
                active = false
                inQueue.clear()
                inQueueBytes = 0
                lock.notifyAll()
            }
        }
        if (wasRunning) {
            val t = thread
            thread = null
            if (t != null && t !== Thread.currentThread()) {
                try {
                    t.join(300)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
        // 不在停止线程里等 Python 锁/做 stream_cleanup：旧处理线程可能正卡在一次
        // infer 里；它退出后下一次 stream_create 会覆盖共享 _STREAM（_STREAM_IO_LOCK
        // 串行化；旧线程在 running=false 后不再处理新块）。共享 gsv 图也不 cleanup，
        // 停止时只置位，不等待共享 Python 状态清理。
        try {
            earMonitor.shutdown()
        } catch (t: Throwable) {
            Log.w(TAG, "ear monitor shutdown failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        if (wasRunning) Log.i(TAG, "stopped stats=${snapshot()}")
    }

    fun snapshot(): String {
        synchronized(lock) {
            return "gen=$activeGen fs=$activeFs ch=$activeCh active=$active " +
                    "ready=$engineReady err=${engineError ?: "-"} in_frames=$inFrames " +
                    "input_s=$inputSamples sent_s=$sentSamples lead_s=$leadSamples " +
                    "real_chunks=$outRealChunks real_s=$outRealSamples " +
                    "sil_chunks=$outSilenceChunks sil_s=$outSilenceSamples " +
                    "drop_q=$droppedQueueFrames drop_stale=$droppedStale drop_old=$droppedOldGen " +
                    "send_fail=$sendFailures resets=$resets " +
                    "py_calls=$pyCalls py_out=$pyOutBlocks py_empty=$pyEmpty " +
                    "py_ms_avg=${if (pyCalls > 0) "%.1f".format(pyTotalMs / pyCalls) else "0"} " +
                    "py_ms_max=${"%.1f".format(pyMaxMs)}"
        }
    }

    // ---------------- RvcTransport.Handler ----------------

    override fun onConnected() {
        Log.i(TAG, "bridge connected engineReady=$engineReady")
    }

    override fun onDisconnected(reason: String) {
        synchronized(lock) {
            active = false
            inQueue.clear()
            inQueueBytes = 0
            Log.i(TAG, "bridge disconnected reason=$reason stats=${snapshot()}")
        }
    }

    override fun onReset(sampleRate: Int, channels: Int, format: Int, generation: Int) {
        synchronized(lock) {
            val prevGen = activeGen
            active = true
            activeGen = generation
            activeFs = sampleRate
            activeCh = channels
            activeFmt = format
            inputSamples = 0L
            sentSamples = 0L
            leadSamples = defaultFrameSamples(sampleRate).toLong() * LEAD_FRAMES
            inQueue.clear()
            inQueueBytes = 0
            pendingReset = ResetInfo(sampleRate, channels, format, generation)
            pendingResetGen = generation
            resets++
            firstInputLoggedGen = -1
            firstRealLoggedGen = -1
            // Python 引擎已失败时不再发 lead 静音：让 stub 输出 FIFO 保持空，fail-open 透传原声。
            val lead = if (engineError == null) leadSamples else 0L
            val sent = sendSilenceLocked(generation, sampleRate, channels, format, lead)
            sentSamples += sent
            outSilenceSamples += sent
            if (sent > 0) outSilenceChunks++
            Log.i(TAG, "reset gen=$generation (prev=$prevGen) fs=$sampleRate ch=$channels fmt=$format " +
                    "lead=${leadSamples}s(${leadSamples * 1000L / sampleRate}ms) sent=$sent " +
                    "engineReady=$engineReady err=${engineError ?: "-"}")
            lock.notifyAll()
        }
    }

    override fun isInputReady(): Boolean = engineReady && engineError == null

    override fun onInput(frame: RvcTransport.Frame) {
        val payload = frame.payload
        val frames = frame.frames
        if (frames <= 0) return
        synchronized(lock) {
            if (!active || frame.generation != activeGen) {
                droppedOldGen++
                if (droppedOldGen == 1L || droppedOldGen % 100L == 0L)
                    Log.w(TAG, "drop old-gen input gen=${frame.generation} active=$activeGen activeGen=$activeGen")
                return
            }
            // Python 引擎失败(engineError 非空)：不再入队/补静音，避免无限静音压住 stub，
            // 让 stub 输出 FIFO 耗尽后 fail-open 透传原声。
            if (engineError != null) {
                droppedStale++
                return
            }
            // 入队给处理线程（有界，防止 Python 崩溃/卡死时无限涨内存）
            while (inQueue.size >= MAX_INPUT_QUEUE_FRAMES ||
                inQueueBytes + payload.size > MAX_INPUT_QUEUE_BYTES) {
                val old = inQueue.removeFirstOrNull() ?: break
                inQueueBytes -= old.payload.size
                droppedQueueFrames++
                if (droppedQueueFrames == 1L || droppedQueueFrames % 50L == 0L)
                    Log.w(TAG, "input queue full; dropped old frame (total_drop=$droppedQueueFrames)")
            }
            inQueue.addLast(InputChunk(frame.sampleRate, frame.channels, frame.format,
                    frame.generation, payload))
            inQueueBytes += payload.size
            inFrames++
            inputSamples += frames
            if (firstInputLoggedGen != frame.generation) {
                firstInputLoggedGen = frame.generation
                Log.i(TAG, "first input gen=${frame.generation} fs=${frame.sampleRate} ch=${frame.channels} " +
                        "payload=${payload.size} frames=$frames")
            }
            // 输出余量维护：stub 每周期消费与输入等量的样本，若已发量不足 input+lead 就补静音。
            var need = inputSamples + leadSamples - sentSamples
            if (need > 0) {
                // 单次最多补 100ms，避免异常突发阻塞 I/O 线程
                val cap = defaultFrameSamples(activeFs).toLong() * LEAD_FRAMES
                if (need > cap) need = cap
                val sent = sendSilenceLocked(activeGen, activeFs, activeCh, activeFmt, need)
                if (sent > 0) {
                    sentSamples += sent
                    outSilenceSamples += sent
                    outSilenceChunks++
                }
            }
            lock.notifyAll()
            maybeLogStatsLocked()
        }
    }

    /**
     * 发静音；返回实际发出的采样数（每声道，已按 MAX_OUTPUT_PAYLOAD 分段）。
     * 调用方持 lock；网络写失败只记日志/计数（stub 透传风险由连接状态/重连处理）。
     */
    private fun sendSilenceLocked(
        generation: Int, fs: Int, ch: Int, fmt: Int, samplesPerCh: Long,
    ): Long {
        if (samplesPerCh <= 0 || ch <= 0) return 0
        var remaining = samplesPerCh
        var total = 0L
        val maxSamplesPerCh = (MAX_OUTPUT_PAYLOAD / (2 * ch)).coerceAtLeast(1)
        while (remaining > 0) {
            val n = minOf(remaining, maxSamplesPerCh.toLong()).toInt()
            val payload = ByteArray(n * ch * 2) // 全 0 = PCM16 静音
            val frame = RvcTransport.Frame(fs, ch, fmt, generation, payload)
            if (transport.sendOutput(frame)) {
                total += n
                remaining -= n
            } else {
                sendFailures++
                if (sendFailures == 1L || sendFailures % 100L == 0L)
                    Log.w(TAG, "sendSilence failed gen=$generation fs=$fs ch=$ch n=$n total_fail=$sendFailures")
                break
            }
        }
        return total
    }

    private fun sendPcmLocked(
        generation: Int, fs: Int, ch: Int, pcm: ByteArray, samplesPerCh: Int,
    ): Boolean {
        if (pcm.isEmpty() || samplesPerCh <= 0) return false
        val bytesPerSampleFrame = ch * 2
        val maxSamplesPerCh = (MAX_OUTPUT_PAYLOAD / bytesPerSampleFrame).coerceAtLeast(1)
        var off = 0
        var leftSamples = samplesPerCh
        while (leftSamples > 0) {
            val n = minOf(leftSamples, maxSamplesPerCh)
            val nBytes = n * bytesPerSampleFrame
            val payload = if (off == 0 && nBytes == pcm.size) pcm else pcm.copyOfRange(off, off + nBytes)
            val frame = RvcTransport.Frame(fs, ch, RvcTransport.FORMAT_PCM16, generation, payload)
            if (!transport.sendOutput(frame)) {
                sendFailures++
                Log.w(TAG, "sendPcm failed gen=$generation n=$n samples=$leftSamples left total_fail=$sendFailures")
                return false
            }
            off += nBytes
            leftSamples -= n
        }
        outRealSamples += samplesPerCh
        outRealChunks++
        return true
    }

    // ---------------- 处理线程 ----------------

    private fun runProcessor() {
        // 1) 初始化 Python 引擎 + 模型预热（在后台线程，不阻塞服务启动/音频 I/O）
        try {
            ensureEngine()
            engineReady = true
            synchronized(lock) {
                Log.i(TAG, "python engine ready")
                lock.notifyAll()
            }
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            engineError = msg
            Log.e(TAG, "ensureEngine failed: $msg", t)
            synchronized(lock) { lock.notifyAll() }
            notifyFatalError(msg)
        }

        // 2) 处理循环
        while (true) {
            var resetInfo: ResetInfo? = null
            var chunk: InputChunk? = null
            synchronized(lock) {
                while (running) {
                    val pr = pendingReset
                    if (pr != null) {
                        resetInfo = pr
                        pendingReset = null
                        break
                    }
                    if (inQueue.isNotEmpty()) {
                        chunk = inQueue.removeFirst()
                        inQueueBytes -= chunk!!.payload.size
                        break
                    }
                    try {
                        lock.wait()
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
                if (!running) break
            }

            if (resetInfo != null) {
                handleReset(resetInfo!!)
                continue
            }
            val c = chunk ?: continue
            synchronized(lock) {
                if (!running) break
                if (c.generation != activeGen || !active) {
                    droppedStale++
                    continue
                }
            }
            if (!engineReady || engineError != null) {
                synchronized(lock) { droppedStale++ }
                continue
            }
            try {
                processChunk(c)
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                Log.e(TAG, "processChunk failed gen=${c.generation}: $msg", t)
                synchronized(lock) {
                    engineError = msg
                }
                notifyFatalError(msg)
            }
        }
    }

    private fun ensureEngine() {
        if (!Python.isStarted()) Python.start(AndroidPlatform(appCtx))
        val mod = Python.getInstance().getModule("rvc_api")
        api = mod
        val roleDir = RoleManager.currentRoleDir(
            appCtx.filesDir, appCtx.getSharedPreferences("rvc_prefs", Context.MODE_PRIVATE)
        )
        val soc = RoleManager.effectiveSoc()
        val t0 = System.nanoTime()
        Log.i(TAG, "stream_create start key=$pKey rms=$pRms idx=$pIdx prot=$pProt f0=$pF0 brightness=$pBrightness " +
                "role=${roleDir ?: "files_dir"} soc=$soc")
        // 共享 rvc_api.stream_* / _STREAM。
        mod.callAttr(
            "stream_create",
            appCtx.applicationInfo.nativeLibraryDir,
            appCtx.filesDir.absolutePath,
            AndroidProcess.myUid(),
            false, // profile
            pKey, pRms, pIdx, pProt,
            RVC_F0_WIN, RVC_FUTURE,
            roleDir,
            soc,
            pF0, pBrightness / 100f,
        )
        // 预热 6 块 370ms 静音；之后 onReset 不再清 Python 状态。
        val warm = ByteArray(BLOCK_48K * WARM_BLOCKS * 4)
        mod.callAttr("stream_push", warm)
        val ms = (System.nanoTime() - t0) / 1_000_000
        Log.i(TAG, "stream_create + warmup($WARM_BLOCKS blocks) done (${ms}ms)")
    }

    /** 处理线程收到 reset：只清本适配器的采样累积器；共享 RVCStream 保持热态。 */
    private fun handleReset(r: ResetInfo) {
        synchronized(lock) {
            if (r.generation != activeGen) {
                Log.i(TAG, "skip stale reset gen=${r.generation} active=$activeGen")
                return
            }
        }
        inAccLen = 0
        procResetGen = r.generation
        procOutFs = r.sampleRate
        procOutCh = r.channels
        synchronized(lock) {
            Log.i(TAG, "proc reset applied gen=${r.generation} fs=${r.sampleRate} ch=${r.channels} " +
                    "(local acc cleared; shared RVC state kept)")
        }
    }

    private fun processChunk(c: InputChunk) {
        val mod = api ?: return
        if (c.format != RvcTransport.FORMAT_PCM16) return
        // 防御：若 reset 消息还没处理/配置不一致，先按当前块更新本地会话参数。
        if (procResetGen != c.generation || procOutFs != c.sampleRate ||
            procOutCh != c.channels) {
            handleReset(ResetInfo(c.sampleRate, c.channels, c.format, c.generation))
        }
        val mono = pcm16ToMonoFloat(c.payload, c.channels)
        if (mono.isEmpty()) return
        // 无状态线性重采样，按 370ms 整块攒满再推 Python。
        val up48 = resampleMono(mono, c.sampleRate, RVC_IN_RATE)
        if (up48.isEmpty()) return
        var off = 0
        while (off < up48.size) {
            val n = minOf(up48.size - off, BLOCK_48K - inAccLen)
            System.arraycopy(up48, off, inAcc, inAccLen, n)
            inAccLen += n
            off += n
            if (inAccLen < BLOCK_48K) continue
            val block = ByteArray(BLOCK_48K * 4)
            ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
                .asFloatBuffer().put(inAcc, 0, BLOCK_48K)
            inAccLen = 0
            synchronized(lock) {
                if (!running || !active || c.generation != activeGen) {
                    droppedStale++
                    return
                }
            }
            val t0 = System.nanoTime()
            val out40Bytes = mod.callAttr("stream_push", block).toJava(ByteArray::class.java)
            val ms = (System.nanoTime() - t0) / 1_000_000.0
            synchronized(lock) {
                pyCalls++
                pyTotalMs += ms
                if (ms > pyMaxMs) pyMaxMs = ms
                if (out40Bytes.isEmpty()) pyEmpty++
            }
            if (out40Bytes.isEmpty()) continue
            synchronized(lock) {
                if (!running || !active || c.generation != activeGen) {
                    droppedStale++
                    return
                }
                pyOutBlocks++
            }
            // 40k float mono → 当前会话 fs/ch PCM16
            val pcm = outBytesToPcm(out40Bytes, procOutFs, procOutCh)
            if (pcm.isEmpty()) continue
            val samplesPerCh = pcm.size / (2 * procOutCh)
            var sentReal = false
            synchronized(lock) {
                if (!running || !active || c.generation != activeGen) {
                    droppedStale++
                    return
                }
                sentReal = sendPcmLocked(c.generation, procOutFs, procOutCh, pcm, samplesPerCh)
                if (sentReal) sentSamples += samplesPerCh
                if (firstRealLoggedGen != c.generation) {
                    firstRealLoggedGen = c.generation
                    Log.i(TAG, "first real output gen=${c.generation} fs=${procOutFs} ch=${procOutCh} " +
                            "samples=$samplesPerCh bytes=${pcm.size} py_ms=${"%.1f".format(ms)} " +
                            "sent_s=$sentSamples input_s=$inputSamples")
                }
                maybeLogStatsLocked()
            }
            // 实时耳返：把 Python 原始 40k float mono 输出复制到耳机；
            // 必须在引擎 lock 外调用（submit 内部可能创建 AudioTrack/停止旧 sink）。
            if (sentReal) {
                try {
                    earMonitor.submit(out40Bytes)
                } catch (t: Throwable) {
                    Log.w(TAG, "ear monitor submit failed: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }
    }

    private fun maybeLogStatsLocked() {
        val now = System.nanoTime()
        if (lastLogNs == 0L) {
            lastLogNs = now
            return
        }
        if (now - lastLogNs >= 2_000_000_000L) {
            lastLogNs = now
            Log.i(TAG, "stats ${snapshot()}")
        }
    }

    // ---------------- PCM / 重采样工具 ----------------

    private fun defaultFrameSamples(fs: Int): Int = (fs / 50).coerceAtLeast(1)

    private fun pcm16ToMonoFloat(pcm: ByteArray, ch: Int): FloatArray {
        if (pcm.size < 2 || ch <= 0) return FloatArray(0)
        val total = pcm.size / 2
        val frames = total / ch
        if (frames <= 0) return FloatArray(0)
        val sb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val out = FloatArray(frames)
        if (ch == 1) {
            for (i in 0 until frames) out[i] = sb.get().toInt() / 32768f
        } else {
            for (i in 0 until frames) {
                var sum = 0f
                for (c in 0 until ch) sum += sb.get().toInt() / 32768f
                out[i] = sum / ch
            }
        }
        return out
    }

    /** 无状态线性重采样（按当前块计算）。 */
    private fun resampleMono(src: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        if (srcRate == dstRate) return src
        if (src.isEmpty()) return FloatArray(0)
        val dstLen = (src.size.toLong() * dstRate / srcRate).toInt()
        if (dstLen <= 0) return FloatArray(0)
        val out = FloatArray(dstLen)
        val step = srcRate.toDouble() / dstRate.toDouble()
        for (i in 0 until dstLen) {
            val pos = i * step
            val i0 = pos.toInt().coerceIn(0, src.size - 1)
            val i1 = (i0 + 1).coerceAtMost(src.size - 1)
            val frac = (pos - i0).toFloat()
            out[i] = src[i0] + (src[i1] - src[i0]) * frac
        }
        return out
    }

    /** ShortArray 无状态线性重采样（按当前块计算）。 */
    private fun resampleShort(src: ShortArray, srcRate: Int, dstRate: Int): ShortArray {
        if (srcRate == dstRate) return src
        if (src.isEmpty()) return ShortArray(0)
        val dstLen = (src.size.toLong() * dstRate / srcRate).toInt()
        if (dstLen <= 0) return ShortArray(0)
        val out = ShortArray(dstLen)
        val step = srcRate.toDouble() / dstRate.toDouble()
        for (i in 0 until dstLen) {
            val pos = i * step
            val i0 = pos.toInt().coerceIn(0, src.size - 1)
            val i1 = (i0 + 1).coerceAtMost(src.size - 1)
            val frac = (pos - i0).toFloat()
            out[i] = (src[i0] + (src[i1] - src[i0]) * frac).roundToInt().toShort()
        }
        return out
    }

    /** 40k float mono → dstSr/dstCh PCM16。 */
    private fun outBytesToPcm(outBytes: ByteArray, dstSr: Int, dstCh: Int): ByteArray {
        if (outBytes.size < 4 || dstSr <= 0 || dstCh <= 0) return ByteArray(0)
        val n = outBytes.size / 4
        val f = FloatArray(n)
        ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(f)
        val short40 = ShortArray(n) { floatToShort(f[it]) }
        val shortDst = if (dstSr == RVC_OUT_RATE) short40 else resampleShort(short40, RVC_OUT_RATE, dstSr)
        if (shortDst.isEmpty()) return ByteArray(0)
        val out = ByteArray(shortDst.size * 2 * dstCh)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (s in shortDst) {
            val v = s.toInt()
            repeat(dstCh) { bb.putShort(v.toShort()) }
        }
        return out
    }

    private fun floatToShort(v: Float): Short {
        val c = when {
            v >= 1f -> 32767
            v <= -1f -> -32768
            else -> (v * 32767f).roundToInt()
        }
        return c.toShort()
    }
}
