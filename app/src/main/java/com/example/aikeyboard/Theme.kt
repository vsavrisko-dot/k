package com.example.aikeyboard

import android.graphics.Color

data class Palette(val bg: Int, val key: Int, val special: Int, val text: Int, val accent: Int)

object Themes {
    private fun c(v: Long) = v.toInt()
    private val LIGHT = Palette(c(0xFFE6E8EC), Color.WHITE, c(0xFFC9CDD4), Color.BLACK, c(0xFF3F7DF0))
    private val DARK = Palette(c(0xFF1B1B1F), c(0xFF3A3B42), c(0xFF2A2B31), Color.WHITE, c(0xFF3F7DF0))
    private val AMOLED = Palette(Color.BLACK, c(0xFF1C1C1E), c(0xFF101012), Color.WHITE, c(0xFF3F7DF0))
    private val OCEAN = Palette(c(0xFFDCEBF7), Color.WHITE, c(0xFFB5D3EA), c(0xFF0B2A44), c(0xFF0277BD))
    private val FOREST = Palette(c(0xFFDDEBDD), Color.WHITE, c(0xFFB9D6BA), c(0xFF123318), c(0xFF2E7D32))
    private val ROSE = Palette(c(0xFFF8E1EA), Color.WHITE, c(0xFFF0BFD1), c(0xFF4A1230), c(0xFFD81B60))

    val names = listOf(
        "auto" to "Авто (як у системі)", "light" to "Світла", "dark" to "Темна",
        "amoled" to "Чорна (AMOLED)", "ocean" to "Океан", "forest" to "Ліс", "rose" to "Рожева"
    )

    fun palette(id: String, systemDark: Boolean): Palette = when (id) {
        "light" -> LIGHT
        "dark" -> DARK
        "amoled" -> AMOLED
        "ocean" -> OCEAN
        "forest" -> FOREST
        "rose" -> ROSE
        else -> if (systemDark) DARK else LIGHT
    }

    val fonts = listOf(
        "sans-serif" to "Стандартний",
        "sans-serif-light" to "Тонкий",
        "sans-serif-medium" to "Середній",
        "sans-serif-condensed" to "Вузький",
        "serif" to "З засічками",
        "monospace" to "Моноширинний"
    )
}
