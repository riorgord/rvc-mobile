package com.rvc.sidebar

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.LayoutInflater
import android.view.ViewGroup
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap

/**
 * LSPosed libxposed API 102 入口。
 * 作用域:com.miui.securitycenter;仅在 :ui 进程注入 RVC 第三页:
 *  - 主路径:hook LayoutInflater.inflate,按面板布局资源名
 *    gb_voice_changer_window_layout_new 动态捕获实际变声面板,不依赖随版本变化的 R8 混淆类名;
 *  - 兼容路径:保留旧版已知构造器锚点作兜底,不与主路径重复注入。
 */
class RvcSidebarModule : XposedModule() {
    companion object {
        private const val TAG = "RvcSidebarModule"
        private const val TARGET_PKG = "com.miui.securitycenter"
        private const val PANEL_LAYOUT_NAME = "gb_voice_changer_window_layout_new"

        /**
         * 旧版构造器兜底锚点(R8 类名随安全中心版本变化,不能作为跨版本主锚点):
         * - 9.0.3 (K50U 实机锚点): com.miui.gamebooster.customview.f0
         * - 12.2.8 / HyperOS 3 (K80P 注释锚点): com.miui.gamebooster.customview.C
         * 新版本由布局 inflate hook 接管。
         */
        private val LEGACY_CTOR_CLASSES = listOf(
            "com.miui.gamebooster.customview.f0",
            "com.miui.gamebooster.customview.C",
        )
    }

