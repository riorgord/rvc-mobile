package com.rvc.app

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shizuku 虚拟麦机架（默认机架）。
 *
 *  - 官方 Shizuku 以 Root 模式拉起 APK 内 helper（uid=0）：
 *    ① helper 以目标 App 的 attribution（uid + package）打开 48k mono PCM16 MIC AudioRecord，
 *       经 socket（TYPE_CAPTURE）把原始 PCM 发给 App；该 attribution 让 AudioFlinger 忽略
 *       MIUI 并发录音静音；
 *    ② helper 注册按目标 UID 匹配的 AudioPolicy+loopback AudioTrack，把 App 发来的
 *       RVC 变声 PCM 注入目标 App 的录音链路，空闲时写入 -80dBFS 舒适底噪；
 *  - App 前台服务只负责 RVC 处理后回传（TYPE_AUDIO），不再启动自己的 AudioRecord。
 *  - 本类只做采集/注入传输层；RVC 引擎的 DSP、重采样、队列与 generation 语义不变。
 */
class ShizukuMicTransport(context: Context) : RvcTransport {
    private val appCtx = context.applicationContext
    private val tag = "RvcShizukuTransport"
    private val tagHelper = "RvcShizukuHelper"

    private companion object {
        const val TYPE_SET_TARGET = 1
        const val TYPE_AUDIO = 2
        const val TYPE_STOP = 3
        const val TYPE_CAPTURE = 5
        const val TYPE_HELLO = 10
        const val TYPE_TARGET_OK = 11
        const val TYPE_TARGET_ERR = 12
        const val TYPE_FATAL = 13
        const val TYPE_BYE = 14
        const val MAX_FRAME_BYTES = 1024 * 1024
        const val CAPTURE_RATE = 48000
    }

    private val writeLock = Any()
    private val targetLock = Any()
    private val errorNotified = AtomicBoolean(false)

    @Volatile private var running = false
    @Volatile private var connected = false
    @Volatile private var active = false
    @Volatile private var connectedReady = false
    @Volatile private var generation = 0
    @Volatile private var handler: RvcTransport.Handler? = null
    @Volatile private var authToken: String = ""
    @Volatile private var captureDroppedWarmup = 0L

    private var controlThread: Thread? = null
    private var serverSocket: ServerSocket? = null
    private var socket: Socket? = null
    private var out: DataOutputStream? = null
    private var process: java.lang.Process? = null

    // 目标切换请求（单请求；服务层会避免重复下发）
    private var pendingTarget: RvcTargets.Target? = null
    private var pendingCallback: ((Boolean, String?) -> Unit)? = null
    private var pendingSent = false
    private var pendingSentUid = -1

    override var onStateChanged: ((Boolean) -> Unit)? = null
    override var onError: ((String) -> Unit)? = null

    override fun start(handler: RvcTransport.Handler) {
        synchronized(targetLock) {
            if (running) {
                Log.w(tag, "start ignored: already running")
                return
            }
            running = true
            connected = false
            active = false
            connectedReady = false
            generation = 0
            errorNotified.set(false)
            pendingTarget = null
            pendingCallback = null
            pendingSent = false
            pendingSentUid = -1
            this.handler = handler
        }
        Log.i(tag, "start shizuku transport")
        // 原始麦克风采集已移入 root helper（以目标 App attribution 采集，避开 MIUI 并发录音静音）；
        // App 只负责处理和发送注入音频，不再启动自己的 AudioRecord。
        controlThread = Thread({ runControl() }, "rvc-shizuku-control").apply {
            isDaemon = true
            start()
        }
    }

