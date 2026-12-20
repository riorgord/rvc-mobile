package com.rvc.sidebar

import android.content.Context
import android.util.Log
import android.view.ViewGroup
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Constructor

/**
 * LSPosed libxposed API 102 入口。
 * 作用域:com.miui.securitycenter;仅在 :ui 进程挂钩变声面板构造器后注入 RVC 第三页。
 */
class RvcSidebarModule : XposedModule() {
    companion object {
        private const val TAG = "RvcSidebarModule"
        private const val TARGET_PKG = "com.miui.securitycenter"

        /**
         * 变声面板类随安全中心版本改名(R8 混淆名变化):
         * - 旧版安全中心 9.0.3 (K50U 等): com.miui.gamebooster.customview.f0
         * - 安全中心 12.2.8 / HyperOS 3 (K80P): com.miui.gamebooster.customview.C
         * 按顺序找第一个存在且为 ViewGroup + (Context) 构造器的类。
         */
        private val TARGET_CLASSES = listOf(
            "com.miui.gamebooster.customview.f0",
            "com.miui.gamebooster.customview.C",
        )
    }

    @Volatile private var hooked = false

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
            val cl = param.classLoader
            var lastErr: Throwable? = null
            for (name in TARGET_CLASSES) {
                try {
                    val cls = cl.loadClass(name)
                    if (!ViewGroup::class.java.isAssignableFrom(cls)) {
                        log(Log.WARN, TAG, "candidate $name is not ViewGroup: ${cls.superclass?.name}")
                        continue
                    }
                    val ctor = cls.getDeclaredConstructor(Context::class.java)
                    if (installConstructorHook(name, ctor)) {
                        hooked = true
                        return
                    }
                } catch (t: Throwable) {
                    lastErr = t
                    log(Log.INFO, TAG, "target candidate $name unavailable: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
            log(
                Log.ERROR,
                TAG,
                "hook install failed: no usable target class in $TARGET_CLASSES" +
                    (lastErr?.let { " (last: ${it.javaClass.simpleName}: ${it.message})" } ?: ""),
            )
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "hook install failed: ${t.javaClass.simpleName}: ${t.message}", t)
        }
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
            log(Log.INFO, TAG, "hooked $className.<init>(Context)")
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
