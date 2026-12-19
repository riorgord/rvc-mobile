package com.rvc.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

/**
 * 实时耳返:只允许路由到真正的耳机/蓝牙监听设备,绝不回落到外放。
 * 播放内容为 RVC 处理后的 40k float mono 输出。
 */
object RvcEarMonitor {
    private const val TAG = "RvcEarMonitor"
    const val PREF_KEY = "vc_ear_monitor_enabled"
    const val SAMPLE_RATE = 40000

    fun isEnabled(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences("rvc_prefs", Context.MODE_PRIVATE)
            .getBoolean(PREF_KEY, false)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        ctx.applicationContext.getSharedPreferences("rvc_prefs", Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_KEY, enabled).commit()
    }

    /** 严格白名单:只把真实耳机/蓝牙耳机/U盘耳机当作可监听输出。 */
    fun isHeadphoneDevice(dev: AudioDeviceInfo?): Boolean {
        if (dev == null || !dev.isSink) return false
        return when (dev.type) {
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_HEARING_AID -> true
            else -> false
        }
    }

    fun findHeadphone(ctx: Context): AudioDeviceInfo? {
        return try {
            val am = ctx.applicationContext.getSystemService(AudioManager::class.java) ?: return null
            val candidates = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                ?.filter { isHeadphoneDevice(it) }.orEmpty()
            // 蓝牙耳机常同时暴露 A2DP 与 SCO；优先非 SCO 的可用耳机，
            // 避免选中仅通话态可用的 SCO 导致媒体耳返无声/路由失败。
            candidates.firstOrNull { it.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                ?: candidates.firstOrNull()
        } catch (t: Throwable) {
            Log.w(TAG, "findHeadphone failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }
}

/**
 * 单个变声引擎实例的耳返输出端。submit() 由处理线程调用(~370ms 一块),
 * 内部 writer 线程阻塞写入 AudioTrack。任何设备断开/路由异常/关闭开关都会立即停止。
 */
class EarMonitorSink(context: Context) {
    companion object {
        private const val TAG = "RvcEarMonitor"
        private const val QUEUE_LIMIT = 4
        private const val DEVICE_RECHECK_MS = 250L
        private const val ROUTE_CHECK_MS = 1000L
    }

    private val appCtx = context.applicationContext
    private val am = appCtx.getSystemService(AudioManager::class.java)
    private val lock = Object()
    private val queue = ArrayDeque<ByteArray>()
    @Volatile private var running = false
    private var worker: Thread? = null
    private var track: AudioTrack? = null
    private var sinkDeviceId = -1
    private var lastDeviceCheckAt = 0L
    private var lastRouteCheckAt = 0L

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
            if (removedDevices.any { RvcEarMonitor.isHeadphoneDevice(it) }) {
                val hp = RvcEarMonitor.findHeadphone(appCtx)
                if (hp == null) {
                    stopInternal("device-removed")
                } else if (hp.id != sinkDeviceId) {
                    stopInternal("device-switched")
                }
            }
        }
    }

    init {
        try {
            am?.registerAudioDeviceCallback(deviceCallback, mainHandler)
        } catch (t: Throwable) {
            Log.w(TAG, "registerAudioDeviceCallback failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** 由引擎处理线程调用;不在引擎 lock 内调用。 */
    fun submit(data: ByteArray) {
        if (data.isEmpty()) return
        if (!RvcEarMonitor.isEnabled(appCtx)) {
            stopInternal("disabled")
            return
        }
        val now = SystemClock.elapsedRealtime()
        var restartDevice: AudioDeviceInfo? = null
        var needStop: String? = null
        synchronized(lock) {
            val active = running && track != null
            if (!active || now - lastDeviceCheckAt >= DEVICE_RECHECK_MS) {
                lastDeviceCheckAt = now
                val hp = RvcEarMonitor.findHeadphone(appCtx)
                if (hp == null) {
                    if (active) needStop = "no-headphone"
                } else if (!active || sinkDeviceId != hp.id) {
                    restartDevice = hp
                }
            }
        }
        if (needStop != null) {
            stopInternal(needStop)
            return
        }
        if (restartDevice != null) {
            restartWith(restartDevice)
        }
        synchronized(lock) {
            if (!running) return
            if (queue.size >= QUEUE_LIMIT) queue.removeFirst()
            queue.addLast(data.copyOf())
            lock.notifyAll()
        }
    }

    fun stop() {
        stopInternal("engine-stop")
    }

    fun shutdown() {
        try {
            am?.unregisterAudioDeviceCallback(deviceCallback)
        } catch (_: Throwable) {
        }
        stopInternal("shutdown")
    }

    private fun restartWith(device: AudioDeviceInfo) {
        stopInternal("restart")
        val at = createTrack(device) ?: return
        synchronized(lock) {
            if (running) {
                try { at.release() } catch (_: Throwable) {}
                return
            }
            track = at
            sinkDeviceId = device.id
            running = true
            lastRouteCheckAt = SystemClock.elapsedRealtime()
            val t = Thread({ writerLoop(at) }, "RvcEarMonitor")
            t.isDaemon = true
            worker = t
            t.start()
        }
        Log.i(TAG, "monitor started device=${device.type}/${device.productName} id=${device.id}")
    }

    private fun createTrack(device: AudioDeviceInfo): AudioTrack? {
        val minBuf = AudioTrack.getMinBufferSize(
            RvcEarMonitor.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT,
        )
        if (minBuf <= 0) {
            Log.w(TAG, "getMinBufferSize failed ($minBuf)")
            return null
        }
        val at = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(RvcEarMonitor.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, 32000))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (t: Throwable) {
            Log.w(TAG, "AudioTrack build failed: ${t.javaClass.simpleName}: ${t.message}")
            return null
        }
        if (at.state != AudioTrack.STATE_INITIALIZED) {
            try { at.release() } catch (_: Throwable) {}
            Log.w(TAG, "AudioTrack not initialized state=${at.state}")
            return null
        }
        val preferred = try { at.setPreferredDevice(device) } catch (_: Throwable) { false }
        if (!preferred) {
            try { at.release() } catch (_: Throwable) {}
            Log.w(TAG, "setPreferredDevice failed for ${device.type}/${device.productName}")
            return null
        }
        try {
            at.play()
        } catch (t: Throwable) {
            try { at.release() } catch (_: Throwable) {}
            Log.w(TAG, "AudioTrack play failed: ${t.javaClass.simpleName}: ${t.message}")
            return null
        }
        if (at.playState != AudioTrack.PLAYSTATE_PLAYING) {
            try { at.release() } catch (_: Throwable) {}
            Log.w(TAG, "AudioTrack not playing playState=${at.playState}")
            return null
        }
        val routed = try { at.routedDevice } catch (_: Throwable) { null }
        if (routed != null && !RvcEarMonitor.isHeadphoneDevice(routed)) {
            try { at.release() } catch (_: Throwable) {}
            Log.w(TAG, "route not headphone after setPreferredDevice: type=${routed.type}, abort")
            return null
        }
        return at
    }

    private fun writerLoop(at: AudioTrack) {
        try {
            var first = true
            val maxWriteFloats = at.bufferCapacityInFrames.coerceAtLeast(1)
            while (true) {
                val chunk: ByteArray
                synchronized(lock) {
                    while (running && queue.isEmpty()) {
                        try {
                            lock.wait(500)
                        } catch (_: InterruptedException) {
                            return
                        }
                    }
                    if (!running) return
                    chunk = queue.removeFirst()
                }
                if (chunk.size < 4 || chunk.size % 4 != 0) {
                    Log.w(TAG, "skip misaligned chunk bytes=${chunk.size}")
                    continue
                }
                // AudioTrack(ENCODING_PCM_FLOAT) 的 byte[] 重载永远返回
                // ERROR_INVALID_OPERATION(-3)。必须转成 float[] 走 write(float[],...)；
                // 输入 chunks 是小端 float32 mono。
                val n = chunk.size / 4
                val floats = FloatArray(n)
                ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(floats)
                var offset = 0
                while (offset < n) {
                    val want = minOf(n - offset, maxWriteFloats)
                    val written = try {
                        at.write(floats, offset, want, AudioTrack.WRITE_BLOCKING)
                    } catch (t: Throwable) {
                        if (running) Log.w(TAG, "write failed: ${t.javaClass.simpleName}: ${t.message}")
                        return
                    }
                    if (written <= 0) {
                        if (!running) return
                        Log.w(TAG, "write returned $written offset=$offset/$n; stop monitor")
                        stopInternal("write-failed")
                        return
                    }
                    offset += written
                    if (first) {
                        first = false
                        val routed = try { at.routedDevice } catch (_: Throwable) { null }
                        Log.i(TAG, "monitor first write frames=$written bytes=${written * 4} " +
                                "routed=${routed?.type ?: -1}/${routed?.productName ?: "-"}")
                        if (routed != null && !RvcEarMonitor.isHeadphoneDevice(routed)) {
                            Log.w(TAG, "route is not headphone type=${routed.type}; stop to avoid howl")
                            stopInternal("route-not-headphone")
                            return
                        }
                    }
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastRouteCheckAt >= ROUTE_CHECK_MS) {
                    lastRouteCheckAt = now
                    val routed = try { at.routedDevice } catch (_: Throwable) { null }
                    if (routed != null && !RvcEarMonitor.isHeadphoneDevice(routed)) {
                        Log.w(TAG, "route changed to non-headphone type=${routed.type}; stop to avoid howl")
                        stopInternal("route-not-headphone")
                        return
                    }
                }
            }
        } finally {
            if (running) stopInternal("writer-exit")
        }
    }

    private fun stopInternal(reason: String) {
        var w: Thread? = null
        var at: AudioTrack? = null
        var wasActive = false
        synchronized(lock) {
            wasActive = running || track != null
            if (!wasActive) return
            running = false
            queue.clear()
            w = worker
            worker = null
            at = track
            track = null
            sinkDeviceId = -1
            lock.notifyAll()
        }
        try { at?.pause() } catch (_: Throwable) {}
        try { at?.flush() } catch (_: Throwable) {}
        try { at?.release() } catch (_: Throwable) {}
        if (w != null && w !== Thread.currentThread()) {
            try {
                w.join(300)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        Log.i(TAG, "monitor stopped reason=$reason")
    }
}
