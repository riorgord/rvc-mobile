package com.rvc.app

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * m1:4 替换线路 App 端 TCP 客户端（连 root relay 127.0.0.1:24682）。
 *
 * 协议 RVC2（全部 little-endian，24B header）:
 *   +0  magic=0x52564332 ('RVC2' little-endian 0x52564332)
 *   +4  sample_rate
 *   +8  channels
 *   +12 format (1=PCM16)
 *   +16 bytes（payload 字节数；0 = reset / 新 generation 标记）
 *   +20 generation
 *
 * 设计:
 *   - relay 正常模式监听 TCP；App 连接后 relay 才创建 Unix socket 等 stub；
 *   - 后台线程负责连接/重连/读帧，断线 500ms 重试；连接超时 1s；
 *   - 读线程使用 soTimeout=1s 轮询运行标志，stop() 关闭 socket 立即退出；
 *   - sendOutput 可被任意线程调用，写锁保证帧原子；断线/未连接返回 false（调用方回退/丢弃）；
 *   - 替换线路独立运行：旧 HAL 桥接（24681 端口 / RVC1 协议）已退役。
 */
object HookRvcBridge {

    private const val TAG = "RvcHookBridge"
    const val HOST = "127.0.0.1"
    const val PORT = 24682
    const val MAGIC = 0x52564332
    const val HEADER_SIZE = 24
    const val FORMAT_PCM16 = 1
    const val MAX_PAYLOAD = 256 * 1024
    private const val CONNECT_TIMEOUT_MS = 1000
    private const val READ_TIMEOUT_MS = 1000
    private const val RECONNECT_DELAY_MS = 50L

    data class Frame(
        val sampleRate: Int,
        val channels: Int,
        val format: Int,
        val generation: Int,
        val payload: ByteArray,
    ) {
        val isReset: Boolean get() = payload.isEmpty()
        val frames: Int
            get() = if (channels > 0 && format == FORMAT_PCM16) payload.size / (2 * channels) else 0
    }

    interface Handler {
        /** TCP 已连上 relay（此时 relay 才开始创建 Unix listener 等 stub）。 */
        fun onConnected()

        /** 会话断开（服务停止时也会触发，便于日志/状态收尾）。 */
        fun onDisconnected(reason: String)

        /** 收到新段 reset 帧（bytes=0，含 fs/ch/format/generation）。 */
        fun onReset(sampleRate: Int, channels: Int, format: Int, generation: Int)

        /** 收到输入 PCM 帧；在 I/O 线程回调，实现方不得阻塞。 */
        fun onInput(frame: Frame)
    }

    data class State(
        val running: Boolean,
        val connected: Boolean,
        val connects: Int,
        val disconnects: Int,
        val rxFrames: Int,
        val txFrames: Int,
        val resets: Int,
        val droppedSends: Int,
        val lastError: String?,
    )

    private val stateLock = Any()
    private val writeLock = Any()

    @Volatile private var running = false
    @Volatile private var connected = false
    @Volatile private var socket: Socket? = null
    @Volatile private var thread: Thread? = null
    @Volatile private var handler: Handler? = null

    @Volatile private var connects = 0
    @Volatile private var disconnects = 0
    @Volatile private var rxFrames = 0
    @Volatile private var txFrames = 0
    @Volatile private var resets = 0
    @Volatile private var droppedSends = 0
    @Volatile private var lastError: String? = null

    private val _connectedFlow = MutableStateFlow(false)
    val connectedFlow: StateFlow<Boolean> = _connectedFlow.asStateFlow()

    fun isRunning(): Boolean = running
    fun isConnected(): Boolean = connected

    fun stateSnapshot(): State = State(
        running = running,
        connected = connected,
        connects = connects,
        disconnects = disconnects,
        rxFrames = rxFrames,
        txFrames = txFrames,
        resets = resets,
        droppedSends = droppedSends,
        lastError = lastError,
    )

    /** 启动连接线程（幂等：已运行则忽略）。 */
    fun start(handler: Handler) {
        synchronized(stateLock) {
            if (running) {
                Log.w(TAG, "start ignored: already running")
                return
            }
            this.handler = handler
            running = true
            connected = false
            _connectedFlow.value = false
            connects = 0
            disconnects = 0
            rxFrames = 0
            txFrames = 0
            resets = 0
            droppedSends = 0
            lastError = null
            val t = Thread({ runLoop(handler) }, "RvcHookBridge-io")
            t.isDaemon = true
            thread = t
            t.start()
        }
    }

    /** 停止连接并等待后台线程退出（最多 500ms，不阻塞主线程过久）。 */
    fun stop() {
        val t: Thread?
        synchronized(stateLock) {
            if (!running && thread == null && socket == null) return
            running = false
            connected = false
            _connectedFlow.value = false
            t = thread
            thread = null
            val s = socket
            socket = null
            if (s != null) closeQuietly(s)
            handler = null
        }
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(500)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        Log.i(
            TAG,
            "stopped state=${stateSnapshot()}",
        )
    }

