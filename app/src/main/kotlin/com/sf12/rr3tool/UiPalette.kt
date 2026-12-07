package com.sf12.rr3tool

import android.graphics.Color

/**
 * RR3 Tool's graphite, slate and electric-blue visual system.
 * The restrained blue accent gives the utility a technical identity without
 * making the interface compete with the content being edited.
 */
internal object UiPalette {
    var isLightTheme: Boolean = false
        private set

    var background: Int = Color.rgb(9, 12, 17)
        private set
    var surface: Int = Color.rgb(17, 23, 31)
        private set
    var surfaceRaised: Int = Color.rgb(22, 30, 41)
        private set
    var outline: Int = Color.rgb(43, 55, 71)
        private set
    var primary: Int = Color.rgb(67, 145, 255)
        private set
    var accent: Int = Color.rgb(133, 179, 235)
        private set
    var danger: Int = Color.rgb(196, 55, 70)
        private set
    var burgundy: Int = Color.rgb(25, 40, 58)
        private set
    var navy: Int = Color.rgb(22, 35, 51)
        private set

    var text: Int = Color.rgb(244, 247, 251)
        private set
    var textMuted: Int = Color.rgb(196, 205, 217)
        private set
    var textSecondary: Int = Color.rgb(145, 160, 180)
        private set
    var textSubtle: Int = Color.rgb(111, 128, 151)
        private set
    var textHint: Int = Color.rgb(83, 100, 122)
        private set

    var surfaceOverlay: Int = 0xE611171F.toInt()
        private set
    var surfaceOverlayLight: Int = 0xD911171F.toInt()
        private set
    var ripple: Int = 0x664391FF
        private set
    var rippleMask: Int = Color.WHITE
        private set

    fun setLightTheme(light: Boolean) {
        isLightTheme = light
        if (light) {
            background = Color.rgb(244, 247, 251)
            surface = Color.rgb(255, 255, 255)
            surfaceRaised = Color.rgb(249, 251, 254)
            outline = Color.rgb(222, 229, 238)
            primary = Color.rgb(34, 105, 205)
            accent = Color.rgb(48, 105, 164)
            danger = Color.rgb(181, 43, 57)
            burgundy = Color.rgb(230, 239, 249)
            navy = Color.rgb(224, 235, 247)
            text = Color.rgb(24, 32, 43)
            textMuted = Color.rgb(65, 78, 95)
            textSecondary = Color.rgb(93, 108, 127)
            textSubtle = Color.rgb(119, 134, 153)
            textHint = Color.rgb(137, 150, 166)
            surfaceOverlay = 0xF2FFFFFF.toInt()
            surfaceOverlayLight = 0xE8FFFFFF.toInt()
            ripple = 0x332269CD
            rippleMask = Color.BLACK
        } else {
            background = Color.rgb(9, 12, 17)
            surface = Color.rgb(17, 23, 31)
            surfaceRaised = Color.rgb(22, 30, 41)
            outline = Color.rgb(43, 55, 71)
            primary = Color.rgb(67, 145, 255)
            accent = Color.rgb(133, 179, 235)
            danger = Color.rgb(196, 55, 70)
            burgundy = Color.rgb(25, 40, 58)
            navy = Color.rgb(22, 35, 51)
            text = Color.rgb(244, 247, 251)
            textMuted = Color.rgb(196, 205, 217)
            textSecondary = Color.rgb(145, 160, 180)
            textSubtle = Color.rgb(111, 128, 151)
            textHint = Color.rgb(83, 100, 122)
            surfaceOverlay = 0xE611171F.toInt()
            surfaceOverlayLight = 0xD911171F.toInt()
            ripple = 0x664391FF
            rippleMask = Color.WHITE
        }
    }
}
