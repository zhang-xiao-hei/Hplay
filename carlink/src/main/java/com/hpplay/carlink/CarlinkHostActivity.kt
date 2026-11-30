package com.hpplay.carlink

import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.content.res.ColorStateList
import com.hpplay.DefaultBackgroundDrawable
import com.hpplay.ProtocolPickerActivity
import com.hpplay.SettingsPalette
import com.hpplay.carlink.ble.CarlinkBleServer
import com.hpplay.carlink.ble.ClientInfo
import com.hpplay.carlink.ble.ServerInfo
import com.hpplay.carlink.channel.CarlinkControl
import com.hpplay.carlink.net.CarlinkHotspot
import com.hpplay.host.R
import kotlin.math.roundToInt

/**
 * CarLink 宿主界面（Hplay 内实现）。
 *
 * 与 CarPlay 宿主保持一致：全屏渐变背景 + 居中「等待连接」hero 卡片（品牌图标 / 标题 / 进度条 /
 * 状态药丸）。只有视频真正开始时才显示 [TextureView] 画面并隐藏等待卡片，避免一进入就是黑屏。
 */
class CarlinkHostActivity : com.hpplay.LanguageAwareActivity() {
    private val tag = "CarlinkHost"
    private var controller: CarlinkController? = null
    private var textureView: TextureView? = null
    private var statusRailView: com.hpplay.rail.StatusRailView? = null
    private var idleOverlay: View? = null
    private var bootCard: View? = null
    private var statusPill: TextView? = null
    private var pairCodeValue: TextView? = null
    private var pairCodeHint: TextView? = null
    private var pairCodePanel: LinearLayout? = null
    private var lanIpValue: TextView? = null
    private var lanHint: TextView? = null
    private var lanPanel: LinearLayout? = null
    private var lanPskInput: EditText? = null
    private var lanPskLabel: TextView? = null
    private var modeToggle: TextView? = null
    /** Top-right "switch protocol" pill — kept only while disconnected; hidden once CarLink is linked. */
    private var switchProtocolButton: TextView? = null
    /** 投屏界面上的悬浮球（连接成功后才有；点开是「退出/设置/返回主页面」菜单，可拖拽）。 */
    private var overlayBallView: View? = null
    private var overlayMenuView: LinearLayout? = null
    private var overlayBallSizePx: Int = 0
    /** 菜单自动收起。驾驶中弹出菜单不收起会挡住画面，也不能一直挂着。 */
    private val overlayHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val hideOverlayMenuRunnable = Runnable { hideOverlayMenu() }
    /** 等待页（未连接）的设置齿轮：连上后让位给悬浮球。 */
    private var settingsGearButton: android.widget.ImageButton? = null
    /** 最近一次已下发给手机的日间/夜间（null = 本次连接还没发过）。 */
    @Volatile private var lastDayNightNotify: Boolean? = null
    private var palette: SettingsPalette = SettingsPalette.of(true)
    private var videoReady = false
    private var hotspot: CarlinkHotspot? = null
    private var bleServer: CarlinkBleServer? = null
    @Volatile private var hotspotInfo: CarlinkHotspot.Info? = null
    @Volatile private var hotspotStarting = false

    /**
     * ICCOA「手机配对码」：**由手机端生成**，经 BLE 写入 ClientInfo.pinCodeOrAuthentication 下发给车机
     * （实测小米系统 ICCOA 车联发的就是 6 位纯数字，如 135567）。车机应把它显示出来，并用它作为
     * AUTH 的认证口令（authPkHmac/agreementPkSig）。车机**不再自己随机生成**——之前那是错的。
     */
    @Volatile private var pairingCode: String = ""

    /**
     * 车机本地生成的 6 位配对码（进页面时生成并显示，等用户在手机弹窗里输入）。
     *
     * 单独留一份，是因为手机经 BLE 回传的口令**未必**等于车机本地生成的那一个——用户可能输入的是
     * 屏幕上最初显示的码，而手机回传的是它自己生成的另一个值。两个都作为 AUTH 候选（见
     * [authPinCandidates]），轮换命中即可，避免"手机算的密钥和车机算的不是同一个"导致握手失败。
     */
    @Volatile private var initialPairingCode: String = ""

    /**
     * 承载方式：
     *  - [MODE_AP]  车机开热点（LocalOnlyHotspot），手机加入车机热点后连车机 AP IP；
     *  - [MODE_LAN] 局域网直连——车机沿用「已连接的 WiFi」（如 UFI-8C4D），手机也连同一个 WiFi，
     *    用 ServerInfo.ipAddress（车机在该局域网的 IP）直连固定端口（AUTH 57209…）。
     *
     * 这台 MT8666 单射频芯片的合法接口组合是 `#{managed,AP}<=1`，即「连着 WiFi(STA) 时开不了热点」。
     * 所以当车机已连 WiFi、又要开热点时二者互斥——局域网直连正是为这种场景准备的（不需要开热点）。
     */
    private var connectionMode: Int = MODE_AP

    /** 进入本页时车机已连接 WiFi 的局域网 IP（非空即代表可用局域网直连）。 */
    @Volatile private var lanIp: String? = null

