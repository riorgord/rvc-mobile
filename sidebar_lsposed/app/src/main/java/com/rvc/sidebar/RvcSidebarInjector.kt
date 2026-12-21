package com.rvc.sidebar

import android.content.Context
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.RelativeLayout
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * 找到变声面板里的原控件(全部按资源名解析,对版本混淆更稳),
 * 把「RVC变声」页签/主页面/设置页注入到 view_layout。
 * 面板对象由 RvcSidebarModule 通过面板布局 inflate 动态捕获(旧版回退构造器锚点)。
 */
object RvcSidebarInjector {
    private const val TAG = "RvcSidebarInject"
    private const val TARGET_PKG = "com.miui.securitycenter"
    private val attached = WeakHashMap<ViewGroup, WeakReference<RvcSidebarController>>()

    fun attach(context: Context?, f0: Any?) {
        if (f0 !is ViewGroup || context == null) {
            Log.w(TAG, "attach skipped: f0=${f0?.javaClass?.name} ctx=${context != null}")
            return
        }
        if (attached.containsKey(f0)) return
        try {
            val res = context.resources
            fun id(name: String): Int = res.getIdentifier(name, "id", TARGET_PKG)

            val container = (f0.findViewById<View>(id("view_layout")) as? RelativeLayout)
                ?: (f0 as? RelativeLayout)
                ?: run {
                    Log.e(TAG, "view_layout not found; f0=${f0.javaClass.name}")
                    return
                }
            val radioGroup = (container.findViewById<View>(id("radioGroup")) as? RadioGroup)
                ?: findFirst(container, RadioGroup::class.java)
            if (radioGroup == null) {
                Log.e(TAG, "radioGroup not found")
                return
            }
            val recommend = (container.findViewById<View>(id("radio_recommend")) as? RadioButton)
                ?: radioGroup.children().filterIsInstance<RadioButton>().getOrNull(0)
            val free = (container.findViewById<View>(id("radio_free")) as? RadioButton)
                ?: radioGroup.children().filterIsInstance<RadioButton>().getOrNull(1)
            if (recommend == null || free == null) {
                Log.e(TAG, "stock radio buttons not found (rec=$recommend free=$free)")
                return
            }
            if (radioGroup.children().filterIsInstance<RadioButton>().any { it.text?.toString() == "RVC变声" }) {
                Log.i(TAG, "RVC tab already injected; skip")
                return
            }
            val leftParent = container.findViewById<View>(id("leftParent"))
                ?: (radioGroup.parent as? View)
            if (leftParent == null) {
                Log.e(TAG, "leftParent not found")
                return
            }
            val stockContent = container.findViewById<View>(id("first_item"))
            val stockSettings = container.findViewById<View>(id("gb_voice_changer_settings"))
            val settingsBtn = container.findViewById<View>(id("tv_member_settings"))
            Log.i(
                TAG,
                "attach f0=${f0.javaClass.name} container=${container.javaClass.simpleName} " +
                    "leftParent=${leftParent.javaClass.simpleName} stockContent=$stockContent " +
                    "stockSettings=$stockSettings settingsBtn=$settingsBtn " +
                    "containerBg=${container.background} f0Bg=${f0.background}",
            )
            val controller = RvcSidebarController(
                ctx = context,
                f0 = f0,
                container = container,
                radioGroup = radioGroup,
                radioRecommend = recommend,
                radioFree = free,
                leftParent = leftParent,
                stockContent = stockContent,
                stockSettings = stockSettings,
                settingsBtn = settingsBtn,
            )
            attached[f0] = WeakReference(controller)
            Log.i(TAG, "RVC sidebar tab attached")
        } catch (t: Throwable) {
            Log.e(TAG, "attach failed: ${t.javaClass.simpleName}: ${t.message}", t)
        }
    }

    private fun <T : View> findFirst(root: View, cls: Class<T>): T? {
        if (cls.isInstance(root)) return cls.cast(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val r = findFirst(root.getChildAt(i), cls)
                if (r != null) return r
            }
        }
        return null
    }

    private fun ViewGroup.children(): List<View> = (0 until childCount).map { getChildAt(it) }
}
