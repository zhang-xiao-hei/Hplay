package com.hpplay

import android.content.Context

/**
 * CarLink 投屏界面上那一颗**悬浮球**的配置。
 *
 * 之前这里是两个独立按钮（左上「退出」、右上「设置」），各自存一套绝对像素坐标。问题是：
 *  - 两个按钮各占一块屏幕，车里本来就没多少余量；
 *  - 想换位置得先想清楚"这是哪一个按钮的坐标"，用户很容易填错；
 *  - 想再加一个动作（比如「返回主页面」）就得再加一套坐标。
 *
 * 现在统一成一颗球：**球本身可拖到任意位置**，点一下展开菜单，菜单里放
 * 「退出」「切换」「设置」三项（各自可单独关闭）。每台车机只需要记住**一个点**。
 *
 * 约定：
 *  - [AUTO]（-1）表示跟随宿主默认位置（右侧竖直居中）；其余值是**坐标基准分辨率下的绝对像素**
 *    （球的左上角）。基准是 [Overlay.basisWidth]/[Overlay.basisHeight]，未设置时等于宿主当前窗口尺寸；
 *    基准与当前画面尺寸不一致时按比例换算，1280×720 的存档换到 1920×1080 上不会跑到屏幕外。
 *  - 老版本存档（`exit_x/exit_y`、`show_exit`、`show_settings`）在 [load] 里做迁移，
 *    升级后不会突然变成"没有按钮也没法调"。
 */
object CarlinkOverlayPrefs {

    private const val FILE = "carlink_overlay"
    private const val KEY_BALL = "ball_show"
    private const val KEY_BALL_X = "ball_x"
    private const val KEY_BALL_Y = "ball_y"
    private const val KEY_BALL_SIZE = "ball_size_dp"
    private const val KEY_MENU_EXIT = "menu_exit"
    private const val KEY_MENU_SETTINGS = "menu_settings"
    private const val KEY_MENU_SWITCH = "menu_switch"
    /**
     * 1.9.190 之前的「返回主页面」开关。
     *
     * 菜单项从「退出/设置/返回主页面」改成「退出/切换/设置」后，这一位被复用为「切换协议」，
     * 但老存档写在 `menu_home` 里，所以读取时先看新键、再退回老键，升级后菜单不会突然少一项。
     */
    private const val LEGACY_MENU_HOME = "menu_home"
    private const val KEY_BASIS_W = "basis_w"
    private const val KEY_BASIS_H = "basis_h"
    private const val KEY_STREAM_W = "stream_w"
    private const val KEY_STREAM_H = "stream_h"

    /** 老版本键名，仅用于一次性迁移。 */
    private const val LEGACY_SHOW_EXIT = "show_exit"
    private const val LEGACY_SHOW_SETTINGS = "show_settings"
    private const val LEGACY_EXIT_X = "exit_x"
    private const val LEGACY_EXIT_Y = "exit_y"
    private const val LEGACY_SETTINGS_X = "settings_x"
    private const val LEGACY_SETTINGS_Y = "settings_y"

    /** 位置未设置：跟随宿主默认布局（右侧竖直居中）。 */
    const val AUTO = -1

    /** 球直径的允许范围（dp），设置页按这个区间夹取。 */
    const val MIN_SIZE_DP = 36
    const val MAX_SIZE_DP = 96
    const val DEFAULT_SIZE_DP = 56

    data class Overlay(
        /** 连接成功后是否显示这颗悬浮球（关掉就只剩手势入口）。 */
        val showBall: Boolean = true,
        /** 球左上角 X（基准分辨率像素；[AUTO] = 默认右侧居中）。 */
        val ballX: Int = AUTO,
        val ballY: Int = AUTO,
        /** 球直径（dp）。 */
        val ballSizeDp: Int = DEFAULT_SIZE_DP,
        /** 菜单项：退出（断开投屏并回协议选择页）。 */
        val showExit: Boolean = true,
        /** 菜单项：设置（打开共享设置页）。 */
        val showSettings: Boolean = true,
        /** 菜单项：切换（断开当前协议，回协议选择页换一个投屏协议）。 */
        val showSwitch: Boolean = true,
        /** 坐标基准分辨率；0 表示未设置，按宿主当前窗口尺寸解释。 */
        val basisWidth: Int = 0,
        val basisHeight: Int = 0,
        /** 上一次投屏实际使用的编码分辨率（手机侧），仅作参考 / 一键选用。 */
        val streamWidth: Int = 0,
        val streamHeight: Int = 0,
    ) {
        /** 球是否给了绝对坐标。 */
        val ballHasPosition: Boolean get() = ballX != AUTO || ballY != AUTO

        /** 菜单里至少留一项，否则球点开就是空的。 */
        val menuHasAnyItem: Boolean get() = showExit || showSwitch || showSettings

        /** 坐标基准：存过就用存的，没存过就等于当前画面尺寸（兼容老存档）。 */
        fun basis(panelWidth: Int, panelHeight: Int): Pair<Int, Int> =
            if (basisWidth > 0 && basisHeight > 0) {
                basisWidth to basisHeight
            } else {
                panelWidth.coerceAtLeast(1) to panelHeight.coerceAtLeast(1)
            }

        /** 夹到允许区间，避免存档里的脏值把球做成一个点或铺满半屏。 */
        fun sanitizedSizeDp(): Int = ballSizeDp.coerceIn(MIN_SIZE_DP, MAX_SIZE_DP)
    }

