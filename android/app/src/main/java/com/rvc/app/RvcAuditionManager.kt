package com.rvc.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 侧栏「长按录音(0-10s)·仅试听」:
 *   48k mono PCM16 录音 → 选中的角色 + 当前六参数 → 40k 立体声/单声道变声回放。
 * 原声角色直接回放原录音;非原声角色调用 Python audition_process(独立 RVCStream)。
 *
 * 接管引擎运行中允许试听:先把接管角色/参数记入 resumeRole,立即停掉
 * VoiceChangeService(清触发、释放共享 Python/QNN),等旧引擎线程彻底退出后再
 * 做试听处理;播放结束(或失败/取消)后按同一角色+最新六参数自动恢复接管。
 * 点原声取消试听时 resumeCancelled=True,不会偷偷恢复接管。
 */
object AuditionManager {
    private const val TAG = "RvcAudition"
    private const val REC_RATE = 48000
    private const val MAX_SECONDS = 10
    private const val MIN_SAMPLES = 4800 // 0.1s

    data class Status(
        val state: String = "idle", // idle / recording / processing / playing / error
        val roleId: String? = null,
        val recordedMs: Long = 0,
        val error: String? = null,
    )

    private val lock = Any()
    @Volatile private var current = Status()
    @Volatile private var stopRequested = false
    @Volatile private var cancelRequested = false
    @Volatile private var activeJob = false
    @Volatile private var worker: Thread? = null
    /** 试听前处于接管状态的角色;试听结束后自动恢复。null=当前没有待恢复接管。 */
    @Volatile private var resumeRole: String? = null
    @Volatile private var resumeCancelled = false
    @Volatile private var playingTrack: AudioTrack? = null

    fun snapshot(): Status = current

    fun isResumePending(): Boolean = resumeRole != null

    fun statusJson(): JSONObject = synchronized(lock) {
        JSONObject()
            .put("state", current.state)
            .put("roleId", current.roleId ?: JSONObject.NULL)
            .put("recordedMs", current.recordedMs)
            .put("error", current.error ?: JSONObject.NULL)
            .put("resumeRole", resumeRole ?: JSONObject.NULL)
    }

    fun markError(msg: String) {
        synchronized(lock) {
            current = Status("error", null, 0, msg)
        }
    }