    /** 车机当前已连接 WiFi 的真实 SSID / 密码 / 频率 / BSSID（局域网直连模式下要原样下发给手机）。 */
    @Volatile private var lanSsid: String? = null
    @Volatile private var lanPsk: String? = null
    @Volatile private var lanFreqMhz: Int = 0
    @Volatile private var lanBssid: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching {
            startService(
                android.content.Intent(this, CarlinkKeepAliveService::class.java),
            )
        }.onFailure { Log.w(tag, "start keep-alive service failed: ${it.message}") }
        // First-run licence gate: no projection screen before the disclaimer is accepted.
        if (!com.hpplay.ConsentGate.canProceed(this)) {
            finish()
            return
        }
        // Defense in depth: libovmsink.so is built at API 27. Should this screen ever be reached on
        // Android 7.x, refuse instead of crashing on the native load.
        if (!com.hpplay.PlatformCapabilities.supportsCarLink) {
            android.widget.Toast.makeText(this, R.string.carlink_needs_android_81, android.widget.Toast.LENGTH_LONG).show()
            finish()
            return
        }
        palette = SettingsPalette.of(
            (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES,
        )

        // ICCOA 的连接码是「车机屏幕显示、手机弹窗里输入」：车机自己生成 6 位数字并显示。
        // 手机若经 BLE 下发了自己的配对码，后面 onClientInfo 会覆盖它（两个值都会作为 AUTH 候选）。
        initialPairingCode = generatePairingCode()
        pairingCode = initialPairingCode

        // 默认用「热点」模式：实测小米 ICCOA 车联在 type=1002 下是「断开当前 WiFi → 连车机热点」，
        // 不支持「双方连同一 WiFi 直连」。单射频车机开热点前会先断开 STA，热点起来后再连回。
        // 仍保留「局域网直连」作为手动可选（底部切换）。
        refreshLanNetwork()
        // 记忆用户上次选择的承载方式；局域网模式下若当前没连 WiFi，退回热点。
        val savedMode = com.hpplay.AirPlayPersistence.loadCarlinkConnectionMode(this)
        connectionMode = if (savedMode == "lan") MODE_LAN else MODE_AP

        val root = FrameLayout(this).apply {
            setBackgroundColor(palette.pageBottom)
        }

        // 视频画面（TextureView）放在最底层且始终 VISIBLE，保证 SurfaceTexture 一定创建、
        // onSurfaceTextureAvailable 一定回调（GONE 的 View 不参与布局，不会创建 Surface）。
        // 空闲时由上层的不透明渐变背景盖住它，因此不会出现黑屏。
        val tv = TextureView(this).apply {
            isOpaque = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        textureView = tv
        root.addView(tv)

        // 空闲覆盖层：与 CarPlay 相同的全屏渐变背景，盖在 TextureView 之上；视频就绪后隐藏。
        val defaultBackground = View(this).apply {
            background = DefaultBackgroundDrawable(this@CarlinkHostActivity, palette.dark)
        }
        idleOverlay = defaultBackground
        root.addView(
            defaultBackground,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        // 居中「等待连接」hero 卡片。
        val card = buildBootCard()
        bootCard = card
        root.addView(
            card,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )

        // 右上角：切换协议。
        val switch = TextView(this).apply {
            setTextColor(palette.text)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(20), dp(10), dp(20), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(palette.surfaceElevated)
                setStroke(dp(1), palette.cardBorder)
            }
            text = getString(R.string.protocol_home_switch)
            setOnClickListener {
                startActivity(Intent(this@CarlinkHostActivity, ProtocolPickerActivity::class.java))
            }
        }
        root.addView(
            switch,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply { topMargin = dp(14); marginEnd = dp(16) },
        )
        this.switchProtocolButton = switch

        // 悬浮球：连接成功后投屏画面上只留这一颗球。
        // 点一下展开「退出 / 设置 / 返回主页面」菜单；长按直接进「投屏悬浮球」设置页；
        // 按住拖动可以放到屏幕任意位置，松手即落盘（基准分辨率像素），下次连接回到原位。
        val ballPrefs = com.hpplay.CarlinkOverlayPrefs.load(this)
        val ballPx = dp(ballPrefs.sanitizedSizeDp())
        val ball = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(palette.surfaceElevated)
                setStroke(dp(1), palette.cardBorder)
            }
            isClickable = true
            isFocusable = true
            contentDescription = getString(R.string.cast_ball_hint)
            alpha = 0.92f
            visibility = View.GONE
        }
        ball.addView(
            TextView(this).apply {
                text = getString(R.string.cast_ball_glyph)
                setTextColor(palette.title)
                textSize = (ballPrefs.sanitizedSizeDp() / 3).toFloat()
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
            FrameLayout.LayoutParams(ballPx, ballPx, Gravity.TOP or Gravity.START).apply {
                leftMargin = dp(16)
                topMargin = dp(16)
            },
        )
        this.overlayBallView = ball
        this.overlayBallSizePx = ballPx

        // 展开菜单：固定宽度的竖排卡片，落位在球旁边（贴边时自动翻到另一侧）。
        val menu = LinearLayout(this).apply {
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
            FrameLayout.LayoutParams(dp(OVERLAY_MENU_WIDTH_DP), dp(1), Gravity.TOP or Gravity.START),
        )
        this.overlayMenuView = menu
        attachBallTouch(ball)

        // 设置齿轮：只在还没连上的等待页提供设置入口（三指下滑同效）。
        // 连上之后它就让位给悬浮球「设置」菜单项，画面上不再堆两个按钮。
        val gear = android.widget.ImageButton(this).apply {
            setImageResource(R.drawable.ic_settings)
            imageTintList = android.content.res.ColorStateList.valueOf(palette.title)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(palette.surface)
                setStroke(dp(1), palette.cardBorder)
            }
            contentDescription = getString(R.string.settings_open)
            visibility = View.GONE
            setOnClickListener { openSettings() }
            // 长按进入 CarLink 专属的悬浮球设置：显示与否 + 尺寸 + 像素位置。
            setOnLongClickListener {
                com.hpplay.SessionLogger.log("carlink", "open overlay settings (gear long-press)")
                startActivity(
                    Intent(this@CarlinkHostActivity, CarlinkOverlaySettingsActivity::class.java),
                )
                true
            }
        }
        root.addView(
            gear,
            FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END)
                .apply { topMargin = dp(72); marginEnd = dp(16) },
        )
        this.settingsGearButton = gear
        attachThreeFingerSettingsGesture(root)

        // Status rail: reserve its strip and inset the video surface, so the ICCOA stream is laid out
        // for the remaining area instead of being covered by the rail.
        setContentView(root)
        com.hpplay.SessionLogger.start(this, "carlink", packageVersionName())
        com.hpplay.SessionLogger.log(
            "carlink",
            "host start: connectionMode=" +
                com.hpplay.AirPlayPersistence.loadCarlinkConnectionMode(this) +
                " hotspotBand=" + com.hpplay.AirPlayPersistence.loadCarlinkBand(this),
        )
        // 第一帧布局完成后再排状态条（需要 root 的真实尺寸）。
        root.post { applyStatusRail(root, tv, switch) }

        val dm = resources.displayMetrics
        // 投屏协商用窗口尺寸（状态条占用边扣掉）；精确重排由 applyStatusRail 在首帧后完成。
        val initialSpec = com.hpplay.rail.StatusRailSettings.spec(
            dm.density,
            dm.widthPixels,
            dm.heightPixels,
            com.hpplay.rail.StatusRailSettings.loadEdge(this),
            false,
        )
        val initialArea = initialSpec.contentArea(dm.widthPixels, dm.heightPixels)
        val config = buildCarConfig(initialArea)
        val ctrl = CarlinkController(
            this,
            config,
            // AUTH 口令候选（按优先级）：① 手机经 BLE 下发的配对码 → ② 车机本地生成的配对码
            // → ③ 与手机共享的 WiFi 密码（热点 PSK / 局域网 WiFi 密码）。
            // 各家 ICCOA 实现的密钥口径并不统一，车机无法预先得知手机用哪一个，
            // 所以给出一串候选，由连接层轮换使用、命中即锁定。
            pinCandidates = { authPinCandidates() },
            listener = object : CarlinkController.Listener {
                override fun onStatus(state: String, detail: String) {
                    Log.i(tag, "[$state] $detail")
                    com.hpplay.SessionLogger.log("carlink", "[$state] $detail")
                    runOnUiThread { updateStatus(state, detail) }
                }
            },
        )
        controller = ctrl

        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: android.graphics.SurfaceTexture, w: Int, h: Int) {
                Log.i(tag, "TextureView available ${w}x$h -> attach surface")
                ctrl.attachSurface(android.view.Surface(st))
            }

            override fun onSurfaceTextureSizeChanged(st: android.graphics.SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture): Boolean {
                ctrl.attachSurface(null)
                return true
            }

            override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) {}
        }

        // 连接层（AUTH/CONTROL/SENSOR/MEDIA/CERT/VIDEO 六个端口的监听）必须独立于画面存在。
        // 手机的顺序是"发现车机 → 连 AUTH 完成握手 → 最后才有视频"；若把端口监听绑在
        // onSurfaceTextureAvailable 上，Surface 未就绪或重建期间车机就是一个死端口，
        // 手机连多少次都连不上——这正是"CarLink 连不上"的一条真实根因。
        ctrl.start()

        // 视频就绪回调：显示画面、隐藏等待卡片。
        ctrl.videoSink.onVideoStarted = {
            runOnUiThread {
                if (!videoReady) {
                    videoReady = true
                    // 记下这一路投屏真实的编码分辨率：设置页里「用上次投屏分辨率」就是取它，
                    // 用户不必自己去猜手机编出来的是 1920x1080 还是 1280x720。
                    com.hpplay.CarlinkOverlayPrefs.saveStreamResolution(
                        this,
                        ctrl.videoSink.streamWidth,
                        ctrl.videoSink.streamHeight,
                    )
                    idleOverlay?.visibility = View.GONE
                    card.visibility = View.GONE
                    // 链接成功后隐藏右上角「切换协议」按钮，避免驾驶中误触。
                    switchProtocolButton?.visibility = View.GONE
                    // 「退出」「设置」是否出现、落在哪个像素，全部由用户设置在 [applyOverlayPrefs] 决定。
                    applyOverlayPrefs()
                    // 连接一建立就把当前明暗下发给手机（参考 APP 的 HU_SEND_CARLINK_SWITCH_DAY_NIGHT_INFO）。
                    lastDayNightNotify = null
                    notifyDayNight()
                }
            }
        }

        // 手机要连进来，必须先「被手机发现 + 处于同一 WiFi」。先起 BLE 广播。
        startBleProvisioning()
        registerBluetoothRestartReceiver()

        // 热点模式：进入本页就预开热点（单射频车机会先断开 STA、起热点、再连回原 WiFi）。
        // 这样手机写入 ClientInfo 时热点已就绪，能立刻拿到有效 ServerInfo，避免手机在开热点的几秒里断开。
        if (connectionMode == MODE_AP) {
            ensureHotspotAndPush()
        } else {
            // 局域网直连：Hplay 自己打开车机 Wi-Fi 并等待它连上，不需要用户去系统设置。
            ensureWifiAndRefresh()
        }

        // 立即把「手机配对码」以及（局域网模式下）车机 IP 显示在等待卡片上，进入本页即可看到，
        // 无需等热点/手机连接，避免"手机弹框要码、车机却没显示"的死结。
        showConnectionInfo()
    }

    /**
     * Reserves the status-rail strip for ICCOA: the reported `screenWidth/Height` and the TextureView
     * both shrink to the content area, so the phone lays its UI out for that area from the start.
     */
    /** 打开共享设置页（只显示设置，不在背后起 CarPlay）。 */
    private fun openSettings() {
        val intent = Intent(this, com.hpplay.CarPlayHostActivity::class.java)
            .putExtra(com.hpplay.EXTRA_SETTINGS_ONLY, true)
            // 必须把页签也带过去：设置页默认按「上次选择的协议 / 默认协议」拼装分类，
            // 不带这个 extra 就会落在 CarPlay 标签下，CarLink 专属分组（连接方式/频段/
            // 投屏界面按钮）根本不渲染 —— 表现为「设置里看不到这个选项」。
            .putExtra(com.hpplay.EXTRA_SETTINGS_PROTOCOL, com.hpplay.Protocol.CARLINK.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(intent) }
            .onFailure { Log.w(tag, "open settings failed: ${it.message}") }
    }

    /** 三指下滑打开设置（与 CarPlay / CarLife 宿主一致）。 */
    private fun attachThreeFingerSettingsGesture(root: FrameLayout) {
        var tracking = false
        var startY = 0f
        root.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_POINTER_DOWN -> {
                    if (event.pointerCount == 3) {
                        tracking = true
                        startY = centroidY(event)
                    }
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (tracking && event.pointerCount == 3 &&
                        centroidY(event) - startY > dp(60)
                    ) {
                        tracking = false
                        openSettings()
                    }
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> tracking = false
            }
            false
        }
    }

    private fun centroidY(event: android.view.MotionEvent): Float {
        var total = 0f
        for (index in 0 until event.pointerCount) total += event.getY(index)
        return total / event.pointerCount.coerceAtLeast(1)
    }

    private var discoveryResponder: com.hpplay.carlink.net.CarlinkDiscoveryResponder? = null
    private var discoveryProbeCount = 0
    private var bluetoothStateReceiver: android.content.BroadcastReceiver? = null
    /** 上一次因蓝牙重新打开而重建配网的时间（单调毫秒），用于吞掉重复的状态广播。 */
    private var lastBluetoothOnRestartAt = 0L
    private var rootViewRef: FrameLayout? = null
    private var videoViewRef: TextureView? = null
    private var pillViewRef: View? = null

    /**
     * 构造协商配置。
     *
     * 对齐 MiAuto / ICCOA 官方 demo 的口径，逐条：
     *  1. carBrMac 是车机身份，**必须 6 字节**，且不能用 02:00:00:00:00:00 这类占位值；
     *  2. workModes 只声明我们真能做的普通投屏（0x1），AuthResponse 也回同一个值；
     *  3. 画布（screenWidth/Height）与编码目标（videoDisplayWidth/Height）必须是**同一块实测区域**，
     *     以前画面写死 1280x720 而画布是实测值，手机按 1280x720 编，1920x720 车机上就被拉伸；
     *  4. realDpi 必须给，手机用它算 DPI 缩放；
     *  5. 低延迟解码模式声明 false：我们并没有实现低延迟切片解码，声明 true 只会让手机发
     *     我们解不动的码流（黑屏有声）。
     */
    private fun buildCarConfig(area: com.hpplay.rail.ContentArea): CarlinkControl.CarConfig {
        val dm = resources.displayMetrics
        val dpi = dm.densityDpi.takeIf { it > 0 } ?: 240
        val fps = runCatching {
            @Suppress("DEPRECATION")
            val hz = windowManager.defaultDisplay.refreshRate
            hz.takeIf { it > 0f }?.toInt()?.coerceIn(15, 60)
        }.getOrNull() ?: 30
        val carBrMac = runCatching {
            com.hpplay.carlink.ble.CarlinkBleServer.carIdBytesFor(this)
        }.getOrDefault(ByteArray(0))
        val c = CarlinkControl.CarConfig(
            screenWidth = area.width,
            screenHeight = area.height,
            dpi = dpi,
            realDpi = dpi,
            videoWidth = area.width,
            videoHeight = area.height,
            fps = fps,
            supportLowLatency = false,
            supportHevc = true,
            workModes = CarlinkControl.WORK_MODE_NORMAL_CAST,
            carBrMac = carBrMac,
        )
        com.hpplay.carlink.auth.CarlinkAuth.applyCanvas(c)
        com.hpplay.SessionLogger.log(
            "carlink",
            "canvas: " + c.screenWidth + "x" + c.screenHeight + " dpi=" + dpi +
                " fps=" + fps + " carBrMac=" + carBrMac.joinToString("") { "%02x".format(it) } +
                " workModes=" + c.workModes + " screenInfo=" +
                com.hpplay.carlink.auth.CarlinkAuth.screenInfo,
        )
        return c
    }

    private fun applyStatusRail(root: FrameLayout, video: TextureView, pill: View): com.hpplay.rail.ContentArea {
        rootViewRef = root
        videoViewRef = video
        pillViewRef = pill
        val edge = com.hpplay.rail.StatusRailSettings.loadEdge(this)
        val dm = resources.displayMetrics
        // 视频 / 状态条都按窗口真实尺寸排版（不含系统栏），并且状态条是全幅贴边的：
        // 不再像旧版那样左右各留 4.2% inset，否则底部停靠时位置看起来是错的。
        val panelW = root.width.takeIf { it > 0 } ?: dm.widthPixels
        val panelH = root.height.takeIf { it > 0 } ?: dm.heightPixels
        val slim = false
        val spec = com.hpplay.rail.StatusRailSettings.spec(dm.density, panelW, panelH, edge, slim)
        val area = spec.contentArea(panelW, panelH)
        // 画布必须跟着状态条走：停靠边/开关一变，可用区域就变，协商尺寸必须同步，
        // 否则手机按旧尺寸编码 → 拉伸 + 触控偏移（MiAuto 文档里最典型的一条坑）。
        runCatching { controller?.updateConfig(buildCarConfig(area)) }
            .onFailure { Log.w(tag, "canvas sync failed", it) }
        // onResume 每次都会调用本方法：先把上一根状态条移除，否则会一层层叠加，
        // 表现为 CarLink 底部出现和 CarPlay/CarLife 不一样的"空条/错位条"。
        statusRailView?.let { previous -> (previous.parent as? ViewGroup)?.removeView(previous) }
        statusRailView = null
        if (!spec.enabled) return area

        video.layoutParams = FrameLayout.LayoutParams(area.width, area.height, Gravity.TOP or Gravity.START).apply {
            leftMargin = area.left
            topMargin = area.top
        }

        val vertical = !com.hpplay.rail.StatusRailSettings.isHorizontal(edge)
        val railWidth = if (vertical) panelW - area.width else panelW
        val railHeight = if (vertical) panelH else panelH - area.height
        val params = FrameLayout.LayoutParams(railWidth, railHeight, Gravity.TOP or Gravity.START).apply {
            leftMargin = if (edge == com.hpplay.rail.StatusRailEdge.RIGHT) area.right else 0
            topMargin = if (edge == com.hpplay.rail.StatusRailEdge.BOTTOM) area.bottom else 0
        }
        val railScale = (dm.widthPixels / 1920f).coerceIn(0.75f, 1.25f)
        val rail = com.hpplay.rail.StatusRailView(this, palette, edge, railScale, slim)
        // 刚创建时 LingFans 数据还没回来，状态条会先画成"只有图标+文字"的占位样式，
        // 和 CarPlay 已经加载好的样子不一致；先隐藏，等第一轮数据回来再显示。
        rail.visibility = View.INVISIBLE
        rail.onDataReady = { runCatching { rail.visibility = View.VISIBLE } }
        // 兜底：LingFans 数据迟迟不来时也要显示（只是数值为 —）。
        rail.postDelayed({ runCatching { rail.visibility = View.VISIBLE } }, 8_000L)
        root.addView(rail, params)
        statusRailView = rail
        // 关键：必须启动数据轮询，否则状态条永远只有图标+文字、没有数值——
        // 这正是 CarLink 的 dock 和 CarPlay/CarLife 看起来不一样的根因。
        rail.start()
        // The protocol pill is anchored to the window; move it clear of the strip.
        val extraTop = if (edge == com.hpplay.rail.StatusRailEdge.TOP) dm.heightPixels - area.height else 0
        val extraRight = if (edge == com.hpplay.rail.StatusRailEdge.RIGHT) dm.widthPixels - area.width else 0
        pill.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END,
        ).apply {
            topMargin = dp(14) + extraTop
            marginEnd = dp(16) + extraRight
        }
        return area
    }

    override fun onResume() {
        super.onResume()
        // 用户在「投屏界面按钮」设置里改了显隐/位置，回到投屏页立即生效。
        applyOverlayPrefs()
        notifyDayNight()
        rootViewRef?.let { r ->
            videoViewRef?.let { v ->
                pillViewRef?.let { p -> applyStatusRail(r, v, p) }
            }
        }
        statusRailView?.start()
        // 从系统 WiFi 设置返回后，车机可能刚连上/断开 WiFi——只刷新局域网 IP / SSID / 密码，
        // 不强行改承载模式（默认热点；用户手动切到局域网则保持）。
        refreshLanNetwork()
        showConnectionInfo()
        // 设置里改了 CarLink 连接方式：回到本页时直接生效（热点→自己开热点；局域网→自动开 Wi-Fi）。
        val desired = if (com.hpplay.AirPlayPersistence.loadCarlinkConnectionMode(this) == "lan") {
            MODE_LAN
        } else {
            MODE_AP
        }
        if (desired != connectionMode) applyConnectionMode(desired)
    }

    override fun onPause() {
        statusRailView?.stop()
        // 菜单不能挂在后台：回到本页重新点球展开即可。
        hideOverlayMenu()
        super.onPause()
    }

    /**
     * 起 BLE GATT Server + 广播。BLE 不依赖 WiFi，不会影响车机当前网络，可安全自动启动。
     * 手机据此发现车机并写入 ClientInfo。热点在收到手机 ClientInfo 后自动开启（见 [ensureHotspotAndPush]）。
     */
    private fun startBleProvisioning() {
        // 已经在配网中就不要重建：旧实例被 stop 掉会连带把广播身份块里的序列号翻一轮，
        // 手机端就再弹一次连接提示。蓝牙状态广播重复投递时尤其明显。
        if (bleServer != null) {
            Log.i(tag, "BLE provisioning already running; skip duplicate start")
            return
        }
        val ble = CarlinkBleServer(this, object : CarlinkBleServer.Listener {
            override fun onPhoneConnected(name: String?) {
                Log.i(tag, "BLE phone connected: $name")
            }

            override fun onClientInfo(info: ClientInfo) {
                Log.i(
                    tag,
                    "BLE ClientInfo: id=${info.id} name=${info.name} type=${info.type} " +
                        "pinCodeOrAuthentication=${info.pinCodeOrAuthentication}",
                )
                // 手机侧声明的频段/信道/机型决定它去扫哪个热点：记进会话日志，
                // 以后「未识别到热点」就能直接比对，是车机下发错了还是手机扫错了。
                appendLog(
                    "ClientInfo <- phone: id='${info.id}' name='${info.name}' model='${info.model}' " +
                        "type=${info.type} band=${info.band} channel=${info.channel} mac='${info.mac}' " +
                        "manufactures='${info.manufactures ?: ""}'",
                )
                // 手机经 BLE 下发自己的配对码：把它显示到屏幕，并作为 AUTH 口令候选之一
                //（见 authPinCandidates）。车机本地生成的那份仍然保留为另一个候选。
                val code = info.pinCodeOrAuthentication?.trim()
                if (!code.isNullOrEmpty() && code != pairingCode) {
                    Log.w(tag, "PIN from phone ($code) differs from screen code ($pairingCode)")
                    pairingCode = code
                    runOnUiThread { showConnectionInfo() }
                    Log.i(tag, "pairing code from phone: $code")
                }
                // 对齐蒲公英流程：手机写入 ClientInfo 后 → 回发 ServerInfo（SSID/密码/车机IP）。
                ensureHotspotAndPush()
            }

            override fun onAdvertisingStarted() {
                Log.i(tag, "BLE advertising started")
                // 广播真的起来了才把状态条改成"就绪"，否则界面会假装准备好了。
                runOnUiThread {
                    val lan = lanIp
                    statusPill?.text = if (connectionMode == MODE_LAN && lan != null) {
                        getString(R.string.carlink_lan_ready, lan)
                    } else {
                        getString(R.string.carlink_ble_ready)
                    }
                }
            }
        })
        bleServer = ble
        val started = runCatching { ble.start() }.getOrDefault(false)
        if (!started) {
            statusPill?.text = getString(R.string.carlink_ble_failed)
            appendLog("BLE provisioning failed to start: permission / bluetooth off / adapter")
            return
        }
        val lan = lanIp
        statusPill?.text = if (connectionMode == MODE_LAN && lan != null) {
            getString(R.string.carlink_lan_ready, lan)
        } else {
            getString(R.string.carlink_ble_ready)
        }
        // start() 只代表 GATT server 起来了，广播是异步的（还要先解析 carId）。延迟复核一次真实
        // 广播状态：没广播起来就明确报错并重试一次——否则界面显示"就绪"、手机却完全搜不到车机，
        // 现场看不出任何线索（这正是"CarLink 连不上"最难查的一种形态）。
        bleRetryHandler.postDelayed({
            if (!runCatching { ble.isAdvertising }.getOrDefault(false)) {
                val reason = runCatching { ble.lastAdvertisingError }.getOrNull() ?: "did not start"
                appendLog("BLE advertising not running: $reason; retrying once")
                runCatching { ble.restartAdvertising() }
                bleRetryHandler.postDelayed({
                    if (!runCatching { ble.isAdvertising }.getOrDefault(false)) {
                        statusPill?.text = getString(R.string.carlink_ble_failed)
                        appendLog(
                            "BLE advertising still down: " +
                                (runCatching { ble.lastAdvertisingError }.getOrNull() ?: "unknown"),
                        )
                    }
                }, 3_000L)
            }
        }, 2_500L)
    }

    private val bleRetryHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * 保证热点已开并把 ServerInfo 下发（幂等）。手机写入 ClientInfo 时触发：
     *   - 热点已就绪 → 直接回发 ServerInfo；
     *   - 未就绪 → 工作线程开热点（LocalOnlyHotspot），成功后回发。
     * 用 [hotspotStarting] 防止并发重复开启。
     */
    @Synchronized
    private fun ensureHotspotAndPush() {
        // 局域网直连模式：车机沿用已连接的 WiFi，不开热点；把车机当前 WiFi 的真实 SSID/密码 +
        // 车机在该局域网的 IP 一并下发给手机（手机据此确认「就是连这个网、车机 IP 是这个」）。
        if (connectionMode == MODE_LAN) {
            if (lanIp == null) refreshLanNetwork()
            val ip = lanIp
            if (ip != null) {
                bleServer?.let { pushServerInfo(it, buildLanInfo()) }
                runOnUiThread { statusPill?.text = getString(R.string.carlink_lan_ready, ip) }
            } else {
                runOnUiThread { statusPill?.text = getString(R.string.carlink_hotspot_failed) }
                appendLog("LAN mode: no Wi-Fi IP available on head unit")
            }
            return
        }
        val existing = hotspotInfo
        if (existing != null) {
            bleServer?.let { pushServerInfo(it, existing) }
            return
        }
        if (hotspotStarting) return
        startHotspotAsync(force24Ghz = false)
    }

    /**
     * 真正开热点并下发 ServerInfo。
     * [force24Ghz]=true 用于 5 GHz 热点没人 JOIN 时的自动回退：忽略用户频段设置，直接走 2.4 GHz。
     */
    private fun startHotspotAsync(force24Ghz: Boolean) {
        hotspotStarting = true
        runOnUiThread {
            statusPill?.text = getString(R.string.carlink_provisioning)
        }
        Thread({
            // 单射频车机（MT8666 等）断 STA 后射频未必立刻空出来，第一次开热点可能仍报
            // 「STA+AP 冲突」。这里最多试两次：失败后重新断一次 STA 再开，避免用户看到
            // 一次偶发失败就被判定「热点不能用」。
            var info: CarlinkHotspot.Info? = null
            for (attempt in 1..2) {
                val h = CarlinkHotspot(this).also { hotspot = it }
                info = h.startBlocking(CarlinkHotspot.DEFAULT_TIMEOUT_MILLIS, releaseSta = true, force24Ghz = force24Ghz)
                if (info != null) break
                appendLog("CarLink hotspot attempt $attempt failed")
                runCatching { h.stop() }
                if (attempt == 1) runCatching { Thread.sleep(2_000L) }
            }
            hotspotInfo = info
            hotspotStarting = false
            // 用不可变快照：局部 var 在线程里被赋值后，闭包里不能做智能转换。
            val up = info
            runOnUiThread {
                if (up == null) {
                    statusPill?.text = getString(R.string.carlink_hotspot_failed)
                    appendLog("CarLink hotspot failed to start after 2 attempts")
                    return@runOnUiThread
                }
                statusPill?.text = getString(R.string.carlink_hotspot_ready, up.ssid)
                appendLog(
                    "CarLink hotspot up: ssid='${up.ssid}' ip=${up.ipAddress} " +
                        "mac=${up.mac} freq=${up.freqMhz} channel=${up.channel} " +
                        "band=${if (up.freqMhz >= 4900) 1 else 0}",
                )
                bleServer?.let { pushServerInfo(it, up) }
                startDiscoveryResponder(up)
                watchApJoin(up)
            }
        }, "carlink-hotspot").start()
    }

    /**
     * 手机是否真的接进了车机热点：读 /proc/net/arp 里热点网段的条目。
     * 手机 JOIN 成功后才会留下 ARP 记录；没有记录就说明卡在手机侧 Wi-Fi 入网
     *（「连接失败，请尝试重启手机 wlan」正是这个阶段）。
     */
    private fun hasApClient(apIp: String): Boolean = runCatching {
        val prefix = apIp.substringBeforeLast('.', "192.168.43")
        java.io.File("/proc/net/arp").readLines().drop(1).any { line ->
            val cols = line.trim().split(Regex("\\s+"))
            cols.size >= 4 &&
                cols[3] != "00:00:00:00:00:00" &&
                cols[0].startsWith("$prefix.") &&
                cols[0] != apIp
        }
    }.getOrDefault(false)

    @Volatile private var joinWatchSeq = 0

    /**
     * 热点起来后盯 20 秒：手机一直没 JOIN 进来时——
     *   - 5 GHz 热点：自动回退 2.4 GHz 重开一次并重发 ServerInfo（ICCOA 手机大量只认 2.4 GHz）；
     *   - 2.4 GHz 热点：落一条可直接比对的现场日志（手机拿到的 ssid/psk 长度/信道）。
     */
    private fun watchApJoin(info: CarlinkHotspot.Info) {
        joinWatchSeq += 1
        val seq = joinWatchSeq
        Thread({
            var joined = false
            for (i in 0 until 40) {
                if (seq != joinWatchSeq) return@Thread
                if (hasApClient(info.ipAddress)) {
                    joined = true
                    break
                }
                runCatching { Thread.sleep(500L) }
            }
            if (joined) {
                appendLog("AP client joined the head-unit hotspot (ap=${info.ipAddress})")
                return@Thread
            }
            if (info.freqMhz >= 4900) {
                appendLog(
                    "No phone joined the 5 GHz AP in 20s; fallback to 2.4 GHz " +
                        "(ssid='${info.ssid}' freq=${info.freqMhz} channel=${info.channel})",
                )
                hotspotInfo = null
                runCatching { hotspot?.stop() }
                hotspotStarting = false
                startHotspotAsync(force24Ghz = true)
            } else {
                appendLog(
                    "No phone joined the 2.4 GHz AP in 20s: phone Wi-Fi join failed " +
                        "(ssid='${info.ssid}' pskLen=${info.passphrase.length} " +
                        "channel=${info.channel} band=" + (if (info.freqMhz >= 4900) 1 else 0) + ")",
                )
            }
        }, "carlink-join-watch").start()
    }

    /**
     * 刷新车机当前已连接 WiFi 的局域网信息：IP / SSID / 密码 / 频率 / BSSID。
     * 只读，不改动任何网络。密码从系统的 WifiConfiguration 读取（读不到则留空）。
     */
    @Suppress("DEPRECATION")
    private fun refreshLanNetwork() {
        try {
            val wifi = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
                ?: run { lanIp = null; lanSsid = null; return }
            val info = wifi.connectionInfo
            val ipInt = info?.ipAddress ?: 0
            lanIp = if (ipInt == 0 || ipInt == -1) null else String.format(
                java.util.Locale.US, "%d.%d.%d.%d",
                ipInt and 0xff, (ipInt shr 8) and 0xff, (ipInt shr 16) and 0xff, (ipInt shr 24) and 0xff,
            )
            lanSsid = info?.ssid?.trim('"')?.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }
            lanFreqMhz = info?.frequency ?: 0
            lanBssid = info?.bssid

            // 密码：Android 普通 App 读 preSharedKey 会被系统打码成 "*"（实测手机收到 psk="*" → 重连失败掉线）。
            // 优先级：① 用户手动输入并记住的值；② root 读系统真实值；③ App 可见值（仅当不是打码值 "*"）。
            val manual = runCatching {
                getSharedPreferences("carlink_lan", MODE_PRIVATE).getString("psk_$lanSsid", null)
            }.getOrNull()
            val visible = runCatching {
                @Suppress("DEPRECATION")
                wifi.configuredNetworks?.firstOrNull { it.SSID?.trim('"') == lanSsid }?.preSharedKey?.trim('"')
            }.getOrNull()
            val real = (manual ?: readPskViaRoot(lanSsid) ?: visible)
                ?.takeIf { it.isNotEmpty() && it != "*" }
            if (real != null) {
                lanPsk = real
            } else {
                // 没有真值：保留已有手输值，绝不把打码值 "*" 当作密码下发。
                if (lanPsk == "*" || lanPsk.isNullOrEmpty()) lanPsk = null
                Log.w(tag, "LAN psk not available (masked='$visible'); user must enter WiFi password")
            }
        } catch (t: Throwable) {
            Log.w(tag, "refreshLanNetwork failed", t)
            lanIp = null; lanSsid = null
        }
    }

    /**
     * 尝试用 root 从系统 WiFi 配置里读出该 SSID 的真实密码（userdebug/root 车机可用；无 root 返回 null）。
     * 仅调试/自用构建依赖此路径，普通用户走手动输入。
     */
    private fun readPskViaRoot(ssid: String?): String? {
        if (ssid.isNullOrEmpty()) return null
        return runCatching {
            val p = ProcessBuilder("/system/xbin/su", "0", "cat", "/data/misc/wifi/WifiConfigStore.xml")
                .redirectErrorStream(true).start()
            val xml = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor()
            // 在该 SSID 的 <Network> 块里找 PreSharedKey。
            val blocks = xml.split("<Network>")
            for (b in blocks) {
                if (!b.contains("&quot;$ssid&quot;")) continue
                val m = Regex("<string name=\"PreSharedKey\">&quot;(.*?)&quot;</string>").find(b)
                val v = m?.groupValues?.getOrNull(1)
                if (!v.isNullOrEmpty() && v != "*") return@runCatching v
            }
            null
        }.getOrNull()
    }


    /** 局域网直连模式下回发给手机的 ServerInfo：ssid/psk 留空（手机已在同一 WiFi），ipAddress=车机局域网 IP。 */
    /**
     * 局域网直连模式下回发给手机的 ServerInfo：使用车机当前 WiFi 的真实 SSID/密码/频率/BSSID，
     * ipAddress=车机在该局域网的 IP。手机据此确认「就连这个网、车机 IP 是这个」后去连 57209。
     */
    private fun buildLanInfo(): CarlinkHotspot.Info = CarlinkHotspot.Info(
        ssid = lanSsid ?: "",
        passphrase = lanPsk ?: "",
        ipAddress = lanIp ?: "",
        mac = lanBssid ?: "",
        freqMhz = lanFreqMhz,
        channel = 0,
    )

    /** 在「热点」与「局域网直连」之间切换（仅当车机连着 WiFi 时才能切到局域网）。 */
    private fun toggleMode() {
        applyConnectionMode(if (connectionMode == MODE_AP) MODE_LAN else MODE_AP)
    }

    /**
     * 应用一种承载方式：热点模式由 Hplay 自己拉起热点；局域网模式先自动打开车机 Wi-Fi，
     * 再等它关联上现有网络（用户不用再去系统设置里手动开 Wi-Fi）。
     */
    private fun applyConnectionMode(mode: Int) {
        connectionMode = mode
        com.hpplay.AirPlayPersistence.saveCarlinkConnectionMode(
            this,
            if (mode == MODE_LAN) "lan" else "ap",
        )
        runCatching { hotspot?.stop() }
        hotspot = null
        hotspotInfo = null
        if (mode == MODE_LAN) {
            ensureWifiAndRefresh()
        } else {
            ensureHotspotAndPush()
        }
        showConnectionInfo()
    }

    /** 局域网模式：自动开 Wi-Fi，并轮询等待拿到局域网 IP。 */
    private fun ensureWifiAndRefresh() {
        Thread({
            val enabled = com.hpplay.network.WifiPowerHelper.ensureWifiEnabled(this)
            Log.i(tag, "LAN mode: ensure Wi-Fi enabled=$enabled")
            repeat(LAN_WIFI_RETRIES) { attempt ->
                runCatching { Thread.sleep(LAN_WIFI_RETRY_MILLIS) }
                refreshLanNetwork()
                val ip = lanIp
                if (ip != null) {
                    runOnUiThread {
                        showConnectionInfo()
                        statusPill?.text = getString(R.string.carlink_lan_ready, ip)
                    }
                    return@Thread
                }
                if (attempt == LAN_WIFI_RETRIES - 1) {
                    runOnUiThread {
                        statusPill?.text = getString(R.string.carlink_lan_waiting_wifi)
                        showConnectionInfo()
                    }
                }
            }
        }, "carlink-lan-wifi").start()
    }

    /**
     * 刷新等待卡片：始终显示 6 位「手机配对码」；局域网模式额外显示车机 IP；并给出承载模式切换入口。
     */
    private fun updateSwitchProtocolVisibility() {
        switchProtocolButton?.visibility =
            if (videoReady) View.GONE else View.VISIBLE
        applyOverlayPrefs()
    }

    // applyOverlayPrefs 的坐标基准：存的是「基准分辨率」下的像素，落到当前窗口要按比例换算。
    // 车上常见组合是手机 1920x1080 / 车机 1280x720，直接拿像素落位会偏出屏幕。
    private var overlayBasisW = 0
    private var overlayBasisH = 0
    private var overlayPanelW = 0
    private var overlayPanelH = 0

    private fun scaledX(x: Int): Int =
        if (x < 0 || overlayBasisW <= 0) x
        else (x.toFloat() * overlayPanelW / overlayBasisW).roundToInt()

    private fun scaledY(y: Int): Int =
        if (y < 0 || overlayBasisH <= 0) y
        else (y.toFloat() * overlayPanelH / overlayBasisH).roundToInt()

    /** [scaledX]/[scaledY] 的逆运算：把当前窗口像素换算回「基准分辨率」像素再落盘。 */
    private fun unscaledX(x: Int): Int =
        if (overlayBasisW <= 0 || overlayPanelW <= 0) x
        else (x.toFloat() * overlayBasisW / overlayPanelW).roundToInt()

    private fun unscaledY(y: Int): Int =
        if (overlayBasisH <= 0 || overlayPanelH <= 0) y
        else (y.toFloat() * overlayBasisH / overlayPanelH).roundToInt()

    /** 球在屏幕内（左上角 0..面板-球径），拖到边缘也不会被拖出画面。 */
    private fun clampX(x: Int): Int =
        x.coerceIn(0, (overlayPanelW - overlayBallSizePx).coerceAtLeast(0))

    private fun clampY(y: Int): Int =
        y.coerceIn(0, (overlayPanelH - overlayBallSizePx).coerceAtLeast(0))

    private fun defaultBallX(size: Int): Int =
        (overlayPanelW - dp(16) - size).coerceAtLeast(0)

    private fun defaultBallY(size: Int): Int =
        ((overlayPanelH - size) / 2).coerceAtLeast(0)

    /**
     * 应用「投屏悬浮球」设置：显示与否、球径、位置（基准分辨率像素 → 当前窗口像素）。
     *
     * 球只在连接成功后出现；没连上时设置入口是等待页的齿轮（连上后它自动让位给球）。
     * 每次回到本页（onResume）都会重算，用户在设置里改完不必重启投屏。
     */
    private fun applyOverlayPrefs() {
        val overlay = com.hpplay.CarlinkOverlayPrefs.load(this)
        overlayPanelW = rootViewRef?.width?.takeIf { it > 0 }
            ?: resources.displayMetrics.widthPixels
        overlayPanelH = rootViewRef?.height?.takeIf { it > 0 }
            ?: resources.displayMetrics.heightPixels
        val basis = overlay.basis(overlayPanelW, overlayPanelH)
        overlayBasisW = basis.first
        overlayBasisH = basis.second

        // 等待页齿轮：连上后隐藏（此时由悬浮球提供「设置」）。
        settingsGearButton?.visibility = if (videoReady) View.GONE else View.VISIBLE

        val ball = overlayBallView ?: return
        val size = dp(overlay.sanitizedSizeDp())
        if (size != overlayBallSizePx) {
            // 用户在设置里改了球径：球和球内文字一起放大/缩小。
            overlayBallSizePx = size
            (ball.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.width = size
                lp.height = size
                ball.layoutParams = lp
            }
            ((ball as? FrameLayout)?.getChildAt(0) as? TextView)?.textSize =
                (overlay.sanitizedSizeDp() / 3).toFloat()
        }
        val lp = ball.layoutParams as? FrameLayout.LayoutParams
        if (lp != null) {
            lp.gravity = Gravity.TOP or Gravity.START
            lp.leftMargin = clampX(
                if (overlay.ballX >= 0) scaledX(overlay.ballX) else defaultBallX(size),
            )
            lp.topMargin = clampY(
                if (overlay.ballY >= 0) scaledY(overlay.ballY) else defaultBallY(size),
            )
            ball.layoutParams = lp
        }
        val visible = videoReady && overlay.showBall && overlay.menuHasAnyItem
        ball.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) hideOverlayMenu()
    }

    /** 收菜单（连同自动收起计时一起取消）。 */
    private fun hideOverlayMenu() {
        overlayHandler.removeCallbacks(hideOverlayMenuRunnable)
        overlayMenuView?.visibility = View.GONE
    }

    private fun toggleOverlayMenu() {
        val menu = overlayMenuView ?: return
        if (menu.visibility == View.VISIBLE) hideOverlayMenu() else showOverlayMenu()
    }

    /**
     * 展开「退出 / 切换 / 设置」。按用户开关逐项组装，落位在球旁边：
     * 左边放不下就翻到右边，竖直方向夹在屏幕内。
     *
     * 三项都必须是"真能用"的入口，不只是画上去：
     *  - 退出：拆掉 WFD sink + 认证连接，回协议选择页（[exitProjection]）；
     *  - 切换：拆掉同一条链路，但**保留广播**，回协议选择页换协议（[switchProtocol]）；
     *  - 设置：带 CARLINK 页签打开共享设置页（[openSettings]）。
     */
    private fun showOverlayMenu() {
        val menu = overlayMenuView ?: return
        val ball = overlayBallView ?: return
        val overlay = com.hpplay.CarlinkOverlayPrefs.load(this)
        menu.removeAllViews()
        val rowHeight = dp(OVERLAY_MENU_ROW_HEIGHT_DP)
        fun addRow(label: String, action: () -> Unit) {
            menu.addView(
                overlayMenuRow(label, action),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, rowHeight),
            )
        }
        if (overlay.showExit) addRow(getString(R.string.cast_exit_link)) { exitProjection() }
        if (overlay.showSwitch) addRow(getString(R.string.cast_menu_switch)) { switchProtocol() }
        if (overlay.showSettings) addRow(getString(R.string.settings_open)) { openSettings() }
        if (menu.childCount == 0) return

        val ballLp = ball.layoutParams as? FrameLayout.LayoutParams ?: return
        val menuW = dp(OVERLAY_MENU_WIDTH_DP)
        val menuH = menu.childCount * rowHeight + dp(12)
        val gap = dp(10)
        var left = ballLp.leftMargin - menuW - gap
        if (left < 0) left = ballLp.leftMargin + overlayBallSizePx + gap
        left = left.coerceIn(0, (overlayPanelW - menuW).coerceAtLeast(0))
        val top = ballLp.topMargin.coerceIn(0, (overlayPanelH - menuH).coerceAtLeast(0))
        menu.layoutParams = FrameLayout.LayoutParams(
            menuW,
            menuH,
            Gravity.TOP or Gravity.START,
        ).apply {
            leftMargin = left
            topMargin = top
        }
        menu.visibility = View.VISIBLE
        menu.bringToFront()
        overlayHandler.removeCallbacks(hideOverlayMenuRunnable)
        overlayHandler.postDelayed(hideOverlayMenuRunnable, OVERLAY_MENU_AUTO_HIDE_MILLIS)
    }

    private fun overlayMenuRow(label: String, action: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextColor(palette.text)
            textSize = 14f
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                hideOverlayMenu()
                com.hpplay.SessionLogger.log("carlink", "overlay menu: $label")
                action()
            }
        }

    /**
     * 球的触摸：拖动改位置、轻点展开菜单、长按直接进设置。
     *
     * 拖动期间只改 layoutParams，松手才落盘（每帧写 SharedPreferences 会卡）。
     * 落盘写的是**基准分辨率**像素，所以换了车机分辨率后球还落在同一相对位置。
     */
    private fun attachBallTouch(ball: View) {
        val slop = dp(8)
        var downRawX = 0f
        var downRawY = 0f
        var startLeft = 0
        var startTop = 0
        var dragging = false
        ball.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    val lp = v.layoutParams as? FrameLayout.LayoutParams
                    startLeft = lp?.leftMargin ?: 0
                    startTop = lp?.topMargin ?: 0
                    dragging = false
                    v.alpha = 1f
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).roundToInt()
                    val dy = (event.rawY - downRawY).roundToInt()
                    if (!dragging && kotlin.math.abs(dx) + kotlin.math.abs(dy) > slop) {
                        dragging = true
                        // 一开始拖就把菜单收起，免得菜单跟着球乱跑。
                        hideOverlayMenu()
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
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    val lp = v.layoutParams as? FrameLayout.LayoutParams
                    if (dragging) {
                        if (event.actionMasked == android.view.MotionEvent.ACTION_UP && lp != null) {
                            val bx = unscaledX(lp.leftMargin)
                            val by = unscaledY(lp.topMargin)
                            com.hpplay.CarlinkOverlayPrefs.saveBallPosition(this, bx, by)
                            com.hpplay.SessionLogger.log(
                                "carlink",
                                "overlay ball moved to ($bx,$by) basis ${overlayBasisW}x${overlayBasisH}",
                            )
                        }
                    } else if (event.actionMasked == android.view.MotionEvent.ACTION_UP) {
                        val held = event.eventTime - event.downTime
                        if (held >= android.view.ViewConfiguration.getLongPressTimeout()) {
                            com.hpplay.SessionLogger.log(
                                "carlink",
                                "overlay ball long-press -> overlay settings",
                            )
                            hideOverlayMenu()
                            startActivity(
                                Intent(
                                    this@CarlinkHostActivity,
                                    CarlinkOverlaySettingsActivity::class.java,
                                ),
                            )
                        } else {
                            toggleOverlayMenu()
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

    /**
     * 切换协议：拆掉当前 CarLink 会话，回到协议选择页换一个协议（CarPlay / CarLife / CarLink）。
     *
     * 与「退出」的差别只在措辞和落点：两者都必须先把端口/热点/会话清干净，否则选完新协议后
     * 旧协议还占着 AUTH/CONTROL 端口和热点，新协议起不来——这正是"切换后连不上"的常见原因。
     */
    private fun switchProtocol() {
        com.hpplay.SessionLogger.log("carlink", "overlay menu: switch protocol")
        hideOverlayMenu()
        runCatching { controller?.stop() }
        controller = null
        videoReady = false
        // 广播留着：用户可能只是想从 CarLink 换到 CarPlay 再换回来，别让车机从"可发现"里消失。
        runCatching { hotspot?.stop() }
        hotspot = null
        discoveryResponder?.stop()
        discoveryResponder = null
        startActivity(
            Intent(this, ProtocolPickerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        )
        finish()
    }

    /**
     * 回车机主页面（桌面）：投屏链路不断，只是把投屏页退到后台，让 Launcher 浮上来。
     * 菜单里已不再默认提供这一项，保留方法给手势/后续入口复用。
     */
    private fun backToHomeScreen() {
        com.hpplay.SessionLogger.log("carlink", "overlay menu: back to home screen")
        hideOverlayMenu()
        runCatching {
            startActivity(
                Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { Log.w(tag, "back to home failed: ${it.message}") }
        moveTaskToBack(true)
    }

    /**
     * 把当前明暗通知给手机（CONTROL 通道 15 / notify_switch_day_or_night）。
     *
     * 参考 APP 把这条称为 `HU_SEND_CARLINK_SWITCH_DAY_NIGHT_INFO`：**车机判定**，手机照着重绘。
     * 之前本宿主从不发这条，所以手机端一直停在自己的默认主题上，车机切深色/进隧道毫无反应。
     */
    private fun notifyDayNight(force: Boolean = false) {
        val night = (resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val day = !night
        if (!force && lastDayNightNotify == day) return
        val sent = controller?.sendDayNight(day) ?: false
        if (sent) {
            lastDayNightNotify = day
            com.hpplay.SessionLogger.log("carlink", "notify day/night ${if (day) "DAY" else "NIGHT"}")
        }
    }

    /** 系统深色/浅色切换（宿主已声明 uiMode configChanges，不会重建页面）。 */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val night = (newConfig.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        palette = SettingsPalette.of(night)
        notifyDayNight()
    }

    /**
     * 断开当前投屏并回到协议选择页。
     *
     * 用户在连接成功后从左上角的「退出」链接触发：把整条 CarLink 链路拆干净（WFD sink、
     * 认证连接），再跳到协议选择页让用户换协议或重新连接。
     */
    private fun exitProjection() {
        Log.i(tag, "exit projection requested from the top-left link")
        com.hpplay.SessionLogger.log("carlink", "exit projection requested")
        controller?.stop()
        controller = null
        videoReady = false
        startActivity(
            Intent(this, ProtocolPickerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
        finish()
    }

    /**
     * AUTH 握手可用的口令候选（按优先级排列）。
     *
     * 手机与车机必须用**同一个**密钥算 `authPkHmac`，但 ICCOA 各家实现的口径并不统一：
     *  - 有的把**手机自己生成的配对码**经 BLE `ClientInfo.pinCodeOrAuthentication` 写给车机；
     *  - 有的直接用**双方共享的 WiFi 密码**（车机热点的 PSK / 局域网的 WiFi 密码）。
     *
     * 车机无法预先知道手机选的是哪一个，与其猜死一个（猜错就永远握手失败），不如把已知的三种
     * 都交上去，由 [com.hpplay.carlink.conn.CarlinkConnection] 轮换尝试、命中即锁定。
     */
    private fun authPinCandidates(): List<String> {
        val out = LinkedHashSet<String>()
        pairingCode.takeIf { it.isNotBlank() }?.let { out.add(it.trim()) }
        initialPairingCode.takeIf { it.isNotBlank() }?.let { out.add(it.trim()) }
        authWifiSecret()?.takeIf { it.isNotBlank() }?.let { out.add(it.trim()) }
        return out.toList()
    }

    /**
     * 当前承载方式下与手机共享的 WiFi 密码：
     *  - 热点模式：车机自己开的热点的 PSK（手机用它连车机热点，ServerInfo.psk 就是它）；
     *  - 局域网直连：车机当前连接的 WiFi 密码（手机连同一个 WiFi）。
     */
    private fun authWifiSecret(): String? = when (connectionMode) {
        MODE_AP -> hotspotInfo?.passphrase
        MODE_LAN -> lanPsk
        else -> null
    }

    private fun showConnectionInfo() {
        // 6 位配对码由手机下发：手机没连上前显示占位提示，连上并下发后显示真实码。
        val code = pairingCode
        pairCodePanel?.visibility = View.VISIBLE
        pairCodeHint?.visibility = View.VISIBLE
        pairCodeValue?.text = if (code.isEmpty()) "------" else code

        // 局域网 IP（仅局域网直连模式且拿到 IP 时显示）。
        val ip = lanIp
        if (connectionMode == MODE_LAN && ip != null) {
            lanPanel?.visibility = View.VISIBLE
            lanHint?.visibility = View.VISIBLE
            lanIpValue?.text = ip
            // 密码框与当前值同步（避免自动读到真值后输入框仍为空）。
            val pskBox = lanPskInput
            if (pskBox != null && pskBox.text?.toString()?.trim() != (lanPsk ?: "")) {
                pskBox.setText(lanPsk ?: "")
            }
        } else {
            lanPanel?.visibility = View.GONE
            lanHint?.visibility = View.GONE
        }

        // 模式切换按钮。
        modeToggle?.text = getString(
            when {
                ip == null -> R.string.carlink_mode_ap_only
                connectionMode == MODE_LAN -> R.string.carlink_mode_to_ap
                else -> R.string.carlink_mode_to_lan
            },
        )
        updateSwitchProtocolVisibility()
    }

    private fun pushServerInfo(ble: CarlinkBleServer, info: CarlinkHotspot.Info) {
        val serverInfo = ServerInfo(
            name = ble.currentAdapterName() ?: getString(R.string.carlink_waiting_title),
            ssid = info.ssid,
            psk = info.passphrase,
            mac = info.mac,
            freq = info.freqMhz,
            type = TYPE_SOFT_AP,
            ipAddress = info.ipAddress,
            // 认证端口显式下发：vivo 端在拿到 ServerInfo 后会先 ping 车机，
            // 随后连接 port 字段；历史上这里固定 0，手机可能直接放弃建连。
            port = com.hpplay.carlink.proto.CarlinkPorts.AUTH,
            channel = info.channel,
            band = if (info.freqMhz >= 4900) 1 else 0,
        )
        runCatching { ble.updateServerInfo(serverInfo) }
        // 现场诊断用：手机报「未识别到热点」时，第一条要看的就是车机到底下发了什么
        // SSID/频段/信道/IP —— 手机按这里的值去扫热点，值错了就永远扫不到。
        appendLog(
            "ServerInfo -> phone: name='${serverInfo.name}' ssid='${serverInfo.ssid}' " +
                "pskLen=${serverInfo.psk.length} mac='${serverInfo.mac}' freq=${serverInfo.freq} " +
                "channel=${serverInfo.channel} band=${serverInfo.band} ip=${serverInfo.ipAddress} " +
                "port=${serverInfo.port} type=${serverInfo.type}",
        )
    }

    private fun appendLog(message: String) {
        Log.i(tag, message)
        // 同时落盘到 carlink 会话日志：现场"手机根本搜不到车机"时，用户可以直接从会话日志里
        // 看到广播状态/身份块取值，不必非要连 adb 抓 logcat（这类问题最缺的就是现场证据）。
        runCatching { com.hpplay.SessionLogger.log("carlink", message) }
    }

    private fun buildBootCard(): View {
        val mark = ImageView(this).apply {
            setImageResource(R.drawable.ic_brand_fruit)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = getString(R.string.brand_name)
        }
        val title = TextView(this).apply {
            text = getString(R.string.carlink_waiting_title)
            textSize = 32f
            setTextColor(palette.title)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(palette.accent)
            max = 100
        }
        val pill = TextView(this).apply {
            setTextColor(palette.secondary)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(999).toFloat()
                setColor(palette.surface)
                setStroke(dp(1), palette.cardBorder)
            }
            text = getString(R.string.carlink_status_waiting)
        }
        statusPill = pill

        fun caption(text: String) = TextView(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(palette.secondary)
            includeFontPadding = false
            letterSpacing = 0.08f
        }
        val pairCodeValueTv = TextView(this).apply {
            textSize = 40f
            setTextColor(palette.accent)
            typeface = Typeface.MONOSPACE
            includeFontPadding = false
            letterSpacing = 0.32f
        }
        pairCodeValue = pairCodeValueTv
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            setPadding(dp(30), dp(18), dp(30), dp(18))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(palette.surface)
                setStroke(dp(1), palette.cardBorder)
            }
            addView(caption(getString(R.string.carlink_pair_code_title)))
            addView(
                pairCodeValueTv,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(6) },
            )
        }
        pairCodePanel = panel
        val hint = TextView(this).apply {
            text = getString(R.string.carlink_pair_code_hint)
            textSize = 12f
            setTextColor(palette.secondary)
            includeFontPadding = false
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        pairCodeHint = hint

        // 局域网直连面板：显示车机在当前 WiFi 里的 IP（手机连同一 WiFi 后用它直连）。
        val lanIpTv = TextView(this).apply {
            textSize = 30f
            setTextColor(palette.accent)
            typeface = Typeface.MONOSPACE
            includeFontPadding = false
            letterSpacing = 0.06f
        }
        lanIpValue = lanIpTv
        val lanPanelView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            setPadding(dp(30), dp(16), dp(30), dp(16))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(palette.surface)
                setStroke(dp(1), palette.cardBorder)
            }
            addView(caption(getString(R.string.carlink_lan_title)))
            addView(
                lanIpTv,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(6) },
            )
            // WiFi 密码输入：Android 普通 App 读到的 preSharedKey 会被系统打码成 "*"，无法自动拿到真值。
            // 这里让用户手动填一次当前 WiFi 的密码（如 1234567890），下发给手机用于配网；root 设备会自动填好。
            addView(
                TextView(this@CarlinkHostActivity).apply {
                    text = getString(R.string.carlink_lan_psk_label)
                    textSize = 12f
                    setTextColor(palette.secondary)
                    includeFontPadding = false
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(10) },
            )
            val pskInput = EditText(this@CarlinkHostActivity).apply {
                setText(lanPsk ?: "")
                this.hint = getString(R.string.carlink_lan_psk_hint)
                inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                textSize = 16f
                setTextColor(palette.text)
                setHintTextColor(palette.secondary)
                setSingleLine()
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(10).toFloat()
                    setColor(palette.surfaceElevated)
                    setStroke(dp(1), palette.cardBorder)
                }
                addTextChangedListener(object : android.text.TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun afterTextChanged(s: android.text.Editable?) {
                        val v = s?.toString()?.trim().orEmpty()
                        if (v.isNotEmpty()) {
                            lanPsk = v
                            // 记住手输密码，下次自动带出（普通 App 无法读到系统真值）。
                            runCatching {
                                getSharedPreferences("carlink_lan", MODE_PRIVATE)
                                    .edit().putString("psk_$lanSsid", v).apply()
                            }
                        }
                    }
                })
            }
            lanPskInput = pskInput
            addView(
                pskInput,
                LinearLayout.LayoutParams(dp(260), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(4); gravity = Gravity.CENTER_HORIZONTAL
                },
            )
        }
        lanPanel = lanPanelView
        val lanHintView = TextView(this).apply {
            text = getString(R.string.carlink_lan_hint)
            textSize = 12f
            setTextColor(palette.secondary)
            includeFontPadding = false
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        lanHint = lanHintView

        // 承载模式切换（热点 ⇄ 局域网直连）。
        val modeToggleView = TextView(this).apply {
            setTextColor(palette.text)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(10), dp(20), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(999).toFloat()
                setColor(palette.surfaceElevated)
                setStroke(dp(1), palette.cardBorder)
            }
            setOnClickListener { toggleMode() }
        }
        modeToggle = modeToggleView

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(60), dp(38), dp(60), dp(38))
            background = palette.card(dp(26).toFloat())
            addView(mark, LinearLayout.LayoutParams(dp(88), dp(88)))
            addView(
                title,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(18) },
            )
            addView(
                bar,
                LinearLayout.LayoutParams(dp(320), dp(7)).apply { topMargin = dp(18) },
            )
            addView(
                pill,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(18) },
            )
            addView(
                panel,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(20) },
            )
            addView(
                hint,
                LinearLayout.LayoutParams(dp(360), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(14)
                },
            )
            addView(
                lanPanelView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(14) },
            )
            addView(
                lanHintView,
                LinearLayout.LayoutParams(dp(360), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(10)
                },
            )
            addView(
                modeToggleView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(16) },
            )
        }
    }

    private fun updateStatus(state: String, detail: String) {
        // 热点/蓝牙配网就绪时，"等待手机"要显示对应提示，而不是把提示又盖回"等待连接"。
        if (state == "IDLE" || state == "LISTENING") {
            val lan = lanIp
            if (connectionMode == MODE_LAN && lan != null) {
                statusPill?.text = getString(R.string.carlink_lan_ready, lan)
                return
            }
            val info = hotspotInfo
            if (info != null) {
                statusPill?.text = getString(R.string.carlink_hotspot_ready, info.ssid)
                return
            }
            if (bleServer?.isAdvertising == true) {
                statusPill?.text = getString(R.string.carlink_ble_ready)
                return
            }
        }
        val res = when (state) {
            "IDLE", "LISTENING" -> R.string.carlink_status_waiting
            "AUTHENTICATING" -> R.string.carlink_status_authenticating
            "AUTHED" -> R.string.carlink_status_connected
            "WFD", "CONNECTED" -> R.string.carlink_status_streaming
            "DISCONNECTED" -> R.string.carlink_status_disconnected
            "ERROR" -> R.string.carlink_status_error
            else -> R.string.carlink_status_waiting
        }
        statusPill?.text = getString(res)
    }

    /**
     * 蓝牙被关掉再打开（用户重新配对手机、或在系统设置里重启蓝牙）后，之前的 GATT server 与
     * 广播都会失效；重新注册一次，否则手机会一直扫不到车机、也不会有任何弹窗。
     */
    private fun registerBluetoothRestartReceiver() {
        if (bluetoothStateReceiver != null) return
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
                val state = intent?.getIntExtra(
                    android.bluetooth.BluetoothAdapter.EXTRA_STATE,
                    -1,
                ) ?: return
                if (state == android.bluetooth.BluetoothAdapter.STATE_ON) {
                    // 部分 ROM 会把 STATE_ON 连投两次：3 秒内的重复广播直接忽略，
                    // 否则每次重启都会换一个新广播序列号，手机上就多弹一次提示。
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastBluetoothOnRestartAt < 3_000L) {
                        Log.i(tag, "Bluetooth STATE_ON duplicated; keep current BLE provisioning")
                        return
                    }
                    lastBluetoothOnRestartAt = now
                    Log.i(tag, "Bluetooth turned on: restarting BLE provisioning")
                    runCatching { bleServer?.stop() }
                    bleServer = null
                    startBleProvisioning()
                }
            }
        }
        bluetoothStateReceiver = receiver
        runCatching {
            registerReceiver(receiver, android.content.IntentFilter(
                android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED,
            ))
        }.onFailure { Log.w(tag, "register BT state receiver failed: ${it.message}") }
    }

    override fun onDestroy() {
        bluetoothStateReceiver?.let { runCatching { unregisterReceiver(it) } }
        bluetoothStateReceiver = null
        controller?.stop()
        controller = null
        // 释放热点与 BLE 配网，避免占着 AP / 广播泄漏。
        runCatching { bleServer?.stop() }
        bleServer = null
        runCatching { hotspot?.stop() }
        hotspot = null
        discoveryResponder?.stop()
        discoveryResponder = null
        runCatching { stopService(android.content.Intent(this, CarlinkKeepAliveService::class.java)) }
        super.onDestroy()
    }

    /**
     * 应答手机在 UDP 37119 上的 `hey, who are you?` 探针；不答手机就不会去连 AUTH 57209。
     */
    private fun startDiscoveryResponder(info: CarlinkHotspot.Info) {
        discoveryResponder?.stop()
        discoveryResponder = com.hpplay.carlink.net.CarlinkDiscoveryResponder {
            val name = bleServer?.currentAdapterName() ?: "Hplay-CarLink"
            val authPort = com.hpplay.carlink.proto.CarlinkPorts.AUTH.toString()
            val override = runCatching {
                com.hpplay.AirPlayPersistence.loadCarlinkDiscoveryReply(this)
            }.getOrNull().orEmpty()
            if (override == "auto") {
                // 逐次轮换候选应答格式：每来一次探针换一种，日志里能看到用的是第几种。
                val candidates = listOf(
                    "json:{\"ip\":\"{ip}\",\"port\":{port},\"name\":\"{name}\",\"type\":1002}",
                    "text:I am {name}",
                    "text:{name}",
                    "json:{\"port\":{port},\"ip\":\"{ip}\"}",
                    "json:{\"name\":\"{name}\",\"ssid\":\"{name}\",\"port\":{port}}",
                    "text:{ip}:{port}",
                    "json:{\"code\":0,\"data\":{\"ip\":\"{ip}\",\"port\":{port}}}",
                    "text:I am {name}, {ip}",
                )
                val index = (discoveryProbeCount++) % candidates.size
                Log.i("CarlinkDiscovery", "auto reply #$index")
                return@CarlinkDiscoveryResponder candidates[index]
                    .removePrefix("text:")
                    .removePrefix("json:")
                    .replace("{ip}", info.ipAddress)
                    .replace("{port}", authPort)
                    .replace("{name}", name)
            }
            if (override.isNotEmpty()) {
                return@CarlinkDiscoveryResponder override
                    .removePrefix("text:")
                    .removePrefix("json:")
                    .replace("{ip}", info.ipAddress)
                    .replace("{port}", authPort)
                    .replace("{name}", name)
            }
            org.json.JSONObject().apply {
                put("ip", info.ipAddress)
                put("port", com.hpplay.carlink.proto.CarlinkPorts.AUTH)
                put("name", bleServer?.currentAdapterName() ?: "Hplay-CarLink")
                put("ssid", info.ssid)
                put("type", TYPE_SOFT_AP)
                put("mac", info.mac)
            }.toString()
        }.also { it.start() }
    }

    /** 6 位连接码：车机屏幕显示，用户在手机弹窗里输入。 */
    private fun generatePairingCode(): String =
        java.security.SecureRandom().nextInt(900_000).plus(100_000).toString()

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun packageVersionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    }.getOrDefault("?")

    companion object {
        /** ServerInfo.type：1002 = 热点(AP) 承载（1001 = WiFi Direct/P2P）。 */
        private const val TYPE_SOFT_AP = 1002
        /** 承载模式：车机开热点 / 局域网直连（手机连同一 WiFi）。 */
        private const val RAIL_REVEAL_DELAY_MILLIS = 1_500L
        private const val LAN_WIFI_RETRIES = 8
        private const val LAN_WIFI_RETRY_MILLIS = 1_200L
        private const val MODE_AP = 0
        private const val MODE_LAN = 1
        /** 悬浮球展开菜单：宽度 / 每项高度 / 自动收起时间。 */
        private const val OVERLAY_MENU_WIDTH_DP = 150
        private const val OVERLAY_MENU_ROW_HEIGHT_DP = 44
        private const val OVERLAY_MENU_AUTO_HIDE_MILLIS = 8_000L
    }
}
