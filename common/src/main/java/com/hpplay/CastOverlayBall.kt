package com.hpplay

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

import com.hpplay.host.R
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 三协议（CarPlay / CarLife / CarLink）**共用**的投屏悬浮球。
 *
 * 为什么抽出来：之前只有 CarLink 宿主里内联了一颗球，CarPlay、CarLife 各自还挂着"左上退出 +
 * 右上切换协议"两个按钮，三套界面三套位置，用户每换一个协议就得重新适应；而且每套坐标各存一份，
 * 想统一调位置得改三处。现在球和菜单只有这一份实现，三个宿主只是把三个动作接进来。
 *
 * 行为：
 *  - 球可以拖到窗口任意位置，松手落盘；坐标按 [CarlinkOverlayPrefs] 的"基准分辨率"存，
 *    换到别的分辨率/窗口时按比例换算并夹在窗口内，不会落到屏幕外。
 *  - 点一下展开「退出 / 切换 / 设置」，菜单贴球摆放（左边放不下翻到右边），8 秒自动收起。
 *  - 长按直接进「投屏悬浮球」设置页。
 *  - 只有投屏画面真正出来（[setCastReady] 为 true）且用户没关掉球时才显示；关掉球或把三个菜单项
 *    全关时不占地方。
 *
 * 注意：这是**投屏页内的普通 View**，不是系统悬浮窗；切到别的应用看不到，这是有意的。
 */