    override fun stop() {
        val wasRunning = running
        running = false
        active = false
        connected = false
        connectedReady = false
        synchronized(targetLock) {
            pendingTarget = null
            pendingCallback = null
            pendingSent = false
            pendingSentUid = -1
        }

        // Best-effort STOP，然后关 socket；helper 读到 STOP/EOF 后会释放策略并退出。
        try {
            if (out != null) {
                synchronized(writeLock) {
                    out?.let { o ->
                        o.writeInt(TYPE_STOP)
                        o.writeInt(0)
                        o.flush()
                    }
                }
            }
        } catch (_: Throwable) {
        }
        val proc = process
        closeQuietly(out)
        out = null
        closeQuietly(socket)
        socket = null
        closeQuietly(serverSocket)
        serverSocket = null

        val ct = controlThread
        controlThread = null
        if (ct != null && ct !== Thread.currentThread()) {
            try {
                ct.join(500)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        if (proc != null) {
            // 给 helper 一点时间自行 unregister；随后兜底销毁进程（进程死亡也会释放 policy）。
            Thread({
                try {
                    Thread.sleep(180)
                } catch (_: InterruptedException) {
                }
                try {
                    proc.destroy()
                } catch (_: Throwable) {
                }
            }, "rvc-shizuku-kill-helper").apply { isDaemon = true; start() }
        }
        process = null

        if (wasRunning) {
            handler = null
            onStateChanged?.invoke(false)
            Log.i(tag, "stopped")
        }
    }

    override fun sendOutput(frame: RvcTransport.Frame): Boolean {
        val payload = frame.payload
        if (payload.isEmpty() || payload.size > RvcTransport.MAX_PAYLOAD ||
            frame.sampleRate <= 0 || frame.channels <= 0 ||
            frame.format != RvcTransport.FORMAT_PCM16
        ) {
            return false
        }
        if (!running || !connected) return false
        return try {
            writeFrame(TYPE_AUDIO, payload)
            true
        } catch (t: Throwable) {
            Log.w(tag, "sendOutput failed: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    override fun setTarget(
        target: RvcTargets.Target,
        callback: (ok: Boolean, error: String?) -> Unit,
    ) {
        var writeFailed: Throwable? = null
        synchronized(targetLock) {
            if (!running) {
                callback(false, "虚拟麦未运行")
                return
            }
            if (pendingSent) {
                callback(false, "busy")
                return
            }
            pendingTarget = target
            pendingCallback = callback
            pendingSent = false
            pendingSentUid = -1
            if (connectedReady) {
                try {
                    sendSetTarget(target.uid, target.packageName)
                    pendingSent = true
                    pendingSentUid = target.uid
                } catch (t: Throwable) {
                    writeFailed = t
                    pendingTarget = null
                    pendingCallback = null
                }
            }
        }
        if (writeFailed != null) {
            Log.w(tag, "setTarget write failed: ${writeFailed!!.message}")
            callback(false, "发送目标失败：${writeFailed!!.message ?: writeFailed!!.javaClass.simpleName}")
        } else {
            Log.i(tag, "setTarget uid=${target.uid} pkg=${target.packageName} ready=$connectedReady")
        }
    }

    override fun isRunning(): Boolean = running

    override fun isConnected(): Boolean = connected

    // ---------------- control / IPC ----------------

    private fun runControl() {
        var localServer: ServerSocket? = null
        var localSocket: Socket? = null
        var localProcess: java.lang.Process? = null
        var input: DataInputStream? = null
        try {
            val st = ShizukuChassis.status(appCtx)
            if (!st.installed) throw IllegalStateException("未安装官方 Shizuku（moe.shizuku.privileged.api）")
            if (!st.binderAlive) throw IllegalStateException("Shizuku 服务未运行；请打开官方 Shizuku 并启动 Root 服务")
            if (!st.permissionGranted) throw IllegalStateException("尚未授权本应用使用 Shizuku，请到设置页授权")

            val token = UUID.randomUUID().toString()
            authToken = token
            localServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).also {
                serverSocket = it
                it.soTimeout = 8000
            }
            val port = localServer.localPort
            localProcess = ShizukuChassis.launchHelperProcess(appCtx, listOf(port.toString(), token))
                ?: throw IllegalStateException("Shizuku 未能启动 helper 进程")
            process = localProcess
            logProcessStreams(localProcess)

            localSocket = localServer.accept()
            if (!running) return
            localSocket.tcpNoDelay = true
            socket = localSocket
            input = DataInputStream(BufferedInputStream(localSocket.getInputStream()))
            val output = DataOutputStream(BufferedOutputStream(localSocket.getOutputStream()))
            synchronized(writeLock) { out = output }

            var first = readFrame(input)
            if (first.first != TYPE_HELLO) {
                throw IllegalStateException("helper 握手失败（type=${first.first}）")
            }
            val hello = String(first.second, StandardCharsets.UTF_8)
            val helloMap = parseKeyValues(hello)
            if (helloMap["token"] != token) {
                throw IllegalStateException("helper 握手校验失败")
            }
            val uid = helloMap["uid"]?.toIntOrNull() ?: -1
            val perm = helloMap["perm"]?.toIntOrNull() ?: -1
            Log.i(tag, "helper connected uid=$uid perm=$perm sdk=${helloMap["sdk"]}")
            if (perm != PackageManager.PERMISSION_GRANTED) {
                throw IllegalStateException("Shizuku 需要 Root 模式（helper uid=$uid，音频路由权限=$perm）")
            }
            if (uid != 0) {
                throw IllegalStateException("Shizuku 当前不是 Root 模式（helper uid=$uid）；请在官方 Shizuku 中启用 Root 模式")
            }
            connectedReady = true
            synchronized(targetLock) { sendPendingTargetIfAnyLocked() }

            while (running) {
                val (type, payload) = readFrame(input)
                when (type) {
                    TYPE_TARGET_OK -> handleTargetOk(payload)
                    TYPE_TARGET_ERR -> handleTargetErr(payload)
                    TYPE_CAPTURE -> handleCapture(payload)
                    TYPE_FATAL -> {
                        val msg = String(payload, StandardCharsets.UTF_8)
                        failOnce("Shizuku helper 故障：$msg")
                        break
                    }
                    TYPE_BYE -> {
                        Log.i(tag, "helper said bye")
                        if (running) failOnce("Shizuku helper 已退出，已释放虚拟麦克风")
                        break
                    }
                    else -> Log.w(tag, "unknown frame type=$type len=${payload.size}")
                }
            }
        } catch (t: Throwable) {
            if (running) {
                val msg = t.message ?: t.javaClass.simpleName
                Log.e(tag, "control failed: $msg", t)
                failOnce("虚拟麦启动失败：$msg")
            }
        } finally {
            closeQuietly(localSocket)
            closeQuietly(localServer)
            if (socket === localSocket) socket = null
            if (serverSocket === localServer) serverSocket = null
            synchronized(writeLock) { out = null }
            localProcess?.let { p ->
                // helper 正常退出或失败后兜底清理，避免孤儿 root 进程继续持有注入策略。
                Thread({
                    try {
                        Thread.sleep(180)
                    } catch (_: InterruptedException) {
                    }
                    try {
                        p.destroy()
                    } catch (_: Throwable) {
                    }
                }, "rvc-shizuku-kill-helper").apply { isDaemon = true; start() }
            }
        }
    }

    private fun sendSetTarget(uid: Int, pkg: String) {
        val pkgBytes = pkg.toByteArray(StandardCharsets.UTF_8)
        val payload = ByteBuffer.allocate(4 + pkgBytes.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(uid).put(pkgBytes).array()
        writeFrame(TYPE_SET_TARGET, payload)
    }

    private fun writeFrame(type: Int, payload: ByteArray) {
        synchronized(writeLock) {
            val o = out ?: throw IOException("socket not connected")
            o.writeInt(type)
            o.writeInt(payload.size)
            o.write(payload)
            o.flush()
        }
    }

    private fun sendPendingTargetIfAnyLocked() {
        if (!connectedReady || pendingSent) return
        val t = pendingTarget ?: return
        try {
            sendSetTarget(t.uid, t.packageName)
            pendingSent = true
            pendingSentUid = t.uid
        } catch (e: Throwable) {
            // 由 runControl 外层 catch 统一 failOnce（会回调 pendingCallback + onError）。
            throw IOException("发送目标失败：${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    private fun readFrame(input: DataInputStream): Pair<Int, ByteArray> {
        val type = input.readInt()
        val len = input.readInt()
        if (len < 0 || len > MAX_FRAME_BYTES) throw IOException("bad frame len=$len")
        val payload = ByteArray(len)
        if (len > 0) input.readFully(payload)
        return type to payload
    }

    private fun handleCapture(payload: ByteArray) {
        if (!active || !connected) return
        if (payload.size < 2 || (payload.size and 1) != 0) return
        val h = handler ?: return
        if (!h.isInputReady()) {
            val n = ++captureDroppedWarmup
            if (n == 1L || n % 250L == 0L) {
                Log.i(tag, "capture warmup drop frames=$n (waiting RVC engine ready)")
            }
            return
        }
        // helper 已完成 root MIC 采集；这里只把 PCM16 mono 48k 交给 RVC 引擎（DSP 不变）。
        h.onInput(
            RvcTransport.Frame(
                CAPTURE_RATE, 1, RvcTransport.FORMAT_PCM16, generation, payload,
            )
        )
    }

    private fun handleTargetOk(payload: ByteArray) {
        val text = String(payload, StandardCharsets.UTF_8)
        val uid = parseKeyValues(text)["uid"]?.toIntOrNull() ?: -1
        var callback: ((Boolean, String?) -> Unit)? = null
        var becameReady = false
        synchronized(targetLock) {
            if (!pendingSent || pendingTarget?.uid != uid) {
                Log.w(tag, "ignore unexpected TARGET_OK uid=$uid pendingUid=$pendingSentUid sent=$pendingSent")
                return
            }
            callback = pendingCallback
            pendingTarget = null
            pendingCallback = null
            pendingSent = false
            pendingSentUid = -1
            if (!connected) {
                connected = true
                becameReady = true
                val h = handler
                try {
                    h?.onConnected()
                    generation++
                    h?.onReset(CAPTURE_RATE, 1, RvcTransport.FORMAT_PCM16, generation)
                    active = true
                } catch (t: Throwable) {
                    Log.e(tag, "onReset failed: ${t.message}", t)
                    failOnce("虚拟麦启动失败：${t.message ?: t.javaClass.simpleName}")
                    return
                }
            }
        }
        if (becameReady) onStateChanged?.invoke(true)
        Log.i(tag, "target ready uid=$uid active=$active")
        callback?.invoke(true, null)
    }

    private fun handleTargetErr(payload: ByteArray) {
        val text = String(payload, StandardCharsets.UTF_8)
        val kv = parseKeyValues(text)
        val uid = kv["uid"]?.toIntOrNull() ?: -1
        val err = kv["err"] ?: text
        var callback: ((Boolean, String?) -> Unit)? = null
        synchronized(targetLock) {
            if (!pendingSent || pendingTarget?.uid != uid) {
                Log.w(tag, "ignore unexpected TARGET_ERR uid=$uid text=$text")
                return
            }
            callback = pendingCallback
            pendingTarget = null
            pendingCallback = null
            pendingSent = false
            pendingSentUid = -1
        }
        Log.e(tag, "target error uid=$uid err=$err")
        // helper 已释放旧策略；停止采集，由服务报错退出（不自动切旧机架）。
        active = false
        connected = false
        callback?.invoke(false, err)
    }

    private fun failOnce(reason: String) {
        if (!errorNotified.compareAndSet(false, true)) return
        val wasRunning = running
        Log.e(tag, "transport failure: $reason")
        running = false
        active = false
        connected = false
        connectedReady = false
        handler?.onDisconnected(reason)
        onStateChanged?.invoke(false)
        closeQuietly(socket)
        closeQuietly(serverSocket)
        synchronized(targetLock) {
            val cb = pendingCallback
            pendingTarget = null
            pendingCallback = null
            pendingSent = false
            pendingSentUid = -1
            cb?.invoke(false, reason)
        }
        if (wasRunning) onError?.invoke(reason)
    }

    // ---------------- helpers ----------------

    private fun logProcessStreams(p: java.lang.Process) {
        Thread({
            try {
                p.inputStream.bufferedReader().useLines { seq ->
                    seq.forEach { line ->
                        if (line.isNotBlank()) Log.i(tagHelper, line)
                    }
                }
            } catch (_: Throwable) {
            }
        }, "rvc-shizuku-helper-out").apply { isDaemon = true; start() }
        Thread({
            try {
                p.errorStream.bufferedReader().useLines { seq ->
                    seq.forEach { line ->
                        if (line.isNotBlank()) Log.w(tagHelper, line)
                    }
                }
            } catch (_: Throwable) {
            }
        }, "rvc-shizuku-helper-err").apply { isDaemon = true; start() }
    }

    private fun parseKeyValues(text: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (token in text.trim().split(Regex("\\s+"))) {
            val i = token.indexOf('=')
            if (i > 0) out[token.substring(0, i)] = token.substring(i + 1)
        }
        return out
    }

    private fun closeQuietly(c: java.io.Closeable?) {
        try {
            c?.close()
        } catch (_: Throwable) {
        }
    }
}