    @Volatile private var hooked = false
    @Volatile private var panelLayoutId = 0

    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val pendingAttach: MutableSet<ViewGroup> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<ViewGroup, Boolean>()))

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        log(Log.INFO, TAG, "module loaded process=${param.processName} systemServer=${param.isSystemServer}")
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (param.packageName != TARGET_PKG) return
        val proc = currentProcessName()
        log(Log.INFO, TAG, "package ready pkg=${param.packageName} process=$proc first=${param.isFirstPackage}")
        if (proc != null && !proc.endsWith(":ui")) {
            log(Log.INFO, TAG, "skip non-:ui process $proc")
            return
        }
        if (hooked) return
        try {
            val inflateArmed = installLayoutInflateHook()
            val legacyArmed = installLegacyConstructorHook(param)
            if (inflateArmed || legacyArmed) {
                hooked = true
                log(Log.INFO, TAG, "hook armed: layoutInflate=$inflateArmed legacyCtor=$legacyArmed")
                return
            }
            log(
                Log.ERROR,
                TAG,
                "hook install failed: neither layout inflate hook nor legacy ctor target usable ($LEGACY_CTOR_CLASSES)",
            )
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "hook install failed: ${t.javaClass.simpleName}: ${t.message}", t)
        }
    }

    /**
     * 动态锚点:拦截 LayoutInflater.inflate(int, ViewGroup) 及
     * inflate(int, ViewGroup, boolean)。命中布局资源 ID 时记录 inflate 的 root(即实际
     * 变声面板 ViewGroup),等当前主线程消息(构造器及其后续初始化)结束后再执行注入。
     */
    private fun installLayoutInflateHook(): Boolean {
        val methods = ArrayList<Method>(2)
        try {
            methods += LayoutInflater::class.java.getDeclaredMethod(
                "inflate",
                Int::class.javaPrimitiveType,
                ViewGroup::class.java,
            )
        } catch (t: Throwable) {
            log(
                Log.WARN,
                TAG,
                "LayoutInflater.inflate(int, ViewGroup) lookup failed: " +
                    "${t.javaClass.simpleName}: ${t.message}",
            )
        }
        try {
            methods += LayoutInflater::class.java.getDeclaredMethod(
                "inflate",
                Int::class.javaPrimitiveType,
                ViewGroup::class.java,
                Boolean::class.javaPrimitiveType,
            )
        } catch (t: Throwable) {
            log(
                Log.WARN,
                TAG,
                "LayoutInflater.inflate(int, ViewGroup, boolean) lookup failed: " +
                    "${t.javaClass.simpleName}: ${t.message}",
            )
        }
        if (methods.isEmpty()) {
            log(Log.ERROR, TAG, "layout inflate hook not installed: inflate methods not found")
            return false
        }

        var installed = 0
        for (method in methods) {
            try {
                hook(method)
                    .setId("rvc_sidebar_inflate_" + method.parameterCount)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain -> interceptInflate(chain) }
                installed++
                log(
                    Log.INFO,
                    TAG,
                    "layout inflate hook installed: ${method.name}(" +
                        method.parameterTypes.joinToString { it.simpleName } + ")",
                )
            } catch (t: Throwable) {
                log(
                    Log.WARN,
                    TAG,
                    "layout inflate hook install failed for ${method.name}/${method.parameterCount}: " +
                        "${t.javaClass.simpleName}: ${t.message}",
                )
            }
        }
        if (installed == 0) {
            log(Log.ERROR, TAG, "layout inflate hook install failed: no overload hooked")
            return false
        }
        log(Log.INFO, TAG, "layout inflate dynamic anchor armed layout=$PANEL_LAYOUT_NAME hooks=$installed")
        return true
    }

    private fun interceptInflate(chain: XposedInterface.Chain): Any? {
        var attachCtx: Context? = null
        var attachRoot: ViewGroup? = null
        try {
            val layoutId = chain.getArg(0) as? Int ?: -1
            if (layoutId != -1) {
                val inflater = chain.thisObject as? LayoutInflater
                val ctx = inflater?.context
                val targetId = if (ctx != null) resolvePanelLayoutId(ctx) else 0
                if (targetId != 0 && layoutId == targetId) {
                    val root = chain.getArg(1) as? ViewGroup
                    if (root != null && ctx != null) {
                        attachCtx = ctx
                        attachRoot = root
                    }
                }
            }
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "inflate hook inspect failed: ${t.javaClass.simpleName}: ${t.message}")
        }

        val result = chain.proceed()
        val ctx = attachCtx
        val root = attachRoot
        if (ctx != null && root != null) {
            try {
                schedulePanelAttach(ctx, root)
            } catch (t: Throwable) {
                log(Log.ERROR, TAG, "schedule panel attach failed: ${t.javaClass.simpleName}: ${t.message}", t)
            }
        }
        return result
    }

    private fun resolvePanelLayoutId(ctx: Context): Int {
        val cached = panelLayoutId
        if (cached != 0) return cached
        val id = ctx.resources.getIdentifier(PANEL_LAYOUT_NAME, "layout", TARGET_PKG)
        if (id != 0) panelLayoutId = id
        return id
    }

    private fun schedulePanelAttach(ctx: Context, panel: ViewGroup) {
        if (!pendingAttach.add(panel)) return
        log(
            Log.INFO,
            TAG,
            "layout inflate matched layout=$PANEL_LAYOUT_NAME root=${panel.javaClass.name}; defer attach",
        )
        val posted = mainHandler.post {
            pendingAttach.remove(panel)
            try {
                RvcSidebarInjector.attach(ctx, panel)
            } catch (t: Throwable) {
                log(Log.ERROR, TAG, "deferred attach failed: ${t.javaClass.simpleName}: ${t.message}", t)
            }
        }
        if (!posted) pendingAttach.remove(panel)
    }

    private fun installLegacyConstructorHook(param: XposedModuleInterface.PackageReadyParam): Boolean {
        var lastErr: Throwable? = null
        val cl = param.classLoader
        for (name in LEGACY_CTOR_CLASSES) {
            try {
                val cls = cl.loadClass(name)
                if (!ViewGroup::class.java.isAssignableFrom(cls)) {
                    log(Log.WARN, TAG, "legacy candidate $name is not ViewGroup: ${cls.superclass?.name}")
                    continue
                }
                val ctor = cls.getDeclaredConstructor(Context::class.java)
                if (installConstructorHook(name, ctor)) return true
            } catch (t: Throwable) {
                lastErr = t
                log(
                    Log.INFO,
                    TAG,
                    "legacy target candidate $name unavailable: ${t.javaClass.simpleName}: ${t.message}",
                )
            }
        }
        lastErr?.let {
            log(Log.INFO, TAG, "legacy ctor anchors unavailable (last: ${it.javaClass.simpleName}: ${it.message})")
        }
        return false
    }

    private fun installConstructorHook(className: String, ctor: Constructor<*>): Boolean {
        return try {
            hook(ctor)
                .setId("rvc_sidebar_ctor_" + className.substringAfterLast('.').lowercase())
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    try {
                        val self = chain.thisObject
                        val ctx = chain.getArg(0) as? Context
                        if (self is ViewGroup) {
                            RvcSidebarInjector.attach(ctx, self)
                        } else {
                            log(Log.WARN, TAG, "$className ctor thisObject=${self?.javaClass?.name}")
                        }
                    } catch (t: Throwable) {
                        log(Log.ERROR, TAG, "post-ctor attach failed: ${t.javaClass.simpleName}: ${t.message}", t)
                    }
                    result
                }
            log(Log.INFO, TAG, "hooked legacy $className.<init>(Context)")
            true
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "hook constructor $className failed: ${t.javaClass.simpleName}: ${t.message}", t)
            false
        }
    }

    private fun currentProcessName(): String? {
        return try {
            val at = Class.forName("android.app.ActivityThread")
            try {
                at.getMethod("currentProcessName").invoke(null) as? String
            } catch (_: Throwable) {
                val thread = at.getMethod("currentActivityThread").invoke(null)
                val app = thread?.javaClass?.getMethod("getApplication")?.invoke(thread)
                app?.javaClass?.getMethod("getProcessName")?.invoke(app) as? String
            }
        } catch (_: Throwable) {
            null
        }
    }
}
