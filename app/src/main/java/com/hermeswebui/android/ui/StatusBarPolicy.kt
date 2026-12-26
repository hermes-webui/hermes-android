package com.hermeswebui.android.ui

import androidx.compose.ui.graphics.Color
import kotlin.math.pow

internal object StatusBarPolicy {
    fun shouldUseLightStatusBarIcons(statusBarColor: Color): Boolean {
        fun linearize(channel: Float): Double {
            val value = channel.toDouble()
            return if (value <= 0.04045) value / 12.92
            else ((value + 0.055) / 1.055).pow(2.4)
        }

        val relativeLuminance =
            0.2126 * linearize(statusBarColor.red) +
                0.7152 * linearize(statusBarColor.green) +
                0.0722 * linearize(statusBarColor.blue)
        val whiteContrast = 1.05 / (relativeLuminance + 0.05)
        val blackContrast = (relativeLuminance + 0.05) / 0.05
        return whiteContrast >= blackContrast
    }
}
