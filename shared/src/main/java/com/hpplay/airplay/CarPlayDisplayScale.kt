package com.hpplay.airplay

/**
 * Display scaling uses tenths so the UI can expose only the supported 0.3x..1.0x steps.
 */
object CarPlayDisplayScale {
    const val MIN_TENTHS = 3
    const val MAX_TENTHS = 10
    const val DEFAULT_TENTHS = MAX_TENTHS

    /**
     * The scale used by "adaptive resolution": the advertised canvas is exactly the window the
     * video is drawn into, so the phone renders one pixel per screen pixel and nothing is upscaled
     * or letterboxed afterwards.
     */
    const val AUTO_TENTHS = MAX_TENTHS

    fun sanitize(tenths: Int): Int = tenths.coerceIn(MIN_TENTHS, MAX_TENTHS)

    /** The scale a handshake should actually use: adaptive mode always tracks the window 1:1. */
    fun effectiveTenths(auto: Boolean, tenths: Int): Int =
        if (auto) AUTO_TENTHS else sanitize(tenths)

    fun label(tenths: Int): String {
        val value = sanitize(tenths)
        return "${value / 10}.${value % 10}x"
    }

    fun apply(display: AirPlayDisplayConfig, tenths: Int): AirPlayDisplayConfig {
        val value = sanitize(tenths)
        return display.copy(
            widthPixels = scalePixels(display.widthPixels, value),
            heightPixels = scalePixels(display.heightPixels, value),
        )
    }

    private fun scalePixels(pixels: Int, tenths: Int): Int {
        require(pixels > 0) { "pixels must be positive" }
        val scaled = ((pixels.toLong() * tenths + 5L) / 10L).toInt().coerceAtLeast(1)
        return if (scaled % 2 == 0) scaled else scaled + 1
    }
}
