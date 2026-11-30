package com.hpplay.carlink

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.hpplay.CarlinkOverlayPrefs
import com.hpplay.host.R

/**
 * CarLink 投屏悬浮球设置。
 *
 * 投屏画面上现在只有**一颗球**：点一下展开「退出 / 设置 / 返回主页面」，长按进本页，
 * 按住可以拖到任意位置。这里负责三件事：
 *  1. 球要不要显示、球里放哪几个菜单项；
 *  2. 球多大（小屏车机可以调小，少挡画面）；
 *  3. 球落在哪个像素 + 这个像素按哪个分辨率解释。
 *
 * 为什么单独成页：设置主页由公共设置宿主统一渲染，而"球在哪"这种像素级对齐只有真机才调得准。
 * 不同车机的面板分辨率、状态栏高度、内饰遮挡都不一样，所以这里同时给「拖动预览」和
 * 「直接填坐标 + 坐标基准」两条路——1280×720 存的位置换到 1920×1080 上会按比例换算，不会跑出屏幕。
 */
class CarlinkOverlaySettingsActivity : com.hpplay.LanguageAwareActivity() {

    private lateinit var prefs: CarlinkOverlayPrefs.Overlay
    private lateinit var footer: TextView

    private lateinit var showBallSwitch: Switch
    private lateinit var menuExitSwitch: Switch
    private lateinit var menuSettingsSwitch: Switch
    private lateinit var menuSwitch: Switch
    private lateinit var ballXField: EditText
    private lateinit var ballYField: EditText

    private lateinit var preview: FrameLayout
    private lateinit var previewLabel: TextView
    private lateinit var ballChip: TextView
    private lateinit var basisLabel: TextView
    private lateinit var streamLabel: TextView
    private lateinit var basisWField: EditText
    private lateinit var basisHField: EditText
    private lateinit var sizeRow: LinearLayout
    private var previewWidth = 0
    private var previewHeight = 0
    private var screenWidth = 1
    private var screenHeight = 1