    fun load(context: Context): Overlay {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        // 迁移：老版本用两个开关 + 两个按钮坐标。只要有一路是开的，就保留一颗球；
        // 坐标取老「退出」按钮的位置（旧默认在左上，现在默认右侧居中，但位置是用户可拖的）。
        val legacyExit = prefs.getBoolean(LEGACY_SHOW_EXIT, true)
        val legacySettings = prefs.getBoolean(LEGACY_SHOW_SETTINGS, true)
        val legacyX = prefs.getInt(LEGACY_EXIT_X, prefs.getInt(LEGACY_SETTINGS_X, AUTO))
        val legacyY = prefs.getInt(LEGACY_EXIT_Y, prefs.getInt(LEGACY_SETTINGS_Y, AUTO))
        return Overlay(
            showBall = prefs.getBoolean(KEY_BALL, legacyExit || legacySettings),
            ballX = prefs.getInt(KEY_BALL_X, legacyX),
            ballY = prefs.getInt(KEY_BALL_Y, legacyY),
            ballSizeDp = prefs.getInt(KEY_BALL_SIZE, DEFAULT_SIZE_DP)
                .coerceIn(MIN_SIZE_DP, MAX_SIZE_DP),
            showExit = prefs.getBoolean(KEY_MENU_EXIT, legacyExit),
            showSettings = prefs.getBoolean(KEY_MENU_SETTINGS, legacySettings),
            showSwitch = prefs.getBoolean(
                KEY_MENU_SWITCH,
                prefs.getBoolean(LEGACY_MENU_HOME, true),
            ),
            basisWidth = prefs.getInt(KEY_BASIS_W, 0),
            basisHeight = prefs.getInt(KEY_BASIS_H, 0),
            streamWidth = prefs.getInt(KEY_STREAM_W, 0),
            streamHeight = prefs.getInt(KEY_STREAM_H, 0),
        )
    }

    fun save(context: Context, overlay: Overlay) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_BALL, overlay.showBall)
            .putInt(KEY_BALL_X, overlay.ballX)
            .putInt(KEY_BALL_Y, overlay.ballY)
            .putInt(KEY_BALL_SIZE, overlay.ballSizeDp.coerceIn(MIN_SIZE_DP, MAX_SIZE_DP))
            .putBoolean(KEY_MENU_EXIT, overlay.showExit)
            .putBoolean(KEY_MENU_SETTINGS, overlay.showSettings)
            .putBoolean(KEY_MENU_SWITCH, overlay.showSwitch)
            .putInt(KEY_BASIS_W, overlay.basisWidth)
            .putInt(KEY_BASIS_H, overlay.basisHeight)
            .putInt(KEY_STREAM_W, overlay.streamWidth)
            .putInt(KEY_STREAM_H, overlay.streamHeight)
            .apply()
    }

    /**
     * 投屏页拖动结束后直接落盘球位（不整份重写，避免把设置页手里那份旧值写回去）。
     * 坐标是基准分辨率下的像素。
     */
    fun saveBallPosition(context: Context, x: Int, y: Int) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putInt(KEY_BALL_X, x)
            .putInt(KEY_BALL_Y, y)
            .apply()
    }

    /**
     * 记下本次投屏真实的编码分辨率（手机侧）。设置页据此给出「用上次投屏分辨率」一键基准；
     * 只写分辨率，不动显隐和坐标，所以可以在每次视频就绪时随手调用。
     */
    fun saveStreamResolution(context: Context, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putInt(KEY_STREAM_W, width)
            .putInt(KEY_STREAM_H, height)
            .apply()
    }

    /** 恢复默认：显示球、三项菜单都开、球回落到默认位置、尺寸回落默认值，基准清掉。 */
    fun reset(context: Context) {
        val current = load(context)
        save(
            context,
            Overlay(
                showBall = true,
                ballX = AUTO,
                ballY = AUTO,
                ballSizeDp = DEFAULT_SIZE_DP,
                showExit = true,
                showSettings = true,
                showSwitch = true,
                streamWidth = current.streamWidth,
                streamHeight = current.streamHeight,
            ),
        )
    }
}
