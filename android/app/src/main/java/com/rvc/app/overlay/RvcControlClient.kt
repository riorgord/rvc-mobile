package com.rvc.app.overlay

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.util.Log
import com.rvc.control.IRvcControl
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * 侧栏进程(com.miui.securitycenter:ui) ↔ RVC App RvcControlService 的绑定客户端。
 * 绑定只在用户首次点角色卡 / 长按试听、或确认 App 接管引擎已运行时触发;
 * 进入 RVC 页面本身不调用 bind()。
 */
class RvcControlClient(
    private val ctx: Context,
    private val main: Handler,
    private val onBoundChanged: (Boolean) -> Unit,
) {
    companion object {
        private const val TAG = "RvcSidebarIpc"
        const val PKG = "com.rvc.app"
        const val CLS = "com.rvc.app.RvcControlService"
    }

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "RvcSidebarIpc").apply { isDaemon = true }
    }
    @Volatile private var binder: IRvcControl? = null
    private var connecting = false
    private var bound = false

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            Log.i(TAG, "onServiceConnected")
            binder = IRvcControl.Stub.asInterface(service)
            connecting = false
            bound = true
            onBoundChanged(true)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "onServiceDisconnected")
            binder = null
            bound = false
            connecting = false
            onBoundChanged(false)
        }

        override fun onBindingDied(name: ComponentName?) {
            Log.w(TAG, "onBindingDied")
            binder = null
            bound = false
            connecting = false
            unbindInternal()
            onBoundChanged(false)
        }

        override fun onNullBinding(name: ComponentName?) {
            Log.w(TAG, "onNullBinding")
            binder = null
            bound = false
            connecting = false
            onBoundChanged(false)
        }
    }

    val isConnected: Boolean get() = binder != null
    val isConnecting: Boolean get() = connecting
    val isBusy: Boolean get() = connecting || bound

    /** 绑定服务;会拉起 App 进程(仅允许在用户显式交互或确认进程存活时调用)。 */
    fun bind(): Boolean {
        if (bound || connecting) return true
        return try {
            val i = Intent().setClassName(PKG, CLS)
            connecting = ctx.bindService(i, conn, Context.BIND_AUTO_CREATE)
            Log.i(TAG, "bindService -> $connecting")
            if (!connecting) onBoundChanged(false)
            connecting
        } catch (t: Throwable) {
            Log.e(TAG, "bindService failed: ${t.javaClass.simpleName}: ${t.message}", t)
            connecting = false
            false
        }
    }

    fun unbind() {
        if (!bound && !connecting) return
        unbindInternal()
        onBoundChanged(false)
    }

    private fun unbindInternal() {
        try {
            ctx.unbindService(conn)
        } catch (_: Throwable) {}
        binder = null
        bound = false
        connecting = false
    }

    private fun call(
        tag: String,
        block: (IRvcControl) -> String?,
        cb: ((JSONObject?) -> Unit)?,
    ) {
        val b = binder
        if (b == null) {
            cb?.invoke(null)
            return
        }
        executor.execute {
            try {
                val raw = block(b)
                val j = if (raw != null) JSONObject(raw) else null
                if (cb != null) main.post { cb(j) }
            } catch (t: Throwable) {
                Log.w(TAG, "$tag failed: ${t.javaClass.simpleName}: ${t.message}")
                if (cb != null) main.post { cb(null) }
            }
        }
    }

    fun getStatus(cb: (JSONObject?) -> Unit) = call("getStatus", { it.getStatus() }, cb)
    fun getRoles(cb: (JSONObject?) -> Unit) = call("getRoles", { it.getRoles() }, cb)
    fun prepareRole(roleId: String, cb: ((JSONObject?) -> Unit)? = null) =
        call("prepareRole", { it.prepareRole(roleId) }, cb)

    fun startTakeover(roleId: String, p: OverlayCache.Params, cb: ((JSONObject?) -> Unit)? = null) =
        call(
            "startTakeover",
            { it.startTakeover(roleId, p.key, p.rms, p.idx, p.prot, p.f0, p.brightness) },
            cb,
        )

    fun setParams(p: OverlayCache.Params, cb: ((JSONObject?) -> Unit)? = null) =
        call("setParams", { it.setParams(p.key, p.rms, p.idx, p.prot, p.f0, p.brightness) }, cb)

    fun setEarMonitor(enabled: Boolean, cb: ((JSONObject?) -> Unit)? = null) =
        call("setEarMonitor", { it.setEarMonitor(enabled) }, cb)

    fun startAudition(roleId: String, cb: ((JSONObject?) -> Unit)? = null) =
        call("startAudition", { it.startAudition(roleId) }, cb)

    fun stopAudition(cb: ((JSONObject?) -> Unit)? = null) =
        call("stopAudition", { it.stopAudition() }, cb)

    fun cancelAudition(cb: ((JSONObject?) -> Unit)? = null) =
        call("cancelAudition", { it.cancelAudition() }, cb)

    fun stopTakeover(cb: ((JSONObject?) -> Unit)? = null) =
        call("stopTakeover", { it.stopTakeover() }, cb)

    fun openApp(cb: ((JSONObject?) -> Unit)? = null) =
        call("openApp", { it.openApp() }, cb)
}
