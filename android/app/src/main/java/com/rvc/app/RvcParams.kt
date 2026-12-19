package com.rvc.app

import android.content.SharedPreferences
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/** 侧栏设置页六个参数(持久化在 rvc_prefs,与调试页参数同步)。 */
data class RvcParams(
    val key: Int = 0,
    val rms: Float = 0.75f,
    val idx: Float = 0.5f,
    val prot: Float = 0.4f,
    val f0: String = "fcpe",
    val brightness: Int = 0,
) {
    fun sanitized(): RvcParams = copy(
        key = key.coerceIn(-12, 12),
        rms = rms.coerceIn(0f, 1f),
        idx = idx.coerceIn(0f, 1f),
        prot = prot.coerceIn(0f, 0.5f),
        f0 = if (f0 in setOf("fcpe", "rmvpe", "gf_ref")) f0 else "fcpe",
        brightness = brightness.coerceIn(0, 100),
    )

    fun toJson(): JSONObject = JSONObject()
        .put("key", key)
        .put("rms", rms.toDouble())
        .put("idx", idx.toDouble())
        .put("prot", prot.toDouble())
        .put("f0", f0)
        .put("brightness", brightness)
}

object RvcParamsStore {
    private const val P_KEY = "vc_param_key"
    private const val P_RMS = "vc_param_rms"
    private const val P_IDX = "vc_param_idx"
    private const val P_PROT = "vc_param_prot"
    private const val P_F0 = "vc_param_f0"
    private const val P_BRIGHT = "vc_param_brightness"

    fun load(prefs: SharedPreferences): RvcParams = RvcParams(
        key = prefs.getInt(P_KEY, 0),
        rms = prefs.getFloat(P_RMS, 0.75f),
        idx = prefs.getFloat(P_IDX, 0.5f),
        prot = prefs.getFloat(P_PROT, 0.4f),
        f0 = prefs.getString(P_F0, "fcpe") ?: "fcpe",
        brightness = prefs.getInt(P_BRIGHT, 0),
    ).sanitized()

    fun save(prefs: SharedPreferences, p: RvcParams): RvcParams {
        val v = p.sanitized()
        prefs.edit()
            .putInt(P_KEY, v.key)
            .putFloat(P_RMS, v.rms)
            .putFloat(P_IDX, v.idx)
            .putFloat(P_PROT, v.prot)
            .putString(P_F0, v.f0)
            .putInt(P_BRIGHT, v.brightness)
            .commit()
        return v
    }
}

/**
 * App 进程内参数变更通知：侧栏经 AIDL 改参数后，让正在运行的 RvcViewModel
 * 立即更新 Compose 的六参数 StateFlow（不必等 App 重启）。
 */
object RvcParamsBus {
    fun interface Listener {
        fun onParamsChanged(p: RvcParams)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    fun addListener(l: Listener) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    fun notifyChanged(p: RvcParams) {
        val v = p.sanitized()
        for (l in listeners) {
            try {
                l.onParamsChanged(v)
            } catch (_: Throwable) {
            }
        }
    }
}
