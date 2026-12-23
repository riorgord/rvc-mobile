package com.rvc.app

/**
 * 机架传输抽象：引擎只负责 PCM → RVCStream → PCM，
 * 输入采集与输出注入由 Shizuku 虚拟麦机架提供。
 */
interface RvcTransport {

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
        fun onConnected()
        fun onDisconnected(reason: String)
        fun onReset(sampleRate: Int, channels: Int, format: Int, generation: Int)
        fun onInput(frame: Frame)

        /** RVC 引擎预热完成后才接收原始采集帧，避免把暖机期的静音洪峰灌进注入队列。 */
        fun isInputReady(): Boolean = true
    }

    /** 连接状态变化（true=注入通道就绪）。 */
    var onStateChanged: ((Boolean) -> Unit)?

    /** 传输层错误（helper 退出 / 权限不足 / 采集失败等），只回调一次由服务收尾。 */
    var onError: ((String) -> Unit)?

    fun start(handler: Handler)

    fun stop()

    fun sendOutput(frame: Frame): Boolean

    /** 切换目标 App；Shizuku 机架异步执行并等待 helper 确认。 */
    fun setTarget(target: RvcTargets.Target, callback: (ok: Boolean, error: String?) -> Unit)

    fun isRunning(): Boolean

    fun isConnected(): Boolean

    companion object {
        const val FORMAT_PCM16 = 1
        const val MAX_PAYLOAD = 256 * 1024
    }
}
