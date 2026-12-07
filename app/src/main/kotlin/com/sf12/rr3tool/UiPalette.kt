package com.sf12.rr3tool

import android.graphics.Color

/**
 * RR3 Tool's charcoal and red racing palette, with an optional high-contrast light mode.
 */
internal object UiPalette {
    var isLightTheme: Boolean = false
        private set

    var background: Int = Color.rgb(7, 9, 13)
        private set
    var surface: Int = Color.rgb(18, 24, 36)
        private set
    var primary: Int = Color.rgb(255, 0, 56)
        private set
    var accent: Int = Color.rgb(62, 91, 137)
        private set
    var danger: Int = Color.rgb(181, 18, 45)
        private set
    var burgundy: Int = Color.rgb(16, 27, 44)
        private set
    var navy: Int = Color.rgb(20, 35, 58)
        private set

    var text: Int = Color.rgb(246, 247, 250)
        private set
    var textMuted: Int = Color.rgb(203, 208, 218)
        private set
    var textSecondary: Int = Color.rgb(157, 168, 185)
        private set
    var textSubtle: Int = Color.rgb(119, 132, 153)
        private set
    var textHint: Int = Color.rgb(88, 101, 122)
        private set

    var surfaceOverlay: Int = 0xE6121824.toInt()
        private set
    var surfaceOverlayLight: Int = 0xD9121824.toInt()
        private set
    var ripple: Int = 0x66FF0038
        private set
    var rippleMask: Int = Color.WHITE
        private set

    fun setLightTheme(light: Boolean) {
        isLightTheme = light
        if (light) {
            background = Color.rgb(242, 245, 248)
            surface = Color.rgb(255, 255, 255)
            primary = Color.rgb(194, 0, 49)
            accent = Color.rgb(37, 82, 125)
            danger = Color.rgb(181, 18, 45)
            burgundy = Color.rgb(229, 235, 241)
            navy = Color.rgb(222, 231, 239)
            text = Color.rgb(22, 29, 38)
            textMuted = Color.rgb(65, 76, 89)
            textSecondary = Color.rgb(93, 106, 121)
            textSubtle = Color.rgb(119, 132, 146)
            textHint = Color.rgb(137, 148, 160)
            surfaceOverlay = 0xF2FFFFFF.toInt()
            surfaceOverlayLight = 0xE8FFFFFF.toInt()
            ripple = 0x33000000
            rippleMask = Color.BLACK
        } else {
            background = Color.rgb(7, 9, 13)
            surface = Color.rgb(18, 24, 36)
            primary = Color.rgb(255, 0, 56)
            accent = Color.rgb(62, 91, 137)
            danger = Color.rgb(181, 18, 45)
            burgundy = Color.rgb(16, 27, 44)
            navy = Color.rgb(20, 35, 58)
            text = Color.rgb(246, 247, 250)
            textMuted = Color.rgb(203, 208, 218)
            textSecondary = Color.rgb(157, 168, 185)
            textSubtle = Color.rgb(119, 132, 153)
            textHint = Color.rgb(88, 101, 122)
            surfaceOverlay = 0xE6121824.toInt()
            surfaceOverlayLight = 0xD9121824.toInt()
            ripple = 0x66FF0038
            rippleMask = Color.WHITE
        }
    }
}