class CastOverlayBall(
    private val activity: Activity,
    private val root: FrameLayout,
    /** 会话日志 / logcat 用的协议名：carplay / carlife / carlink。 */
    private val tag: String,
    /** 每次刷新都重新取一次配色，宿主切深色/浅色后球和菜单才跟着变。 */
    private val currentPalette: () -> SettingsPalette,
    private val onExit: () -> Unit,
    private val onSwitch: () -> Unit,
    private val onSettings: () -> Unit,
    /**
     * 长按球的动作。默认等同「设置」：common 模块看不到 carlink 模块里的
     * 「投屏悬浮球」专用页，长按统一落到共享设置页的同一个分类里，避免多一条模块依赖。
     */
    private val onLongPress: () -> Unit = onSettings,
) {
    private companion object {
        const val LOG_TAG = "CastOverlayBall"
        const val MENU_WIDTH_DP = 150
        const val ROW_HEIGHT_DP = 44
        const val GAP_DP = 10
        const val AUTO_HIDE_MILLIS = 8_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val autoHide = Runnable { hideMenu() }

    private var ballView: FrameLayout? = null
    private var menuView: LinearLayout? = null
    private var ballSizePx = 0
    private var basisW = 0
    private var basisH = 0
    private var panelW = 0
    private var panelH = 0
    private var castReady = false

    private fun dp(value: Int): Int =
        (activity.resources.displayMetrics.density * value).roundToInt()

    /** 把球和菜单挂到宿主根布局上。只调用一次。 */
    fun attach() {
        if (ballView != null) return
        val prefs = CarlinkOverlayPrefs.load(activity)
        ballSizePx = dp(prefs.sanitizedSizeDp())
        val palette = currentPalette()
        val ball = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(palette.surfaceElevated)
                setStroke(dp(1), palette.cardBorder)
            }
            isClickable = true
            isFocusable = true
            contentDescription = activity.getString(R.string.cast_ball_hint)
            alpha = 0.92f
            visibility = View.GONE
        }
        ball.addView(
            TextView(activity).apply {
                text = activity.getString(R.string.cast_ball_glyph)
                setTextColor(palette.title)
                textSize = (prefs.sanitizedSizeDp() / 3).toFloat()
                gravity = Gravity.CENTER
                isClickable = false
                isFocusable = false
            },
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            ),
        )
        root.addView(
            ball,
            FrameLayout.LayoutParams(ballSizePx, ballSizePx, Gravity.TOP or Gravity.START).apply {
                leftMargin = dp(16)
                topMargin = dp(16)
            },
        )
        ballView = ball

        val menu = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(palette.surfaceElevated)
                setStroke(dp(1), palette.cardBorder)
            }
            setPadding(dp(6), dp(6), dp(6), dp(6))
            visibility = View.GONE
        }
        root.addView(
            menu,
            FrameLayout.LayoutParams(dp(MENU_WIDTH_DP), dp(1), Gravity.TOP or Gravity.START),
        )
        menuView = menu
        attachTouch(ball)
        refresh()
        log("attached (size=${prefs.sanitizedSizeDp()}dp)")
    }

    /** 投屏画面是否已经出来。三个宿主都在"视频/会话就绪"时置 true，断开时置 false。 */
    fun setCastReady(ready: Boolean) {
        if (castReady == ready) return
        castReady = ready
        refresh()
    }

    /** 设置页改完球径/位置/菜单项后调一次，立即生效。 */
    fun refresh() {
        val ball = ballView ?: return
        // 首帧还没布局时 root.width 为 0，按屏幕尺寸算会把球算偏，等布局完再刷一次。
        if (root.width <= 0) ball.post { if (root.width > 0) refresh() }
        val prefs = CarlinkOverlayPrefs.load(activity)
        val dm = activity.resources.displayMetrics
        panelW = root.width.takeIf { it > 0 } ?: dm.widthPixels
        panelH = root.height.takeIf { it > 0 } ?: dm.heightPixels
        val basis = prefs.basis(panelW, panelH)
        basisW = basis.first
        basisH = basis.second

        val isset = prefs.sanitizedSizeDp()
        val size = dp(isset)
        if (size != ballSizePx) {
            ballSizePx = size
            (ball.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.width = size
                lp.height = size
                ball.layoutParams = lp
            }
            ((ball as? FrameLayout)?.getChildAt(0) as? TextView)?.textSize = (isset / 3).toFloat()
        }
        val palette = currentPalette()
        (ball.background as? GradientDrawable)?.let {
            it.setColor(palette.surfaceElevated)
            it.setStroke(dp(1), palette.cardBorder)
        }
        ((ball as? FrameLayout)?.getChildAt(0) as? TextView)?.setTextColor(palette.title)
        (menuView?.background as? GradientDrawable)?.let {
            it.setColor(palette.surfaceElevated)
            it.setStroke(dp(1), palette.cardBorder)
        }

        val lp = ball.layoutParams as? FrameLayout.LayoutParams
        if (lp != null) {
            lp.gravity = Gravity.TOP or Gravity.START
            lp.leftMargin = clampX(if (prefs.ballX >= 0) scaledX(prefs.ballX) else defaultX(size))
            lp.topMargin = clampY(if (prefs.ballY >= 0) scaledY(prefs.ballY) else defaultY(size))
            ball.layoutParams = lp
        }
        val visible = castReady && prefs.showBall && prefs.menuHasAnyItem
        ball.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) hideMenu()
    }

    fun hideMenu() {
        handler.removeCallbacks(autoHide)
        menuView?.visibility = View.GONE
    }

    private fun toggleMenu() {
        val menu = menuView ?: return
        if (menu.visibility == View.VISIBLE) hideMenu() else showMenu()
    }

    private fun showMenu() {
        val menu = menuView ?: return
        val ball = ballView ?: return
        val prefs = CarlinkOverlayPrefs.load(activity)
        val palette = currentPalette()
        menu.removeAllViews()
        val rowHeight = dp(ROW_HEIGHT_DP)
        fun addRow(label: String, action: () -> Unit) {
            val row = TextView(activity).apply {
                text = label
                setTextColor(palette.text)
                textSize = 14f
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), 0, dp(16), 0)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    hideMenu()
                    log("menu: $label")
                    action()
                }
            }
            menu.addView(
                row,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, rowHeight),
            )
        }
        if (prefs.showExit) addRow(activity.getString(R.string.cast_exit_link), onExit)
        if (prefs.showSwitch) addRow(activity.getString(R.string.cast_menu_switch), onSwitch)
        if (prefs.showSettings) addRow(activity.getString(R.string.settings_open), onSettings)
        if (menu.childCount == 0) return

        val ballLp = ball.layoutParams as? FrameLayout.LayoutParams ?: return
        val menuW = dp(MENU_WIDTH_DP)
        val menuH = menu.childCount * rowHeight + dp(12)
        val gap = dp(GAP_DP)
        var left = ballLp.leftMargin - menuW - gap
        if (left < 0) left = ballLp.leftMargin + ballSizePx + gap
        left = left.coerceIn(0, (panelW - menuW).coerceAtLeast(0))
        val top = ballLp.topMargin.coerceIn(0, (panelH - menuH).coerceAtLeast(0))
        menu.layoutParams = FrameLayout.LayoutParams(menuW, menuH, Gravity.TOP or Gravity.START)
            .apply {
                leftMargin = left
                topMargin = top
            }
        menu.visibility = View.VISIBLE
        menu.bringToFront()
        handler.removeCallbacks(autoHide)
        handler.postDelayed(autoHide, AUTO_HIDE_MILLIS)
    }

    private fun attachTouch(ball: View) {
        val slop = dp(8)
        var downRawX = 0f
        var downRawY = 0f
        var startLeft = 0
        var startTop = 0
        var dragging = false
        ball.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    val lp = v.layoutParams as? FrameLayout.LayoutParams
                    startLeft = lp?.leftMargin ?: 0
                    startTop = lp?.topMargin ?: 0
                    dragging = false
                    v.alpha = 1f
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).roundToInt()
                    val dy = (event.rawY - downRawY).roundToInt()
                    if (!dragging && abs(dx) + abs(dy) > slop) {
                        dragging = true
                        // 一开始拖就把菜单收起，免得菜单跟着球乱跑。
                        hideMenu()
                    }
                    if (dragging) {
                        val lp = v.layoutParams as? FrameLayout.LayoutParams
                        if (lp != null) {
                            lp.leftMargin = clampX(startLeft + dx)
                            lp.topMargin = clampY(startTop + dy)
                            v.layoutParams = lp
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val lp = v.layoutParams as? FrameLayout.LayoutParams
                    if (dragging) {
                        if (event.actionMasked == MotionEvent.ACTION_UP && lp != null) {
                            val bx = unscaledX(lp.leftMargin)
                            val by = unscaledY(lp.topMargin)
                            CarlinkOverlayPrefs.saveBallPosition(activity, bx, by)
                            log("ball moved to ($bx,$by) basis ${basisW}x$basisH")
                        }
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        val held = event.eventTime - event.downTime
                        if (held >= ViewConfiguration.getLongPressTimeout()) {
                            log("long-press -> settings")
                            hideMenu()
                            onLongPress()
                        } else {
                            toggleMenu()
                        }
                    }
                    dragging = false
                    v.alpha = 0.92f
                    true
                }
                else -> false
            }
        }
    }

    private fun log(message: String) {
        Log.i(LOG_TAG, "[$tag] $message")
        runCatching { SessionLogger.log(tag, "overlay ball: $message") }
    }

    // ---- 坐标：存档是"基准分辨率"下的像素，落到当前窗口要按比例换算 ----

    private fun scaledX(x: Int): Int =
        if (x < 0 || basisW <= 0 || basisW == panelW) x
        else (x.toLong() * panelW / basisW).toInt()

    private fun scaledY(y: Int): Int =
        if (y < 0 || basisH <= 0 || basisH == panelH) y
        else (y.toLong() * panelH / basisH).toInt()

    private fun unscaledX(x: Int): Int =
        if (basisW <= 0 || basisW == panelW) x
        else (x.toLong() * basisW / panelW).toInt()

    private fun unscaledY(y: Int): Int =
        if (basisH <= 0 || basisH == panelH) y
        else (y.toLong() * basisH / panelH).toInt()

    private fun clampX(x: Int): Int = x.coerceIn(0, (panelW - ballSizePx).coerceAtLeast(0))

    private fun clampY(y: Int): Int = y.coerceIn(0, (panelH - ballSizePx).coerceAtLeast(0))

    private fun defaultX(size: Int): Int = (panelW - size - dp(16)).coerceAtLeast(0)

    private fun defaultY(size: Int): Int = ((panelH - size) / 2).coerceAtLeast(size + dp(16))
}