    fun sendOutput(frame: Frame): Boolean {
        val payload = frame.payload
        if (payload.isEmpty() || payload.size > MAX_PAYLOAD ||
            frame.sampleRate <= 0 || frame.channels <= 0 || frame.format != FORMAT_PCM16
        ) {
            droppedSends++
            return false
        }
        val headerAndPayload = ByteBuffer.allocate(HEADER_SIZE + payload.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(MAGIC)
            .putInt(frame.sampleRate)
            .putInt(frame.channels)
            .putInt(frame.format)
            .putInt(payload.size)
            .putInt(frame.generation)
            .put(payload)
            .array()
        synchronized(writeLock) {
            val s = socket
            if (!running || !connected || s == null || s.isClosed) {
                droppedSends++
                return false
            }
            return try {
                val out = s.getOutputStream()
                out.write(headerAndPayload)
                out.flush()
                txFrames++
                if (txFrames == 1 || txFrames % 100 == 0) {
                    Log.i(TAG, "tx frames=$txFrames payload=${payload.size} gen=${frame.generation}")
                }
                true
            } catch (e: Throwable) {
                droppedSends++
                lastError = "write: ${e.message ?: e.javaClass.simpleName}"
                Log.w(TAG, "write failed: ${e.message}; closing socket for reconnect")
                closeQuietly(s)
                false
            }
        }
    }

    private fun runLoop(h: Handler) {
        var lastConnectFailLog = 0L
        while (running) {
            var s: Socket? = null
            var connectedThisSession = false
            var reason = "closed"
            try {
                val newSock = Socket()
                newSock.tcpNoDelay = true
                newSock.connect(InetSocketAddress(HOST, PORT), CONNECT_TIMEOUT_MS)
                newSock.soTimeout = READ_TIMEOUT_MS
                synchronized(stateLock) {
                    if (!running) {
                        closeQuietly(newSock)
                        return
                    }
                    socket = newSock
                    connected = true
                    _connectedFlow.value = true
                    connects++
                    connectedThisSession = true
                }
                s = newSock
                Log.i(TAG, "connected $HOST:$PORT")
                h.onConnected()
                readLoop(newSock, h)
                reason = "eof"
            } catch (e: Throwable) {
                reason = e.message ?: e.javaClass.simpleName
                if (running) {
                    lastError = reason
                    val now = System.currentTimeMillis()
                    if (connectedThisSession || now - lastConnectFailLog >= 5000L) {
                        Log.w(TAG, "connect/read error: $reason (retrying)")
                        lastConnectFailLog = now
                    }
                }
            } finally {
                if (s != null) {
                    var wasConnected = false
                    synchronized(stateLock) {
                        if (socket === s) {
                            socket = null
                            connected = false
                            _connectedFlow.value = false
                            wasConnected = true
                            disconnects++
                        }
                    }
                    closeQuietly(s)
                    if (wasConnected) {
                        Log.i(TAG, "disconnected reason=$reason")
                        lastError = reason
                        Log.i(TAG, "session stats=${stateSnapshot()}")
                        try {
                            h.onDisconnected(reason)
                        } catch (t: Throwable) {
                            Log.w(TAG, "handler.onDisconnected threw: ${t.message}")
                        }
                    }
                }
            }
            if (!running) break
            try {
                Thread.sleep(RECONNECT_DELAY_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
    }

    private fun readLoop(s: Socket, h: Handler) {
        val ins = s.getInputStream()
        val header = ByteArray(HEADER_SIZE)
        while (running) {
            readFully(ins, header, HEADER_SIZE)
            val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val magic = bb.int
            val fs = bb.int
            val ch = bb.int
            val fmt = bb.int
            val bytes = bb.int
            val gen = bb.int
            if (magic != MAGIC) {
                throw IOException("bad magic=0x%08x".format(magic))
            }
            if (bytes < 0 || bytes > MAX_PAYLOAD) {
                throw IOException("bad payload bytes=$bytes")
            }
            if (fs <= 0 || fs > 384000 || ch <= 0 || ch > 8 || fmt != FORMAT_PCM16) {
                throw IOException("bad format fs=$fs ch=$ch fmt=$fmt")
            }
            if (bytes == 0) {
                resets++
                Log.i(TAG, "reset fs=$fs ch=$ch fmt=$fmt gen=$gen")
                h.onReset(fs, ch, fmt, gen)
            } else {
                val payload = ByteArray(bytes)
                readFully(ins, payload, bytes)
                rxFrames++
                if (rxFrames == 1 || rxFrames % 100 == 0) {
                    Log.i(TAG, "rx frames=$rxFrames payload=$bytes gen=$gen")
                }
                h.onInput(Frame(fs, ch, fmt, gen, payload))
            }
        }
    }

    private fun readFully(ins: InputStream, buf: ByteArray, len: Int) {
        var off = 0
        while (off < len) {
            if (!running) throw IOException("stopped")
            try {
                val n = ins.read(buf, off, len - off)
                if (n < 0) throw EOFException("peer closed")
                off += n
            } catch (_: SocketTimeoutException) {
                // 正常空闲超时：回到循环检查 running 后继续读（保留已读偏移）
            }
        }
    }

    private fun closeQuietly(s: Socket) {
        try {
            s.close()
        } catch (_: Throwable) {
        }
    }
}