    fun start(ctx: Context, roleId: String, onFinished: () -> Unit): JSONObject {
        val app = ctx.applicationContext
        var resumeForThis: String? = null
        synchronized(lock) {
            if (activeJob || current.state in setOf("recording", "processing", "playing")) {
                return JSONObject().put("ok", false).put("error", "正在试听，请稍候")
            }
            if (roleId != "original" && RoleManager.roleDirFor(app.filesDir, roleId) == null) {
                return JSONObject().put("ok", false).put("error", "角色未安装")
            }
            if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return JSONObject().put("ok", false)
                    .put("error", "RVC App 缺少录音权限，请打开 App 并允许麦克风")
            }
            val prefs = app.getSharedPreferences("rvc_prefs", Context.MODE_PRIVATE)
            val takingOver = VoiceChangeService.active.value || VoiceChangeService.isRunning()
            if (takingOver) {
                fun validRole(id: String?): String? {
                    if (id.isNullOrBlank() || id == "original") return null
                    return id.takeIf { RoleManager.roleDirFor(app.filesDir, it) != null }
                }
                val role = validRole(VoiceChangeService.currentActiveRole())
                    ?: validRole(roleId)
                    ?: validRole(RoleManager.currentRoleId(prefs))
                if (role == null) {
                    return JSONObject().put("ok", false)
                        .put("error", "无法确认当前接管角色，请重新点角色卡")
                }
                resumeRole = role
                resumeForThis = role
            } else {
                resumeRole = null
            }
            cancelRequested = false
            resumeCancelled = false
            stopRequested = false
            activeJob = true
            current = Status("recording", roleId, 0, null)
            val t = Thread({ runJob(app, roleId, onFinished) }, "RvcAuditionWorker")
            t.isDaemon = true
            worker = t
            t.start()
        }
        if (resumeForThis != null) {
            // 尽快通知接管服务清理原版触发/释放桥接;worker 录音收尾后会等待其线程彻底退出。
            Log.i(TAG, "pausing takeover role=$resumeForThis for audition")
            try {
                VoiceChangeService.stop(app)
            } catch (t: Throwable) {
                Log.w(TAG, "VoiceChangeService.stop failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        return JSONObject().put("ok", true).put("state", "recording")
    }

    /** 松手/到达 10s:请求收尾并进入处理。 */
    fun requestStop() {
        stopRequested = true
    }

    /** 服务销毁/取消:停止录音/回放,丢弃任务;同时取消待恢复的接管。 */
    fun cancel(ctx: Context? = null) {
        stopRequested = true
        cancelRequested = true
        resumeCancelled = true
        val hadResume = resumeRole != null
        resumeRole = null
        synchronized(lock) {
            if (current.state != "idle") {
                current = Status("idle", null, 0, null)
            }
            if (worker?.isAlive != true) activeJob = false
        }
        val at = playingTrack
        playingTrack = null
        if (at != null) {
            try { at.stop() } catch (_: Throwable) {}
        }
        if (hadResume && ctx != null) {
            try { VoiceChangeService.stop(ctx) } catch (_: Throwable) {}
        }
    }

    private fun waitTakeoverStopped(ctx: Context) {
        val deadline = System.currentTimeMillis() + 3000L
        while (System.currentTimeMillis() < deadline) {
            if (!VoiceChangeService.isRunning() && !VoiceChangeService.isTransportRunning() &&
                !VoiceChangeService.lastEngineAlive()
            ) {
                return
            }
            try {
                Thread.sleep(20)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw RuntimeException("试听已取消")
            }
        }
        if (VoiceChangeService.isRunning() || VoiceChangeService.isTransportRunning() ||
            VoiceChangeService.lastEngineAlive()
        ) {
            throw RuntimeException("无法暂停当前变声接管，请稍后重试")
        }
    }

    private fun runJob(ctx: Context, roleId: String, onFinished: () -> Unit) {
        var ar: AudioRecord? = null
        try {
            val minBuf = AudioRecord.getMinBufferSize(
                REC_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) throw RuntimeException("麦克风不支持 48k 采样")
            ar = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(REC_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, 48000))
                .build()
            if (ar.state != AudioRecord.STATE_INITIALIZED) throw RuntimeException("麦克风初始化失败")
            val maxSamples = REC_RATE * MAX_SECONDS
            val samples = ShortArray(maxSamples)
            var total = 0
            ar.startRecording()
            val buf = ShortArray(2400) // 50ms
            while (!stopRequested && !cancelRequested && total < maxSamples) {
                val n = ar.read(buf, 0, minOf(buf.size, maxSamples - total), AudioRecord.READ_BLOCKING)
                if (n < 0) throw RuntimeException("录音读取失败($n)")
                if (n > 0) {
                    System.arraycopy(buf, 0, samples, total, n)
                    total += n
                    val ms = total * 1000L / REC_RATE
                    synchronized(lock) {
                        if (current.state == "recording") {
                            current = current.copy(recordedMs = ms)
                        }
                    }
                }
            }
            try { ar.stop() } catch (_: Throwable) {}
            try { ar.release() } catch (_: Throwable) {}
            ar = null

            if (cancelRequested) return
            val recordedMs = total * 1000L / REC_RATE
            if (total < MIN_SAMPLES) {
                finishError(roleId, "录音时间太短", recordedMs)
                return
            }
            synchronized(lock) {
                if (current.state != "recording") return
                current = Status("processing", roleId, recordedMs, null)
            }

            // 接管先停干净,再碰共享的 Python RVCStream/QNN 图。
            if (resumeRole != null) waitTakeoverStopped(ctx)
            if (cancelRequested) return

            val bb = ByteBuffer.allocate(total * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until total) bb.putFloat(samples[i] / 32768f)
            val inBytes = bb.array()
            val outBytes: ByteArray
            val outRate: Int
            if (roleId == "original") {
                outBytes = inBytes
                outRate = REC_RATE
            } else {
                val core = RvcCore(ctx)
                val p = RvcParamsStore.load(core.prefs)
                val roleDir = RoleManager.roleDirFor(core.filesDir, roleId)
                    ?: throw RuntimeException("角色未安装")
                outBytes = core.pyAuditionProcess(
                    roleDir, inBytes, p.key, p.rms, p.idx, p.prot, p.f0, p.brightness
                )
                outRate = 40000
            }
            if (cancelRequested) return
            if (outBytes.isEmpty()) throw RuntimeException("试听没有输出")
            synchronized(lock) {
                if (current.state == "processing") {
                    current = Status("playing", roleId, recordedMs, null)
                }
            }
            Log.i(TAG, "playing role=$roleId bytes=${outBytes.size} rate=$outRate recordedMs=$recordedMs")
            play(ctx, outBytes, outRate)
            synchronized(lock) {
                if (current.state == "playing") current = Status("idle", null, 0, null)
            }
        } catch (t: Throwable) {
            try { ar?.stop() } catch (_: Throwable) {}
            try { ar?.release() } catch (_: Throwable) {}
            ar = null
            if (!cancelRequested) {
                Log.e(TAG, "audition failed: ${t.javaClass.simpleName}: ${t.message}", t)
                finishError(roleId, t.message ?: t.javaClass.simpleName, current.recordedMs)
            }
        } finally {
            try { ar?.stop() } catch (_: Throwable) {}
            try { ar?.release() } catch (_: Throwable) {}
            activeJob = false
            worker = null
            val shouldResume = resumeRole != null && !resumeCancelled && !cancelRequested
            if (shouldResume) {
                resumeTakeover(ctx)
            } else if (resumeCancelled || cancelRequested) {
                resumeRole = null
            }
            onFinished()
        }
    }

    private fun finishError(roleId: String?, msg: String, recordedMs: Long) {
        synchronized(lock) {
            current = Status("error", roleId, recordedMs, msg)
        }
    }

    private fun resumeTakeover(ctx: Context) {
        val role = resumeRole ?: return
        if (resumeCancelled || cancelRequested) {
            resumeRole = null
            return
        }
        val prefs = ctx.getSharedPreferences("rvc_prefs", Context.MODE_PRIVATE)
        val p = RvcParamsStore.load(prefs)
        Log.i(TAG, "resuming takeover role=$role key=${p.key} rms=${p.rms} " +
                "idx=${p.idx} prot=${p.prot} f0=${p.f0} brightness=${p.brightness}")
        try {
            VoiceChangeService.start(
                ctx, p.key, p.rms, p.idx, p.prot,
                role = role, f0 = p.f0, brightness = p.brightness,
            )
        } catch (t: Throwable) {
            resumeRole = null
            finishError(role, "自动恢复变声失败：${t.message ?: t.javaClass.simpleName}", 0)
            return
        }
        Thread({
            val deadline = System.currentTimeMillis() + 10000L
            while (System.currentTimeMillis() < deadline) {
                if (resumeCancelled || resumeRole != role) return@Thread
                if (VoiceChangeService.isRunning() && VoiceChangeService.currentActiveRole() == role) {
                    resumeRole = null
                    Log.i(TAG, "takeover resumed role=$role")
                    return@Thread
                }
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
            if (!resumeCancelled && resumeRole == role) {
                resumeRole = null
                finishError(role, "自动恢复变声超时，请重新点角色卡", 0)
            }
        }, "RvcAuditionResume").apply { isDaemon = true }.start()
    }

    private fun play(ctx: Context, outBytes: ByteArray, rate: Int) {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val minBuf = try {
            AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        } catch (_: Throwable) { 0 }
        val at = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(fmt)
            // 流式播放:静态轨在蓝牙/深缓冲输出上初始化会失败,且流式可让系统完成
            // 40k 单声道 float → 设备采样率/声道/位深的转换。
            .setBufferSizeInBytes(maxOf(minBuf, 16384))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        val state = at.state
        if (state != AudioTrack.STATE_INITIALIZED) {
            at.release()
            throw RuntimeException("音频输出初始化失败(state=$state)")
        }
        playingTrack = at
        try {
            val buffer = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)
            val durMs = (outBytes.size / 4 * 1000L / rate) + 200
            val endAt = System.currentTimeMillis() + durMs.coerceAtMost(12500)
            at.play()
            var writtenTotal = 0
            while (writtenTotal < outBytes.size && !cancelRequested) {
                val written = at.write(buffer, minOf(16384, outBytes.size - writtenTotal), AudioTrack.WRITE_BLOCKING)
                if (written <= 0) throw RuntimeException("音频输出写入失败($written)")
                writtenTotal += written
            }
            while (!cancelRequested && System.currentTimeMillis() < endAt) {
                val left = endAt - System.currentTimeMillis()
                if (left <= 0) break
                Thread.sleep(minOf(50L, left))
            }
        } finally {
            if (playingTrack === at) playingTrack = null
            try { at.stop() } catch (_: Throwable) {}
            try { at.release() } catch (_: Throwable) {}
        }
    }
}