    private var bg = Color.parseColor("#0F1418")
    private var card = Color.parseColor("#1A2026")
    private var textColor = Color.parseColor("#E7EDF3")
    private var subColor = Color.parseColor("#93A0AC")
    private var accent = Color.parseColor("#4C8DFF")
    private var border = Color.parseColor("#2A333C")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!com.hpplay.ConsentGate.canProceed(this)) {
            finish()
            return
        }
        val dark = (resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        if (!dark) {
            bg = Color.parseColor("#F4F6F9")
            card = Color.parseColor("#FFFFFF")
            textColor = Color.parseColor("#1B2026")
            subColor = Color.parseColor("#66727E")
            accent = Color.parseColor("#2F6FE4")
            border = Color.parseColor("#DCE2E8")
        }
        val dm = resources.displayMetrics
        screenWidth = dm.widthPixels.coerceAtLeast(1)
        screenHeight = dm.heightPixels.coerceAtLeast(1)
        prefs = CarlinkOverlayPrefs.load(this)
        restoreSystemBars()
        setContentView(buildRoot())
        syncFields()
    }

    // ------------------------------------------------------------------ layout

    private fun buildRoot(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            // 底部留出固定动作栏的高度，否则最后一段内容会被「返回 / 保存」压住。
            setPadding(dp(20), dp(18), dp(20), dp(96))
        }

        root.addView(TextView(this).apply {
            text = getString(R.string.settings_ball_title)
            setTextColor(textColor)
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = getString(R.string.settings_ball_subtitle)
            setTextColor(subColor)
            textSize = 13f
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(8), 0, dp(14))
        })

        // 1. 显示 + 菜单项
        val showCard = card()
        val showRow = switchRow(
            getString(R.string.settings_overlay_show_ball),
            getString(R.string.settings_overlay_show_ball_desc),
            prefs.showBall,
        ) { checked ->
            prefs = prefs.copy(showBall = checked)
            persist()
            applyPreview()
        }
        showBallSwitch = showRow.second
        showCard.addView(showRow.first)
        showCard.addView(divider())
        val exitRow = switchRow(
            getString(R.string.settings_overlay_show_exit),
            getString(R.string.settings_overlay_show_exit_desc),
            prefs.showExit,
        ) { checked ->
            prefs = prefs.copy(showExit = checked)
            persist()
            applyPreview()
        }
        menuExitSwitch = exitRow.second
        showCard.addView(exitRow.first)
        showCard.addView(divider())
        val settingsRow = switchRow(
            getString(R.string.settings_overlay_show_settings),
            getString(R.string.settings_overlay_show_settings_desc),
            prefs.showSettings,
        ) { checked ->
            prefs = prefs.copy(showSettings = checked)
            persist()
            applyPreview()
        }
        menuSettingsSwitch = settingsRow.second
        showCard.addView(settingsRow.first)
        showCard.addView(divider())
        val switchRowView = switchRow(
            getString(R.string.settings_overlay_show_switch),
            getString(R.string.settings_overlay_show_switch_desc),
            prefs.showSwitch,
        ) { checked ->
            prefs = prefs.copy(showSwitch = checked)
            persist()
            applyPreview()
        }
        menuSwitch = switchRowView.second
        showCard.addView(switchRowView.first)
        root.addView(showCard)

        // 2. 球径
        root.addView(sectionTitle(getString(R.string.settings_ball_size)))
        val sizeCard = card()
        sizeCard.addView(TextView(this).apply {
            text = getString(R.string.settings_ball_size_desc)
            setTextColor(subColor)
            textSize = 12f
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(12), 0, dp(4))
        })
        sizeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(10))
        }
        listOf(40, 48, 56, 64, 72).forEach { size ->
            sizeRow.addView(presetButton("${size}dp") {
                prefs = prefs.copy(ballSizeDp = size)
                persist()
                syncSizeButtons()
                applyPreview()
            }, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) })
        }
        sizeCard.addView(sizeRow)
        root.addView(sizeCard)

        // 3. 预览（可直接拖动球）
        root.addView(sectionTitle(getString(R.string.settings_ball_position)))
        root.addView(TextView(this).apply {
            text = getString(R.string.settings_ball_position_desc)
            setTextColor(subColor)
            textSize = 12f
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(4), 0, 0, dp(6))
        })
        preview = FrameLayout(this).apply {
            setBackgroundDrawable(rounded(card, 14, border))
            previewLabel = TextView(this@CarlinkOverlaySettingsActivity).apply {
                text = getString(R.string.settings_ball_preview_hint)
                setTextColor(subColor)
                textSize = 11f
                setPadding(dp(12), dp(10), 0, 0)
            }
            addView(previewLabel)
        }
        root.addView(preview, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(220),
        ).apply { topMargin = dp(6) })
        ballChip = chip(getString(R.string.cast_ball_glyph), accent).also { preview.addView(it) }
        attachDrag(ballChip)
        preview.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            previewWidth = (r - l)
            previewHeight = (b - t)
            applyPreview()
        }

        // 4. 像素输入
        root.addView(sectionTitle(getString(R.string.settings_ball_title) + " · XY"))
        val posCard = card()
        ballXField = numberField()
        ballYField = numberField()
        posCard.addView(inputRow(
            getString(R.string.settings_ball_position),
            ballXField,
            ballYField,
        ) {
            val x = parsed(ballXField, prefs.ballX)
            val y = parsed(ballYField, prefs.ballY)
            prefs = prefs.copy(ballX = x, ballY = y)
            persist(); applyPreview()
        })
        posCard.addView(divider())
        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(10))
        }
        quickRow.addView(presetButton(getString(R.string.settings_ball_center_right)) {
            prefs = prefs.copy(ballX = CarlinkOverlayPrefs.AUTO, ballY = CarlinkOverlayPrefs.AUTO)
            syncFields(); persist(); applyPreview()
            toast(getString(R.string.settings_ball_center_right))
        }, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) })
        quickRow.addView(presetButton(getString(R.string.settings_ball_apply)) {
            prefs = prefs.copy(
                ballX = parsed(ballXField, prefs.ballX),
                ballY = parsed(ballYField, prefs.ballY),
            )
            persist(); applyPreview()
            toast(getString(R.string.settings_ball_saved))
        }, LinearLayout.LayoutParams(0, dp(40), 1f))
        posCard.addView(quickRow)
        root.addView(posCard)

        // 5. 坐标基准
        root.addView(sectionTitle(getString(R.string.settings_ball_basis_title)))
        root.addView(TextView(this).apply {
            text = getString(R.string.settings_ball_basis_desc)
            setTextColor(subColor)
            textSize = 12f
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(4), 0, 0, dp(6))
        })
        root.addView(buildResolutionCard())

        root.addView(TextView(this).apply {
            text = getString(R.string.settings_overlay_reset)
            setTextColor(accent)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), dp(16), 0, dp(4))
            setOnClickListener {
                CarlinkOverlayPrefs.reset(this@CarlinkOverlaySettingsActivity)
                prefs = CarlinkOverlayPrefs.load(this@CarlinkOverlaySettingsActivity)
                syncFields()
                applyPreview()
                toast(getString(R.string.settings_overlay_reset))
            }
        })

        footer = TextView(this).apply {
            setTextColor(subColor)
            textSize = 12f
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(14), 0, dp(4))
        }
        root.addView(footer)

        val scroll = ScrollView(this).apply {
            addView(root)
            setBackgroundColor(bg)
            isFillViewport = true
        }
        // 底部固定动作栏：父页面是全屏的（没有系统栏），不给显式出口就进得来出不去。
        return FrameLayout(this).apply {
            setBackgroundColor(bg)
            addView(scroll, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            addView(buildBottomBar(), FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ))
        }
    }

    /** 底部动作栏：左「返回」（不保存改动，直接退出），右「保存」（写盘并留在本页）。 */
    private fun buildBottomBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(20), dp(10), dp(20), dp(12))
        setBackgroundColor(bg)
        addView(actionButton(getString(R.string.settings_ball_back), subColor, textColor) {
            finish()
        }, LinearLayout.LayoutParams(0, dp(46), 1f))
        addView(View(this@CarlinkOverlaySettingsActivity).apply { },
            LinearLayout.LayoutParams(dp(12), dp(1)))
        addView(actionButton(getString(R.string.settings_ball_save), accent, Color.WHITE) {
            persist()
            toast(getString(R.string.settings_ball_saved))
        }, LinearLayout.LayoutParams(0, dp(46), 1f))
    }

    private fun actionButton(label: String, fill: Int, ink: Int, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(ink)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            background = rounded(fill, 10, if (fill == accent) accent else border)
            setOnClickListener { onClick() }
        }

    /** 本页要有系统栏：父页面可能按投屏设置隐藏了状态栏/导航栏，那样子页面既没有返回键也没有可视出口。 */
    @Suppress("DEPRECATION")
    private fun restoreSystemBars() {
        // 这里不用 androidx.core：:carlink 拿不到 androidx.core 的编译类路径。平台 API 足够。
        runCatching {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        }
    }

    // -------------------------------------------------------------- resolution

    /** 坐标基准宽：用户设过就用设的，否则跟随当前窗口。 */
    private fun basisW(): Int = if (prefs.basisWidth > 0) prefs.basisWidth else screenWidth

    private fun basisH(): Int = if (prefs.basisHeight > 0) prefs.basisHeight else screenHeight

    /**
     * 坐标基准卡片：当前软件分辨率 / 上次投屏分辨率 / 自定义。
     *
     * 车机面板分辨率和手机编出来的投屏分辨率常常不同（1280×720 对 1920×1080）。
     * 用一个明确的基准换算，才不会出现"在预览里拖到右下角、实车上跑到屏幕外"。
     */
    private fun buildResolutionCard(): View {
        val cardView = card()
        basisLabel = TextView(this).apply {
            setTextColor(textColor)
            textSize = 14f
            setPadding(0, dp(12), 0, dp(2))
        }
        streamLabel = TextView(this).apply {
            setTextColor(subColor)
            textSize = 12f
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(2))
        }
        presetRow.addView(presetButton(getString(R.string.settings_ball_basis_use_current)) {
            applyBasis(screenWidth, screenHeight, getString(R.string.settings_ball_basis_use_current))
        }, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) })
        presetRow.addView(presetButton(getString(R.string.settings_ball_basis_use_last)) {
            val w = prefs.streamWidth
            val h = prefs.streamHeight
            if (w <= 0 || h <= 0) {
                toast(getString(R.string.settings_ball_basis_last) + " -")
            } else {
                applyBasis(w, h, getString(R.string.settings_ball_basis_use_last))
            }
        }, LinearLayout.LayoutParams(0, dp(42), 1f))

        basisWField = numberField()
        basisHField = numberField()
        val customRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(12))
            addView(TextView(this@CarlinkOverlaySettingsActivity).apply {
                text = getString(R.string.settings_ball_basis_custom)
                setTextColor(textColor)
                textSize = 14f
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(smallLabel("W"))
            addView(basisWField, LinearLayout.LayoutParams(dp(76), ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(smallLabel(" H"))
            addView(basisHField, LinearLayout.LayoutParams(dp(76), ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val applyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8))
        }
        applyRow.addView(presetButton(getString(R.string.settings_ball_basis_apply_custom)) {
            val w = basisWField.text?.toString()?.trim()?.toIntOrNull() ?: 0
            val h = basisHField.text?.toString()?.trim()?.toIntOrNull() ?: 0
            if (w <= 0 || h <= 0) {
                toast("W/H")
            } else {
                applyBasis(w, h, getString(R.string.settings_ball_basis_custom) + " $w x $h")
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)))

        cardView.addView(basisLabel)
        cardView.addView(streamLabel)
        cardView.addView(presetRow)
        cardView.addView(customRow)
        cardView.addView(applyRow)
        updateBasisLabels()
        return cardView
    }

    private fun presetButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        setTextColor(accent)
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(4), 0, dp(4), 0)
        background = rounded(card, 9, border)
        setOnClickListener { onClick() }
    }

    /**
     * 切换坐标基准，并把已存的球位从旧基准等比换算到新基准。
     * 不换算的话，改基准会让球"跳"到别处：同一组像素在 1280 与 1920 的画面上代表两个位置。
     */
    private fun applyBasis(width: Int, height: Int, note: String) {
        if (width <= 0 || height <= 0) {
            toast(getString(R.string.settings_ball_basis_custom))
            return
        }
        val oldW = basisW()
        val oldH = basisH()
        fun rescale(value: Int, oldSpan: Int, newSpan: Int): Int =
            if (value == CarlinkOverlayPrefs.AUTO || oldSpan <= 0) value
            else (value.toFloat() * newSpan / oldSpan).toInt()

        prefs = prefs.copy(
            ballX = rescale(prefs.ballX, oldW, width),
            ballY = rescale(prefs.ballY, oldH, height),
            basisWidth = width,
            basisHeight = height,
        )
        syncFields()
        persist()
        applyPreview()
        toast(note)
    }

    private fun updateBasisLabels() {
        if (!::basisLabel.isInitialized) return
        basisLabel.text = "${getString(R.string.settings_ball_basis_title)} ${basisW()} x ${basisH()} px"
        streamLabel.text = "${getString(R.string.settings_ball_basis_current)} ${screenWidth}x$screenHeight" +
            if (prefs.streamWidth > 0 && prefs.streamHeight > 0) {
                "　${getString(R.string.settings_ball_basis_last)} ${prefs.streamWidth}x${prefs.streamHeight}"
            } else {
                "　${getString(R.string.settings_ball_basis_last)} -"
            }
        if (::basisWField.isInitialized) {
            basisWField.setText(basisW().toString())
            basisHField.setText(basisH().toString())
        }
    }

    private fun sectionTitle(title: String): TextView = TextView(this).apply {
        text = title
        setTextColor(textColor)
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(4), dp(18), 0, dp(8))
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(6), dp(14), dp(6))
        background = rounded(card, 14, border)
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(border)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1),
        )
    }

    private fun switchRow(
        title: String,
        desc: String,
        checked: Boolean,
        onToggle: (Boolean) -> Unit,
    ): Pair<View, Switch> {
        val sw = Switch(this).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, value -> onToggle(value) }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(12))
            addView(LinearLayout(this@CarlinkOverlaySettingsActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(this@CarlinkOverlaySettingsActivity).apply {
                    text = title
                    setTextColor(textColor)
                    textSize = 14.5f
                })
                addView(TextView(this@CarlinkOverlaySettingsActivity).apply {
                    text = desc
                    setTextColor(subColor)
                    textSize = 12f
                    setPadding(0, dp(3), 0, 0)
                })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(sw)
        }
        return row to sw
    }

    private fun inputRow(
        label: String,
        xField: EditText,
        yField: EditText,
        onCommit: () -> Unit,
    ): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(12), 0, dp(12))
        addView(TextView(this@CarlinkOverlaySettingsActivity).apply {
            text = label
            setTextColor(textColor)
            textSize = 14f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(smallLabel(getString(R.string.settings_ball_x)))
        addView(xField, LinearLayout.LayoutParams(dp(76), ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(smallLabel("  " + getString(R.string.settings_ball_y)))
        addView(yField, LinearLayout.LayoutParams(dp(76), ViewGroup.LayoutParams.WRAP_CONTENT))
        xField.setOnFocusChangeListener { _, focused -> if (!focused) onCommit() }
        yField.setOnFocusChangeListener { _, focused -> if (!focused) onCommit() }
    }

    private fun smallLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(subColor)
        textSize = 12f
        setPadding(dp(6), 0, dp(4), 0)
    }

    private fun numberField(): EditText = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
        textSize = 14f
        setTextColor(textColor)
        background = rounded(card, 8, border)
        setPadding(dp(8), dp(6), dp(8), dp(6))
        setSingleLine(true)
    }

    /** 预览里的那颗球：圆形、居中一个省略号，就是投屏页上的样子。 */
    private fun chip(label: String, color: Int): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }

    private fun rounded(color: Int, radius: Int, stroke: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        setStroke(dp(1), stroke)
    }

    // ------------------------------------------------------------------ preview

    /** 默认位置：右侧竖直居中（与宿主内置布局一致）。 */
    private fun defaultBallPx(): Pair<Int, Int> {
        val size = dp(prefs.sanitizedSizeDp())
        return (basisW() - size - dp(16)).coerceAtLeast(0) to ((basisH() - size) / 2).coerceAtLeast(0)
    }

    private fun applyPreview() {
        if (previewWidth <= 0 || previewHeight <= 0) return
        if (!::footer.isInitialized) return
        val (bx, by) = if (prefs.ballHasPosition) {
            resolve(prefs.ballX, prefs.ballY, defaultBallPx())
        } else {
            defaultBallPx()
        }
        placeBall(bx, by, prefs.showBall)
        updateBasisLabels()
        previewLabel.text = getString(R.string.settings_ball_basis_title) +
            " ${basisW()}x${basisH()}px　${"%.2f".format(previewWidth.toFloat() / basisW())}x"
        val menuCount = listOf(prefs.showExit, prefs.showSwitch, prefs.showSettings).count { it }
        footer.text = "$bx,$by px　·　" +
            (if (prefs.showBall && menuCount > 0) "$menuCount" else "0") + " / 3"
    }

    private fun resolve(x: Int, y: Int, fallback: Pair<Int, Int>): Pair<Int, Int> =
        (if (x == CarlinkOverlayPrefs.AUTO) fallback.first else x) to
            (if (y == CarlinkOverlayPrefs.AUTO) fallback.second else y)

    private fun placeBall(xPx: Int, yPx: Int, visible: Boolean) {
        ballChip.visibility = if (visible) View.VISIBLE else View.GONE
        // 预览框代表的是「坐标基准」那一张画布，而不是本页窗口——基准和窗口分辨率可能不同。
        val scaleX = previewWidth.toFloat() / basisW()
        val scaleY = previewHeight.toFloat() / basisH()
        val size = (dp(prefs.sanitizedSizeDp()) * scaleX).toInt().coerceAtLeast(dp(18))
        val lp = (ballChip.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(size, size))
        lp.width = size
        lp.height = size
        lp.leftMargin = (xPx * scaleX).toInt().coerceIn(0, (previewWidth - size).coerceAtLeast(0))
        lp.topMargin = (yPx * scaleY).toInt().coerceIn(0, (previewHeight - size).coerceAtLeast(0))
        ballChip.layoutParams = lp
        ballChip.textSize = (prefs.sanitizedSizeDp() * scaleX / 3f).coerceAtLeast(9f)
    }

    /** 预览里拖动球 → 反算基准分辨率像素 → 落盘。 */
    private fun attachDrag(chip: View) {
        var downX = 0f
        var downY = 0f
        var startMarginX = 0
        var startMarginY = 0
        chip.setOnTouchListener { view, event ->
            val lp = view.layoutParams as? FrameLayout.LayoutParams
            if (lp == null) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startMarginX = lp.leftMargin
                    startMarginY = lp.topMargin
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (previewWidth <= 0 || previewHeight <= 0) return@setOnTouchListener false
                    val scaleX = previewWidth.toFloat() / basisW()
                    val scaleY = previewHeight.toFloat() / basisH()
                    val newMarginX = (startMarginX + (event.rawX - downX)).toInt()
                        .coerceIn(0, (previewWidth - view.width).coerceAtLeast(0))
                    val newMarginY = (startMarginY + (event.rawY - downY)).toInt()
                        .coerceIn(0, (previewHeight - view.height).coerceAtLeast(0))
                    lp.leftMargin = newMarginX
                    lp.topMargin = newMarginY
                    view.layoutParams = lp
                    val px = (newMarginX / scaleX).toInt()
                    val py = (newMarginY / scaleY).toInt()
                    prefs = prefs.copy(ballX = px, ballY = py)
                    ballXField.setText(px.toString())
                    ballYField.setText(py.toString())
                    footer.text = "$px,$py px"
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    persist()
                    applyPreview()
                    true
                }
                else -> false
            }
        }
        chip.isClickable = true
    }

    // ------------------------------------------------------------------ helpers

    private fun syncFields() {
        ballXField.setText(if (prefs.ballX == CarlinkOverlayPrefs.AUTO) "" else prefs.ballX.toString())
        ballYField.setText(if (prefs.ballY == CarlinkOverlayPrefs.AUTO) "" else prefs.ballY.toString())
        showBallSwitch.isChecked = prefs.showBall
        menuExitSwitch.isChecked = prefs.showExit
        menuSettingsSwitch.isChecked = prefs.showSettings
        menuSwitch.isChecked = prefs.showSwitch
        updateBasisLabels()
        syncSizeButtons()
    }

    /** 让当前球径对应的按钮高亮，其它按钮回落成普通描边。 */
    private fun syncSizeButtons() {
        if (!::sizeRow.isInitialized) return
        val current = prefs.sanitizedSizeDp()
        for (i in 0 until sizeRow.childCount) {
            val view = sizeRow.getChildAt(i) as? TextView ?: continue
            val value = view.text?.toString()?.removeSuffix("dp")?.toIntOrNull() ?: continue
            val selected = value == current
            view.setTextColor(if (selected) Color.WHITE else accent)
            view.background = rounded(if (selected) accent else card, 9, if (selected) accent else border)
        }
    }

    private fun parsed(field: EditText, current: Int): Int {
        val raw = field.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty() || raw == "-") return current
        return raw.toIntOrNull() ?: current
    }

    private fun persist() {
        CarlinkOverlayPrefs.save(this, prefs)
        com.hpplay.SessionLogger.log(
            "carlink",
            "overlay ball prefs: show=${prefs.showBall} size=${prefs.ballSizeDp}dp " +
                "pos=${prefs.ballX},${prefs.ballY} basis=${basisW()}x${basisH()} " +
                "menu(exit=${prefs.showExit},switch=${prefs.showSwitch},settings=${prefs.showSettings})",
        )
    }

    private fun toast(message: String) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
