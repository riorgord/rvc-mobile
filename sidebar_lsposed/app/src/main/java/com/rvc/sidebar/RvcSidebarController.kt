package com.rvc.sidebar

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.RelativeLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Space
import android.widget.TextView
import org.json.JSONObject
import java.util.Locale

/**
 * 注入到小米游戏加速侧栏语音变声面板(目标类随安全中心版本变化:f0 / C)的第三个页签「RVC变声」。
 *
 * 交互契约:
 *  - 进入 RVC 页不拉起 App/引擎;仅读缓存渲染角色和状态,若 App 进程已存活则绑定
 *    控制服务做参数/耳返实时双向同步;
 *  - 点非「原声」角色卡 = 切换/开始变声接管(首次点击自动拉起 App 服务与引擎);
 *  - 点「原声」卡 = 停止 RVC 接管并回到原声;
 *  - 底部蓝色圆钮仅试听:长按录音 0-10s、松手回放;首次长按也会自动拉起 App 进程,
 *    但不激活接管;
 *  - 设置页:六参数、实时耳返(非默认扬声器输出才可用)、进入 RVC App。
 */
class RvcSidebarController(
    private val ctx: Context,
    private val f0: Any,
    private val container: RelativeLayout,
    private val radioGroup: RadioGroup,
    private val radioRecommend: RadioButton,
    private val radioFree: RadioButton,
    private val leftParent: View,
    private val stockContent: View?,
    private val stockSettings: View?,
    private val settingsBtn: View?,
) {
    companion object {
        private const val TAG = "RvcSidebarUi"
        private const val PKG = "com.rvc.app"
        private const val CLS_VOICE = "com.rvc.app.VoiceChangeService"
        private const val CLS_CONTROL = "com.rvc.app.RvcControlService"
        private const val CLS_APP = "com.rvc.app.RvcComposeActivity"
        private const val ACTION_START = "com.rvc.app.action.VOICE_CHANGE_START"
        private const val ACTION_AUDITION_RECORD = "com.rvc.app.action.SIDEBAR_AUDITION_RECORD"
        private const val ACTION_AUDITION_STOP = "com.rvc.app.action.SIDEBAR_AUDITION_STOP"
        private const val EXTRA_ROLE = "role_id"
        private const val LONG_PRESS_MS = 350L
        private const val MAX_RECORD_MS = 10_000L
        private const val POLL_MS = 450L
    }

    private data class RoleItem(val id: String, val name: String)

    private fun dp(v: Number): Int = UiKit.dp(ctx, v)

    private val main = Handler(Looper.getMainLooper())
    private val client = RvcControlClient(ctx, main) { connected -> onBoundChanged(connected) }

    // ---- 状态 ----
    private var roles: List<RoleItem> = emptyList()
    private var params = SidebarCache.Params()
    private var selectedRoleId: String = "original"
    private var desiredRoleId: String? = null
    private var desiredStartAt = 0L
    private var statusActive = false
    private var statusEngineReady = false
    private var statusEngineError: String? = null
    private var statusLastError: String? = null
    private var statusAuditionState = "idle"
    private var statusAuditionError: String? = null
    private var statusAuditionRecordedMs = 0L
    private var statusAuditionResumeRole: String? = null
    private var localError: String? = null
    private var pendingStopTakeover = false
    private var pageVisible = false
    private var settingsVisible = false
    private var polling = false
    private var cacheLoaded = false

    // ---- 试听长按 ----
    private var longPressTriggered = false
    private var localRecording = false
    private var localRecordStart = 0L
    private var pendingAuditionRole: String? = null
    private var quickHint = ""
    private var quickHintUntil = 0L

    // ---- 主页面视图 ----
    private val rvcRadio: RadioButton = RadioButton(ctx).apply {
        id = View.generateViewId()
        text = "RVC变声"
        setButtonDrawable(null as Drawable?)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, radioFree.textSize)
        setTextColor(radioFree.textColors)
        typeface = radioFree.typeface
        isSingleLine = true
        setPadding(0, 0, 0, 0)
        minimumWidth = 0
        layoutParams = RadioGroup.LayoutParams(
            RadioGroup.LayoutParams.WRAP_CONTENT,
            RadioGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            setMarginStart(0)
            gravity = Gravity.CENTER_VERTICAL
        }
    }
    private lateinit var mainOverlay: View
    private lateinit var statusConnDot: TextView
    private lateinit var statusConnText: TextView
    private lateinit var statusEngineDot: TextView
    private lateinit var statusEngineDots: DotsLoadingView
    private lateinit var statusEngineText: TextView
    private lateinit var errorBar: TextView
    private lateinit var scrollView: ScrollView
    private lateinit var roleList: LinearLayout
    private lateinit var bottomHint: TextView
    private lateinit var auditionBtn: FrameLayout

    // ---- 顶栏页签 ----
    private var tabScroll: HorizontalScrollView? = null
    private var tabSpacer2: Space? = null

    // ---- 设置页视图 ----
    private var settingsOverlay: View? = null
    private var keySeek: SeekBar? = null
    private var keyVal: TextView? = null
    private var rmsSeek: SeekBar? = null
    private var rmsVal: TextView? = null
    private var idxSeek: SeekBar? = null
    private var idxVal: TextView? = null
    private var protSeek: SeekBar? = null
    private var protVal: TextView? = null
    private var brightSeek: SeekBar? = null
    private var brightVal: TextView? = null
    private var f0Chips: MutableMap<String, TextView> = mutableMapOf()
    private var earToggle: FrameLayout? = null
    private var earToggleThumb: View? = null
    private var earPill: TextView? = null
    private var earSubtitle: TextView? = null
    private var earMonitorAllowed = false
    private var earMonitorOn = false
    private var earDirty = false
    private var syncingSettings = false
    private var paramsDirty = false

    private val earDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
            refreshEarAvailability()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
            refreshEarAvailability()
        }
    }

    // ---- 轮询/计时 ----
    private val pollRunnable: Runnable = object : Runnable {
        override fun run() {
            if (!client.isConnected) {
                polling = false
                return
            }
            if (!shouldPoll()) {
                polling = false
                return
            }
            client.getStatus { j ->
                if (j == null) {
                    if (shouldPoll()) main.postDelayed(this, 700)
                    else polling = false
                } else {
                    applyStatus(j)
                    if (shouldPoll()) main.postDelayed(this, POLL_MS)
                    else polling = false
                }
            }
        }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!localRecording) return
            val elapsed = System.currentTimeMillis() - localRecordStart
            if (elapsed >= MAX_RECORD_MS) {
                stopAudition()
                return
            }
            updateStatusUi()
            main.postDelayed(this, 100)
        }
    }

    private val longPressRunnable = Runnable {
        if (!pageVisible) return@Runnable
        longPressTriggered = true
        try {
            auditionBtn.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        } catch (_: Throwable) {}
        startAudition()
    }

    init {
        // 把第三个页签加到原 RadioGroup 尾部(推荐变声 / 免费变声 / RVC变声)
        if (radioGroup.indexOfChild(rvcRadio) < 0) {
            radioGroup.addView(rvcRadio)
        }
        normalizeTabLayout()
        buildMainOverlay()
        buildSettingsOverlay()
        try {
            ctx.getSystemService(AudioManager::class.java)
                ?.registerAudioDeviceCallback(earDeviceCallback, main)
        } catch (t: Throwable) {
            Log.w(TAG, "registerAudioDeviceCallback failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        setupListeners()
        updateStatusUi()
    }

    // ===================== 布局构建 =====================

    /**
     * 还原原顶栏两个页签的 wrap_content/原始间距,在中间补一个与 title_space
     * 同宽的间距给第三个页签;外层包 HorizontalScrollView(保留原 RadioGroup 的
     * weight=1 / marginStart=view_dimen_20 位置参数),页签总宽超出时可横向滑动。
     */
    private fun normalizeTabLayout() {
        try {
            val spaceId = ctx.resources.getIdentifier("title_space", "id", "com.miui.securitycenter")
            val titleSpace = if (spaceId != 0) container.findViewById<View>(spaceId) else null
            titleSpace?.visibility = View.VISIBLE
            val dimId = ctx.resources.getIdentifier(
                "gt_pannel_second_ml", "dimen", "com.miui.securitycenter"
            )
            val spaceWidth = titleSpace?.layoutParams?.width?.takeIf { it > 0 }
                ?: (if (dimId != 0) ctx.resources.getDimensionPixelSize(dimId) else dp(16))
            // 还原系统原页签布局参数(不隐藏 title_space,不设 weight / 不置零 padding)
            for (rb in listOf(radioRecommend, radioFree)) {
                rb.layoutParams = RadioGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                rb.gravity = Gravity.CENTER_VERTICAL
            }
            // RVC 页签沿用原页签 padding/minWidth/textSize,仅追加到原页签之后
            rvcRadio.setPadding(
                radioFree.paddingLeft, radioFree.paddingTop,
                radioFree.paddingRight, radioFree.paddingBottom,
            )
            rvcRadio.minimumWidth = radioFree.minimumWidth
            rvcRadio.minimumHeight = radioFree.minimumHeight
            rvcRadio.layoutParams = RadioGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { gravity = Gravity.CENTER_VERTICAL }

            val rvcIndex = radioGroup.indexOfChild(rvcRadio)
            if (rvcIndex >= 0 && tabSpacer2 == null) {
                tabSpacer2 = Space(ctx).apply {
                    layoutParams = RadioGroup.LayoutParams(
                        spaceWidth, ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                radioGroup.addView(tabSpacer2, rvcIndex)
            }
            radioGroup.minimumWidth = 0
            radioGroup.gravity = Gravity.START or Gravity.CENTER_VERTICAL

            val parent = radioGroup.parent
            if (parent is ViewGroup && parent !is HorizontalScrollView) {
                val idx = parent.indexOfChild(radioGroup)
                val outerLp = radioGroup.layoutParams
                parent.removeViewAt(idx)
                radioGroup.layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                val hsv = HorizontalScrollView(ctx).apply {
                    isHorizontalScrollBarEnabled = false
                    overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                    isFillViewport = false
                    layoutParams = outerLp
                }
                hsv.addView(radioGroup)
                parent.addView(hsv, idx, outerLp)
                tabScroll = hsv
            }
        } catch (t: Throwable) {
            Log.w(TAG, "normalizeTabLayout failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun scrollTabIntoView(tab: View) {
        val hsv = tabScroll ?: return
        hsv.post {
            val w = hsv.width
            if (w <= 0) return@post
            val child = hsv.getChildAt(0) ?: return@post
            val max = (child.width - w).coerceAtLeast(0)
            if (max <= 0) return@post
            val target = when {
                tab.left < hsv.scrollX -> tab.left - dp(10)
                tab.right > hsv.scrollX + w -> tab.right - w + dp(10)
                else -> return@post
            }.coerceIn(0, max)
            hsv.smoothScrollTo(target, 0)
        }
    }

    private fun buildMainOverlay() {
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(8))
            layoutParams = RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.MATCH_PARENT,
                RelativeLayout.LayoutParams.MATCH_PARENT,
            ).apply {
                if (leftParent.id != View.NO_ID) addRule(RelativeLayout.BELOW, leftParent.id)
                else topMargin = dp(50)
            }
            visibility = View.GONE
            isClickable = true
        }

        // 状态条: 连接 + 引擎
        val statusStrip = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.ripple(
                UiKit.roundRect(ctx, 0xFF202B3D.toInt(), 12f, 0x1FFFFFFF, 1f)
            )
            setPadding(dp(12), dp(7), dp(12), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        statusConnDot = UiKit.text(ctx, "●", 9f, UiKit.IDLE).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(5) }
        }
        statusConnText = UiKit.text(ctx, "连接：未连接", 11.5f, UiKit.TEXT_SECONDARY)
        statusEngineDot = UiKit.text(ctx, "●", 9f, UiKit.IDLE).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(5) }
        }
        statusEngineDots = DotsLoadingView(ctx).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(12)).apply {
                marginEnd = dp(5)
                gravity = Gravity.CENTER_VERTICAL
            }
        }
        statusEngineText = UiKit.text(ctx, "引擎：未启动", 11.5f, UiKit.TEXT_SECONDARY)
        val divider = View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(1), dp(12)).apply {
                marginStart = dp(10)
                marginEnd = dp(10)
            }
            setBackgroundColor(0x33FFFFFF)
        }
        statusStrip.addView(statusConnDot)
        statusStrip.addView(statusConnText)
        statusStrip.addView(divider)
        statusStrip.addView(statusEngineDot)
        statusStrip.addView(statusEngineDots)
        statusStrip.addView(statusEngineText)
        root.addView(statusStrip)

        // 错误条(默认隐藏)
        errorBar = UiKit.text(ctx, "", 11.5f, UiKit.ERROR_TEXT).apply {
            background = UiKit.roundRect(ctx, UiKit.ERROR_BG, 10f, 0x66FF5252, 1f)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            maxLines = 4
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }
        }
        root.addView(errorBar)

        // 可滚动角色列表
        scrollView = ScrollView(ctx).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(6) }
        }
        roleList = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        scrollView.addView(roleList)
        root.addView(scrollView)

        // 底部试听区(严格居中)
        val bottomArea = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(2) }
        }
        val hintRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { gravity = Gravity.CENTER_HORIZONTAL }
        }
        bottomHint = UiKit.text(ctx, "长按录音（0-10s）", 11.5f, UiKit.TEXT_HINT)
        val pill = UiKit.pill(ctx, "仅试听").apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(6) }
        }
        hintRow.addView(bottomHint)
        hintRow.addView(pill)
        bottomArea.addView(hintRow)

        auditionBtn = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(62), dp(62)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(7)
            }
            background = UiKit.ripple(UiKit.oval(ctx, UiKit.ACCENT))
            isClickable = true
            isFocusable = true
            contentDescription = "长按试听，仅试听不接管变声"
        }
        val iconId = ctx.resources.getIdentifier(
            "gb_voice_change_audition_icon", "drawable", "com.miui.securitycenter"
        )
        val stockIcon: Drawable? = if (iconId != 0) {
            try { ctx.getDrawable(iconId) } catch (_: Throwable) { null }
        } else null
        val iconView: View = if (stockIcon != null) {
            ImageView(ctx).apply {
                setImageDrawable(stockIcon)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                layoutParams = FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER)
            }
        } else {
            UiKit.text(ctx, "试听", 14f, Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                )
            }
        }
        auditionBtn.addView(iconView)
        bottomArea.addView(auditionBtn)
        root.addView(bottomArea)

        mainOverlay = root
        container.addView(root)
    }

    private fun buildSettingsOverlay() {
        val stockBg: Drawable? = try {
            val bgId = ctx.resources.getIdentifier(
                "gb_voice_changer_window_bg", "drawable", "com.miui.securitycenter"
            )
            if (bgId != 0) ctx.getDrawable(bgId) else null
        } catch (_: Throwable) { null }

        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = stockBg ?: UiKit.roundRect(ctx, 0xF2151B29.toInt(), 18f)
            layoutParams = RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.MATCH_PARENT,
                RelativeLayout.LayoutParams.MATCH_PARENT,
            )
            visibility = View.GONE
            isClickable = true
        }

        // 标题栏: 返回 + 居中标题
        val header = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            )
        }
        val backDrawableId = ctx.resources.getIdentifier(
            "ic_gamebox_change_voice_back", "drawable", "com.miui.securitycenter"
        )
        val stockBack: Drawable? = if (backDrawableId != 0) {
            try { ctx.getDrawable(backDrawableId) } catch (_: Throwable) { null }
        } else null
        val backBtn: View = if (stockBack != null) {
            ImageView(ctx).apply {
                setImageDrawable(stockBack)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                isClickable = true
                contentDescription = "返回"
                layoutParams = FrameLayout.LayoutParams(dp(40), dp(40), Gravity.START or Gravity.CENTER_VERTICAL).apply {
                    leftMargin = dp(8)
                }
                setOnClickListener { closeSettingsPage() }
            }
        } else {
            UiKit.text(ctx, "‹", 28f, Color.WHITE).apply {
                gravity = Gravity.CENTER
                isClickable = true
                layoutParams = FrameLayout.LayoutParams(dp(40), dp(40), Gravity.START or Gravity.CENTER_VERTICAL).apply {
                    leftMargin = dp(8)
                }
                setOnClickListener { closeSettingsPage() }
            }
        }
        val title = UiKit.text(ctx, "RVC 变声设置", 16f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        }
        header.addView(backBtn)
        header.addView(title)
        panel.addView(header)

        val scroll = ScrollView(ctx).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(2), dp(16), dp(12))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        // 小标题行
        val sectionRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sectionTitle = UiKit.text(ctx, "变声参数", 11.5f, UiKit.ACCENT_LIGHT, true)
        val sectionHint = UiKit.text(ctx, "修改后下次开启变声生效", 10f, UiKit.TEXT_HINT).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        sectionRow.addView(sectionTitle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        sectionRow.addView(sectionHint)
        content.addView(sectionRow)

        // 1) key 变调（半音）
        val keyRow = addSliderRow(
            content,
            "key 变调（半音）",
            initial = (params.key + 12).coerceIn(0, 24),
            max = 24,
            format = { v -> val k = v - 12; if (k > 0) "+$k" else "$k" },
            onUser = { v ->
                val k = v - 12
                params = params.copy(key = k.coerceIn(-12, 12))
                onParamsEdited()
            },
        )
        keySeek = keyRow.first
        keyVal = keyRow.second

        // 2) F0 提取器
        content.addView(buildF0Row())

        // 3) rms_mix_rate
        val rmsRow = addSliderRow(
            content, "rms_mix_rate", Math.round(params.rms * 100f).coerceIn(0, 100), 100,
            format = { v -> String.format(Locale.US, "%.2f", v / 100f) },
            onUser = { v ->
                params = params.copy(rms = (v / 100f).coerceIn(0f, 1f))
                onParamsEdited()
            },
        )
        rmsSeek = rmsRow.first
        rmsVal = rmsRow.second

        // 4) index_rate
        val idxRow = addSliderRow(
            content, "index_rate", Math.round(params.idx * 100f).coerceIn(0, 100), 100,
            format = { v -> String.format(Locale.US, "%.2f", v / 100f) },
            onUser = { v ->
                params = params.copy(idx = (v / 100f).coerceIn(0f, 1f))
                onParamsEdited()
            },
        )
        idxSeek = idxRow.first
        idxVal = idxRow.second

        // 5) protect
        val protRow = addSliderRow(
            content, "protect", Math.round(params.prot * 100f).coerceIn(0, 50), 50,
            format = { v -> String.format(Locale.US, "%.2f", v / 100f) },
            onUser = { v ->
                params = params.copy(prot = (v / 100f).coerceIn(0f, 0.5f))
                onParamsEdited()
            },
        )
        protSeek = protRow.first
        protVal = protRow.second

        // 6) 亮度
        val brightRow = addSliderRow(
            content, "亮度", params.brightness.coerceIn(0, 100), 100,
            format = { v -> "$v / 100" },
            onUser = { v ->
                params = params.copy(brightness = v.coerceIn(0, 100))
                onParamsEdited()
            },
        )
        brightSeek = brightRow.first
        brightVal = brightRow.second

        content.addView(View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
            ).apply { topMargin = dp(8); bottomMargin = dp(8) }
            setBackgroundColor(0x1AFFFFFF)
        })

        // 实时耳返(仅非默认扬声器输出可用)
        val earCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.roundRect(ctx, UiKit.CARD_BG, 12f, UiKit.STROKE_SUBTLE, 1f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val earLeft = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val earTop = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val earLabel = UiKit.text(ctx, "实时耳返", 12.5f, Color.WHITE, true)
        earPill = UiKit.pill(ctx, "需耳机").apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(6) }
        }
        earTop.addView(earLabel)
        earTop.addView(earPill)
        earSubtitle = UiKit.text(ctx, "仅非默认扬声器输出时可用，避免外放啸叫", 10f, UiKit.TEXT_HINT).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(2) }
            maxLines = 2
        }
        earLeft.addView(earTop)
        earLeft.addView(earSubtitle)

        val toggle = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(24)).apply { marginStart = dp(8) }
            isClickable = true
            contentDescription = "实时耳返开关"
            setOnClickListener {
                if (earMonitorAllowed) {
                    earMonitorOn = !earMonitorOn
                    earDirty = true
                    updateEarUi()
                    if (client.isConnected) pushEarMonitor()
                    else if (!client.isBusy) client.bind()
                }
            }
        }
        val thumb = View(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(dp(18), dp(18)).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                leftMargin = dp(3)
            }
            background = UiKit.oval(ctx, Color.WHITE)
        }
        toggle.addView(thumb)
        earToggle = toggle
        earToggleThumb = thumb
        earCard.addView(earLeft)
        earCard.addView(toggle)
        content.addView(earCard)

        // 进入 RVC App
        val openCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.ripple(
                UiKit.roundRect(ctx, UiKit.CARD_BG, 12f, UiKit.STROKE_SUBTLE, 1f)
            )
            setPadding(dp(12), dp(11), dp(12), dp(11))
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
            setOnClickListener { openRvcApp() }
        }
        val openText = UiKit.text(ctx, "进入 RVC App 查看更多设置", 12.5f, UiKit.ACCENT_LIGHT, true)
        val openArrow = UiKit.text(ctx, "›", 18f, UiKit.ACCENT_LIGHT, true).apply {
            gravity = Gravity.CENTER
        }
        openCard.addView(openText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        openCard.addView(openArrow)
        content.addView(openCard)

        val footer = UiKit.text(
            ctx,
            "参数下次开启变声时生效 · F0 提取器切换后需重启变声",
            9.5f,
            UiKit.TEXT_HINT,
        ).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        content.addView(footer)

        scroll.addView(content)
        panel.addView(scroll)
        settingsOverlay = panel
        container.addView(panel)
    }

    private fun addSliderRow(
        parent: LinearLayout,
        titleText: String,
        initial: Int,
        max: Int,
        format: (Int) -> String,
        onUser: (Int) -> Unit,
    ): Pair<SeekBar, TextView> {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(5) }
        }
        val top = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = UiKit.text(ctx, titleText, 12.5f, Color.WHITE)
        val value = UiKit.text(ctx, format(initial), 11.5f, UiKit.TEXT_SECONDARY).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        top.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(value)
        val seek = SeekBar(ctx).apply {
            this.max = max
            progress = initial
            splitTrack = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(26)
            ).apply { topMargin = dp(1) }
            progressTintList = ColorStateList.valueOf(UiKit.ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(0x33FFFFFF)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setPadding(0, 0, 0, 0)
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                value.text = format(p)
                if (fromUser && !syncingSettings) onUser(p)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        row.addView(top)
        row.addView(seek)
        parent.addView(row)
        return seek to value
    }

    private fun buildF0Row(): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }
        }
        val top = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = UiKit.text(ctx, "F0 提取器", 12.5f, Color.WHITE)
        val hint = UiKit.text(ctx, "切换后需重启变声", 10f, UiKit.TEXT_HINT).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        top.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(hint)
        row.addView(top)

        val chips = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(5) }
        }
        val opts = listOf("fcpe" to "FCPE", "rmvpe" to "RMVPE", "gf_ref" to "GF_REF")
        for ((key, label) in opts) {
            val chip = UiKit.text(ctx, label, 11f, UiKit.TEXT_SECONDARY, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(11), dp(4), dp(11), dp(4))
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(8) }
                setOnClickListener {
                    if (params.f0 != key) {
                        params = params.copy(f0 = key)
                        updateF0Chips()
                        onParamsEdited()
                    }
                }
            }
            f0Chips[key] = chip
            chips.addView(chip)
        }
        row.addView(chips)
        updateF0Chips()
        return row
    }

    private fun updateF0Chips() {
        for ((key, chip) in f0Chips) {
            val selected = params.f0 == key
            chip.setTextColor(if (selected) UiKit.ACCENT_LIGHT else UiKit.TEXT_SECONDARY)
            chip.background = if (selected) {
                UiKit.roundRect(ctx, 0x332E9BFF, 10f, UiKit.PILL_STROKE, 1f)
            } else {
                UiKit.roundRect(ctx, 0x1FFFFFFF, 10f, 0x26FFFFFF, 1f)
            }
        }
    }

    /**
     * 把当前内存 params 回填到设置页全部六参数控件(滑杆/数值/F0 chips)。
     * 设置页控件在 init 时按默认 RvcParams 创建,缓存/App 实时状态到达后必须调用本函数,
     * 否则 UI 会一直显示默认值。setProgress 会回调监听器,用 syncingSettings 防止误判为用户修改。
     */
    private fun syncSettingsUi() {
        val p = params
        syncingSettings = true
        try {
            val k = p.key.coerceIn(-12, 12)
            keySeek?.progress = (k + 12).coerceIn(0, 24)
            keyVal?.text = if (k > 0) "+$k" else "$k"
            val rmsV = p.rms.coerceIn(0f, 1f)
            rmsSeek?.progress = Math.round(rmsV * 100f).coerceIn(0, 100)
            rmsVal?.text = String.format(Locale.US, "%.2f", rmsV)
            val idxV = p.idx.coerceIn(0f, 1f)
            idxSeek?.progress = Math.round(idxV * 100f).coerceIn(0, 100)
            idxVal?.text = String.format(Locale.US, "%.2f", idxV)
            val protV = p.prot.coerceIn(0f, 0.5f)
            protSeek?.progress = Math.round(protV * 100f).coerceIn(0, 50)
            protVal?.text = String.format(Locale.US, "%.2f", protV)
            val brightV = p.brightness.coerceIn(0, 100)
            brightSeek?.progress = brightV
            brightVal?.text = "$brightV / 100"
            updateF0Chips()
        } finally {
            syncingSettings = false
        }
    }

    // ===================== 事件绑定 =====================

    private fun setupListeners() {
        val onTabClicked = View.OnClickListener {
            if (rvcRadio.isChecked) {
                stockContent?.visibility = View.GONE
                if (stockSettings?.visibility == View.VISIBLE) stockSettings.visibility = View.GONE
                mainOverlay.visibility = View.VISIBLE
                scrollTabIntoView(rvcRadio)
                if (!pageVisible) {
                    pageVisible = true
                    onEnterRvcTab()
                }
            } else {
                pageVisible = false
                mainOverlay.visibility = View.GONE
                settingsOverlay?.visibility = View.GONE
                settingsVisible = false
                main.removeCallbacks(pollRunnable)
                polling = false
                stockContent?.visibility = View.VISIBLE
                if (radioRecommend.isChecked) scrollTabIntoView(radioRecommend)
                else if (radioFree.isChecked) scrollTabIntoView(radioFree)
                updateStatusUi()
            }
        }
        rvcRadio.setOnClickListener(onTabClicked)
        radioRecommend.setOnClickListener(onTabClicked)
        radioFree.setOnClickListener(onTabClicked)

        settingsBtn?.setOnClickListener { v ->
            if (rvcRadio.isChecked) {
                openSettingsPage()
            } else {
                try {
                    f0.javaClass.getMethod("onClick", View::class.java).invoke(f0, v)
                } catch (t: Throwable) {
                    Log.w(TAG, "delegate stock settings click failed: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }

        auditionBtn.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    longPressTriggered = false
                    main.removeCallbacks(longPressRunnable)
                    main.postDelayed(longPressRunnable, LONG_PRESS_MS)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    main.removeCallbacks(longPressRunnable)
                    if (longPressTriggered) {
                        longPressTriggered = false
                        endAuditionFromUser()
                    } else if (ev.eventTime - ev.downTime < LONG_PRESS_MS) {
                        quickHint = "请长按录音（0-10s），松手试听"
                        quickHintUntil = System.currentTimeMillis() + 1600
                        updateStatusUi()
                        main.postDelayed({ updateStatusUi() }, 1700)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    main.removeCallbacks(longPressRunnable)
                    if (longPressTriggered) {
                        longPressTriggered = false
                        endAuditionFromUser()
                    }
                    true
                }
                else -> false
            }
        }
    }

    // ===================== 页面生命周期 =====================

    private fun onEnterRvcTab() {
        val canRefreshCache = !client.isConnected && !client.isBusy && !paramsDirty &&
            desiredRoleId == null && selectedRoleId == "original"
        var appAliveForSync = false
        if (!cacheLoaded || canRefreshCache) {
            cacheLoaded = true
            val cache = SidebarCache.read()
            if (cache != null) {
                roles = normalizeRoles(cache.roles.map { RoleItem(it.id, it.name) })
                if (!paramsDirty) {
                    params = cache.params
                }
                if (!earDirty) {
                    earMonitorOn = cache.earMonitorEnabled
                }
                val processAlive = SidebarCache.isRvcProcessAlive(ctx, cache.pid)
                appAliveForSync = processAlive
                Log.i(TAG, "cache applied key=${cache.params.key} rms=${cache.params.rms} " +
                        "idx=${cache.params.idx} prot=${cache.params.prot} f0=${cache.params.f0} " +
                        "brightness=${cache.params.brightness} ear=${cache.earMonitorEnabled} " +
                        "active=${cache.active} pid=${cache.pid} alive=$processAlive")
                if (cache.active && cache.activeRole != null && processAlive) {
                    // App 接管引擎确实在跑:绑定只是查询实时状态,不会拉起新进程
                    selectedRoleId = cache.activeRole
                    desiredRoleId = null
                    localError = null
                    client.bind()
                } else {
                    selectedRoleId = "original"
                }
            }
        }
        localError = null
        refreshEarAvailability()
        syncSettingsUi()
        updateStatusUi()
        renderRoleList()
        if (client.isConnected) {
            startPolling()
        } else if (!client.isBusy) {
            // App 进程已在运行(只是未接管)时也绑定控制服务,以便实时双向同步参数;
            // 进程未存活时绝不 bind,保持"进入 RVC 页不拉起 App"。
            if (appAliveForSync && !client.isBusy) {
                client.bind()
            } else {
                updateStatusUi()
            }
        }
    }

    private fun onBoundChanged(connected: Boolean) {
        if (!connected) {
            if (pendingStopTakeover) pendingStopTakeover = false
            updateStatusUi()
            return
        }
        client.getRoles { j ->
            if (j != null && j.optBoolean("ok", false)) {
                val arr = j.optJSONArray("roles")
                if (arr != null) {
                    val list = ArrayList<RoleItem>()
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val id = o.optString("id", "").trim()
                        if (id.isEmpty() || id == "original") continue
                        list.add(RoleItem(id, o.optString("name", id).ifBlank { id }))
                    }
                    val norm = normalizeRoles(list)
                    if (norm != roles) {
                        roles = norm
                        renderRoleList()
                    }
                }
            }
        }
        if (pendingStopTakeover) {
            pendingStopTakeover = false
            client.stopTakeover { _ -> startPolling() }
        } else {
            if (desiredRoleId != null) {
                requestStartTakeover(desiredRoleId!!)
            } else if (paramsDirty) {
                // 参数修改:未绑定/绑定中期间的编辑通过绑定后补发,由 App 侧同步落 prefs+缓存。
                pushParams()
            }
        }
        pendingAuditionRole?.let { role ->
            pendingAuditionRole = null
            requestStartAudition(role)
        }
        if (earDirty) {
            pushEarMonitor()
        }
        startPolling()
    }

    private fun shouldPoll(): Boolean =
        pageVisible || desiredRoleId != null || localRecording ||
            statusAuditionState == "recording" ||
            statusAuditionState == "processing" ||
            statusAuditionState == "playing" ||
            statusAuditionResumeRole != null ||
            pendingStopTakeover

    private fun startPolling() {
        if (!client.isConnected) return
        polling = true
        main.removeCallbacks(pollRunnable)
        main.post(pollRunnable)
    }

    // ===================== 角色点击 / 接管 / 试听 =====================

    private fun isAuditionBusy(): Boolean =
        statusAuditionState == "recording" ||
            statusAuditionState == "processing" ||
            statusAuditionState == "playing"

    private fun onRoleClicked(id: String) {
        if (id == "original") {
            selectedRoleId = "original"
            desiredRoleId = null
            localError = null
            val wasRecording = localRecording || isAuditionBusy()
            val auditionActive = wasRecording || statusAuditionState == "error" ||
                statusAuditionResumeRole != null
            if (auditionActive) {
                localRecording = false
                main.removeCallbacks(tickRunnable)
                statusAuditionState = "idle"
                statusAuditionError = null
                statusAuditionResumeRole = null
                if (client.isConnected) {
                    client.cancelAudition()
                } else if (wasRecording) {
                    try {
                        val i = Intent().apply {
                            component = android.content.ComponentName(PKG, CLS_CONTROL)
                            action = ACTION_AUDITION_STOP
                        }
                        ctx.startService(i)
                    } catch (_: Throwable) {}
                }
            }
            renderRoleList()
            updateStatusUi()
            val needStop = statusActive || statusEngineError != null || statusLastError != null ||
                pendingStopTakeover
            if (needStop) {
                if (client.isConnected) {
                    client.stopTakeover { _ -> startPolling() }
                } else if (client.isConnecting) {
                    pendingStopTakeover = true
                }
                // 若既未连接也无活动状态:只改 UI,不拉起 App
            }
            return
        }
        if (isAuditionBusy() || statusAuditionResumeRole != null) {
            quickHint = if (isAuditionBusy()) "试听中，结束后再切换角色" else "正在恢复接管，请稍候"
            quickHintUntil = System.currentTimeMillis() + 1600
            updateStatusUi()
            main.postDelayed({ updateStatusUi() }, 1700)
            return
        }
        if (selectedRoleId == id && statusActive && desiredRoleId == null) return
        val role = roles.firstOrNull { it.id == id } ?: return

        selectedRoleId = role.id
        desiredRoleId = role.id
        desiredStartAt = System.currentTimeMillis()
        localError = null
        if (statusAuditionState == "error") {
            statusAuditionState = "idle"
            statusAuditionError = null
            if (client.isConnected) client.cancelAudition()
        }
        renderRoleList()
        updateStatusUi()

        // 原主线启动路径:侧栏直接拉起 VoiceChangeService。
        if (client.isConnected) {
            requestStartTakeover(role.id)
        } else if (!client.isBusy) {
            if (!client.bind()) {
                selectedRoleId = "original"
                desiredRoleId = null
                localError = "连接变声服务失败"
                renderRoleList()
                updateStatusUi()
                return
            }
        }
        startPolling()
    }

    private fun requestStartTakeover(roleId: String) {
        val p = params
        val i = Intent().apply {
            component = android.content.ComponentName(PKG, CLS_VOICE)
            action = ACTION_START
            putExtra("vc_key", p.key)
            putExtra("vc_rms", p.rms)
            putExtra("vc_idx", p.idx)
            putExtra("vc_prot", p.prot)
            putExtra("vc_route", "youme")
            putExtra("vc_role", roleId)
            putExtra("vc_f0", p.f0)
            putExtra("vc_brightness", p.brightness)
        }
        try {
            ctx.startForegroundService(i)
            localError = null
            startPolling()
        } catch (t: Throwable) {
            localError = "启动变声失败：${t.message ?: t.javaClass.simpleName}"
            desiredRoleId = null
            if (!statusActive) selectedRoleId = "original"
            renderRoleList()
            updateStatusUi()
        }
    }

    private fun startAudition() {
        if (!pageVisible) return
        if (isAuditionBusy() || statusAuditionResumeRole != null) {
            return
        }
        if (desiredRoleId != null) {
            quickHint = "变声启动中，请稍候再试听"
            quickHintUntil = System.currentTimeMillis() + 1600
            updateStatusUi()
            main.postDelayed({ updateStatusUi() }, 1700)
            return
        }
        localError = null
        localRecording = true
        localRecordStart = System.currentTimeMillis()
        quickHint = ""
        val role = if (selectedRoleId == "original") "original" else selectedRoleId
        // 通过已绑定的 RvcControlService 在 App 进程内拉起试听前台服务；
        // 侧栏(uid 1000)直接 startForegroundService 在 Android 12 后台会被拦。
        if (client.isConnected) {
            requestStartAudition(role)
        } else {
            pendingAuditionRole = role
            if (!client.isBusy && !client.bind()) {
                pendingAuditionRole = null
                localRecording = false
                localError = "连接试听服务失败"
            }
        }
        startPolling()
        main.removeCallbacks(tickRunnable)
        main.post(tickRunnable)
        updateStatusUi()
    }

    private fun requestStartAudition(roleId: String) {
        client.startAudition(roleId) { j ->
            if (j != null && j.optBoolean("ok", false)) {
                startPolling()
            } else {
                localRecording = false
                main.removeCallbacks(tickRunnable)
                val err = j?.optString("error", "").orEmpty().ifBlank {
                    if (j == null) "控制服务未响应" else "未知错误"
                }
                localError = "拉起试听服务失败：$err"
                updateStatusUi()
            }
        }
    }

    private fun endAuditionFromUser() {
        main.removeCallbacks(tickRunnable)
        if (!localRecording) {
            // 可能 10s 自动停止,已经进入处理阶段
            updateStatusUi()
            return
        }
        stopAudition()
    }

    private fun stopAudition() {
        if (!localRecording && statusAuditionState != "recording") return
        localRecording = false
        main.removeCallbacks(tickRunnable)
        val role = if (selectedRoleId == "original") "original" else selectedRoleId
        if (client.isConnected) {
            client.stopAudition()
        } else {
            try {
                val i = Intent().apply {
                    component = android.content.ComponentName(PKG, CLS_CONTROL)
                    action = ACTION_AUDITION_STOP
                }
                ctx.startService(i)
            } catch (t: Throwable) {
                Log.w(TAG, "stop audition fallback failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        // 仅本地短暂提示;真实状态以下一次 getStatus 为准
        quickHint = "试听处理中…"
        quickHintUntil = System.currentTimeMillis() + 1400
        updateStatusUi()
        startPolling()
    }

    // ===================== 状态同步 =====================

    private fun applyStatus(j: JSONObject) {
        val active = j.optBoolean("active", false)
        val activeRole = nullableString(j, "activeRole")
        val lastErr = nullableString(j, "lastError")
        val engineErr = nullableString(j, "engineError")
        val engineReady = j.optBoolean("engineReady", false)

        // App → 侧栏实时参数同步(getStatus 轮询)。用户正在拖滑杆/推参数时
        // (paramsDirty)忽略旧远端值,避免滑杆回弹;推完后再以 App 存储值为准。
        val remoteParams = SidebarCache.paramsFromJson(j.optJSONObject("params"))
        if (remoteParams != null && !paramsDirty && remoteParams != params) {
            params = remoteParams
            syncSettingsUi()
            Log.i(TAG, "remote params applied key=${params.key} rms=${params.rms} " +
                    "idx=${params.idx} prot=${params.prot} f0=${params.f0} brightness=${params.brightness}")
        }
        val remoteEar = j.optBoolean("earMonitorEnabled", false)
        if (!earDirty && remoteEar != earMonitorOn) {
            earMonitorOn = remoteEar
            updateEarUi()
            if (settingsVisible) refreshEarAvailability()
        }

        val aud = j.optJSONObject("audition")
        val audState = aud?.optString("state", "idle") ?: "idle"
        val audError = nullableString(aud, "error")
        val audMs = aud?.optLong("recordedMs", 0L) ?: 0L
        val audResumeRole = nullableString(aud, "resumeRole")
        val wasRecording = statusAuditionState == "recording"

        statusActive = active
        statusEngineReady = engineReady
        statusLastError = lastErr
        statusEngineError = engineErr
        statusAuditionState = audState
        statusAuditionError = audError
        statusAuditionRecordedMs = audMs
        statusAuditionResumeRole = audResumeRole

        if (audState == "recording" && !localRecording) {
            localRecording = true
            localRecordStart = System.currentTimeMillis() - audMs
            main.removeCallbacks(tickRunnable)
            main.post(tickRunnable)
        } else if (audState != "recording" && localRecording) {
            localRecording = false
            main.removeCallbacks(tickRunnable)
        }
        if (wasRecording && audState != "recording" && audState != "idle") {
            quickHint = ""
            quickHintUntil = 0
        }
        if (audState == "error" && audError != null) {
            localRecording = false
            main.removeCallbacks(tickRunnable)
        }

        var selectionChanged = false
        val pending = desiredRoleId
        if (pending != null) {
            if (active && activeRole == pending) {
                desiredRoleId = null
                if (selectedRoleId != pending) {
                    selectedRoleId = pending
                    selectionChanged = true
                }
                localError = null
            } else if (!active && lastErr != null) {
                desiredRoleId = null
                if (selectedRoleId != "original") {
                    selectedRoleId = "original"
                    selectionChanged = true
                }
            } else if (System.currentTimeMillis() - desiredStartAt > 30_000 && !active) {
                desiredRoleId = null
                if (selectedRoleId != "original") {
                    selectedRoleId = "original"
                    selectionChanged = true
                }
            }
        } else if (audState == "recording" || audState == "processing" ||
            audState == "playing" || audResumeRole != null
        ) {
            // 试听中/等待恢复接管:保留当前选择(优先本次接管角色),不要跳回原声。
            val keep = if (active && activeRole != null) activeRole else audResumeRole
            if (keep != null && keep != "original" && selectedRoleId != keep) {
                selectedRoleId = keep
                selectionChanged = true
            }
        } else {
            val newSel = if (active && activeRole != null) activeRole else "original"
            if (selectedRoleId != newSel) {
                selectedRoleId = if (newSel == "original") "original" else newSel
                selectionChanged = true
            }
        }
        if (selectionChanged) renderRoleList()
        updateStatusUi()
    }

    private fun nullableString(o: JSONObject?, key: String): String? {
        if (o == null || !o.has(key) || o.isNull(key)) return null
        return o.optString(key, "").ifBlank { null }
    }

    private fun updateStatusUi() {
        if (!::statusConnText.isInitialized) return

        val connLabel = when {
            client.isConnected -> "已连接"
            client.isConnecting -> "连接中…请稍候"
            else -> "未连接"
        }
        statusConnText.text = "连接：$connLabel"
        statusConnDot.setTextColor(
            when {
                client.isConnected -> UiKit.OK
                client.isConnecting -> UiKit.WARN
                else -> UiKit.IDLE
            }
        )

        val auditionBusy = isAuditionBusy()
        val engineLabel = when {
            auditionBusy -> if (statusAuditionResumeRole != null) "试听暂停" else "试听中"
            statusAuditionResumeRole != null -> "启动中"
            statusActive -> when {
                statusEngineError != null -> "错误"
                statusEngineReady -> "运行中"
                else -> "启动中"
            }
            statusEngineError != null || statusLastError != null -> "错误"
            desiredRoleId != null || pendingStopTakeover -> "启动中"
            else -> "未启动"
        }
        statusEngineText.text = "引擎：$engineLabel"
        val starting = engineLabel == "启动中"
        statusEngineDot.visibility = if (starting) View.GONE else View.VISIBLE
        statusEngineDots.visibility = if (starting) View.VISIBLE else View.GONE
        if (starting) statusEngineDots.start() else statusEngineDots.stop()
        statusEngineDot.setTextColor(
            when (engineLabel) {
                "运行中" -> UiKit.OK
                "启动中" -> UiKit.WARN
                "错误" -> 0xFFFF6B6B.toInt()
                "试听中", "试听暂停" -> UiKit.ACCENT_LIGHT
                else -> UiKit.IDLE
            }
        )

        val err = localError ?: statusEngineError ?: statusLastError ?:
            (if (statusAuditionState == "error") statusAuditionError else null)
        val showErr = !err.isNullOrBlank()
        errorBar.visibility = if (showErr) View.VISIBLE else View.GONE
        if (showErr) errorBar.text = "错误：$err"

        val now = System.currentTimeMillis()
        val sec = ((now - localRecordStart).coerceAtLeast(0L)) / 100
        val recordLabel = "${sec / 10}.${sec % 10}s"
        val hint = when {
            localRecording || statusAuditionState == "recording" -> "录音中 $recordLabel（松手结束）"
            statusAuditionState == "processing" ->
                if (statusAuditionResumeRole != null) "试听处理中（暂停接管）" else "试听处理中…"
            statusAuditionState == "playing" ->
                if (statusAuditionResumeRole != null) "试听播放中（暂停接管）" else "试听播放中…"
            statusAuditionState == "error" -> "试听失败"
            statusAuditionResumeRole != null -> "试听结束，正在恢复接管…"
            quickHint.isNotEmpty() && now < quickHintUntil -> quickHint
            else -> "长按录音（0-10s）"
        }
        bottomHint.text = hint
        bottomHint.setTextColor(
            if (localRecording || statusAuditionState == "recording" ||
                statusAuditionState == "processing" || statusAuditionState == "playing"
            ) UiKit.ACCENT_LIGHT else UiKit.TEXT_HINT
        )

        if (settingsVisible) refreshEarAvailability()
    }

    private fun normalizeRoles(input: List<RoleItem>): List<RoleItem> {
        val seen = HashSet<String>()
        val out = ArrayList<RoleItem>()
        for (r in input) {
            if (r.id.isBlank() || r.id == "original" || !seen.add(r.id)) continue
            out.add(RoleItem(r.id, r.name.ifBlank { r.id }))
        }
        return out
    }

    private fun renderRoleList() {
        if (!::roleList.isInitialized) return
        roleList.removeAllViews()
        addRoleRow("original", "原声", "不用角色模型", selectedRoleId == "original")
        for (r in roles) {
            addRoleRow(r.id, r.name, "RVC 角色模型", selectedRoleId == r.id)
        }
        if (roles.isEmpty()) {
            val hint = UiKit.text(
                ctx,
                "未发现角色缓存；请先打开新版 RVC Mobile 同步角色",
                10.5f,
                UiKit.TEXT_HINT,
            ).apply {
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(14), dp(8), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }
            roleList.addView(hint)
        }
    }

    private fun addRoleRow(
        id: String,
        name: String,
        subtitle: String,
        selected: Boolean,
    ) {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            minimumHeight = dp(54)
            background = UiKit.ripple(
                if (selected) {
                    UiKit.roundRect(ctx, UiKit.CARD_BG_SELECTED, 12f, UiKit.ACCENT, 1.5f)
                } else {
                    UiKit.roundRect(ctx, UiKit.CARD_BG, 12f, UiKit.STROKE_SUBTLE, 1f)
                }
            )
            isClickable = true
            contentDescription = if (id == "original") "原声，点击停止变声回到原声" else "角色 $name，点击接管变声"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
            setOnClickListener { onRoleClicked(id) }
        }
        val texts = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val title = UiKit.text(ctx, name, 14f, Color.WHITE, true)
        val sub = UiKit.text(ctx, subtitle, 10f, UiKit.TEXT_HINT).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(2) }
        }
        texts.addView(title)
        texts.addView(sub)
        val check = UiKit.text(
            ctx,
            if (selected) "✓" else "○",
            if (selected) 16f else 15f,
            if (selected) UiKit.ACCENT else 0x55FFFFFF,
            true,
        ).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
        }
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(6)
        })
        row.addView(check)
        roleList.addView(row)
    }

    // ===================== 设置页 =====================

    private fun openSettingsPage() {
        settingsVisible = true
        refreshEarAvailability()
        syncSettingsUi()
        settingsOverlay?.visibility = View.VISIBLE
    }

    private fun closeSettingsPage() {
        settingsVisible = false
        settingsOverlay?.visibility = View.GONE
    }

    private fun onParamsEdited() {
        if (syncingSettings) return
        paramsDirty = true
        if (client.isConnected) {
            pushParams()
        } else if (!client.isBusy) {
            // 首次改参数即绑定 RvcControlService(只绑定控制服务,不启动变声接管);
            // 绑定成功后 onBoundChanged 会补发当前参数到 App 的 prefs + 只读缓存。
            client.bind()
        }
        updateStatusUi()
    }

    private fun pushParams() {
        val sent = params
        client.setParams(sent) { j ->
            if (sent != params) return@setParams
            if (j != null && j.optBoolean("ok", false)) {
                paramsDirty = false
                if (localError?.startsWith("参数保存失败") == true) localError = null
            } else {
                // 失败/断连都清除 dirty,允许后续 getStatus/缓存重新把 UI 对齐到真实值。
                paramsDirty = false
                if (j != null) {
                    localError = "参数保存失败：${j.optString("error", "未知错误")}"
                } else {
                    localError = "参数保存失败：控制服务未响应"
                }
                updateStatusUi()
            }
        }
    }

    private fun pushEarMonitor() {
        val sent = earMonitorOn
        client.setEarMonitor(sent) { j ->
            if (sent != earMonitorOn) return@setEarMonitor
            if (j != null && j.optBoolean("ok", false)) {
                earDirty = false
            } else {
                earDirty = false
                earMonitorOn = !sent
                localError = if (j != null) {
                    "耳返设置保存失败：${j.optString("error", "未知错误")}"
                } else {
                    "耳返设置保存失败：控制服务未响应"
                }
                updateEarUi()
                updateStatusUi()
            }
        }
    }

    private fun isEarMonitorDevice(dev: AudioDeviceInfo): Boolean {
        if (!dev.isSink) return false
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

    private fun refreshEarAvailability() {
        val am = ctx.getSystemService(AudioManager::class.java)
        val allowed = try {
            val devs: Array<AudioDeviceInfo> =
                am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) ?: emptyArray()
            devs.any { isEarMonitorDevice(it) }
        } catch (_: Throwable) { false }
        earMonitorAllowed = allowed
        updateEarUi()
    }

    private fun updateEarUi() {
        val pill = earPill ?: return
        val sub = earSubtitle ?: return
        val toggle = earToggle ?: return
        val thumb = earToggleThumb ?: return
        val activeOn = earMonitorAllowed && earMonitorOn
        pill.text = if (earMonitorAllowed) "可用" else "需耳机"
        pill.setTextColor(if (earMonitorAllowed) UiKit.ACCENT_LIGHT else UiKit.TEXT_SECONDARY)
        pill.background = UiKit.roundRect(
            ctx,
            if (earMonitorAllowed) UiKit.PILL_BG else 0x1FFFFFFF,
            8f,
            if (earMonitorAllowed) UiKit.PILL_STROKE else 0x26FFFFFF,
            0.8f,
        )
        sub.text = when {
            !earMonitorAllowed -> "未检测到耳机/蓝牙输出；插入耳机后可用（避免外放啸叫）"
            earMonitorOn -> "已开启；实时耳返只输出到耳机，断开自动停止"
            else -> "检测到耳机/蓝牙输出，可开启实时耳返（仅输出到耳机）"
        }
        toggle.alpha = if (earMonitorAllowed) 1f else 0.35f
        toggle.isEnabled = earMonitorAllowed
        toggle.background = UiKit.roundRect(
            ctx,
            if (activeOn) UiKit.ACCENT else 0x44FFFFFF,
            12f,
        )
        val lp = thumb.layoutParams as FrameLayout.LayoutParams
        lp.leftMargin = dp(if (activeOn) 19 else 3)
        thumb.layoutParams = lp
    }

    private fun openRvcApp() {
        try {
            val i = Intent().apply {
                component = android.content.ComponentName(PKG, CLS_APP)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            ctx.startActivity(i)
        } catch (t: Throwable) {
            Log.w(TAG, "startActivity RVC app failed: ${t.javaClass.simpleName}: ${t.message}")
            if (client.isConnected) {
                client.openApp { j ->
                    if (j == null || !j.optBoolean("ok", false)) {
                        localError = "无法打开 RVC App：${j?.optString("error") ?: t.message}"
                        updateStatusUi()
                    }
                }
            } else {
                localError = "无法打开 RVC App：${t.message ?: t.javaClass.simpleName}"
                updateStatusUi()
            }
        }
    }
}
