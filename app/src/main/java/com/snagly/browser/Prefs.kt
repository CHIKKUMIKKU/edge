package com.snagly.browser

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    private lateinit var sp: SharedPreferences
    fun init(c: Context) { sp = c.applicationContext.getSharedPreferences("snagly", Context.MODE_PRIVATE) }

    /** 0 = best available, otherwise target height (2160/1080/720/480/360). */
    var preferredHeight: Int
        get() = sp.getInt("pref_height", 0); set(v) = sp.edit().putInt("pref_height", v).apply()
    var higherFirst: Boolean
        get() = sp.getBoolean("higher_first", true); set(v) = sp.edit().putBoolean("higher_first", v).apply()
    var parallel: Int
        get() = sp.getInt("parallel", 3); set(v) = sp.edit().putInt("parallel", v).apply()
    var autoDetect: Boolean
        get() = sp.getBoolean("auto_detect", false); set(v) = sp.edit().putBoolean("auto_detect", v).apply()
    var desktop: Boolean
        get() = sp.getBoolean("desktop", false); set(v) = sp.edit().putBoolean("desktop", v).apply()
    var home: String
        get() = sp.getString("home", "https://duckduckgo.com/") ?: "https://duckduckgo.com/"
        set(v) = sp.edit().putString("home", v).apply()
    var history: String
        get() = sp.getString("history", "[]") ?: "[]"; set(v) = sp.edit().putString("history", v).apply()
}

object Pick {
    /** Same fallback rule as the extension's bulk mode: exact match, else nearest in the chosen direction. */
    fun choose(qs: List<Quality>, target: Int, higherFirst: Boolean): Quality {
        val sorted = qs.sortedByDescending { it.height }
        if (target <= 0) return sorted.first()
        sorted.firstOrNull { it.height == target }?.let { return it }
        val higher = sorted.lastOrNull { it.height > target }
        val lower = sorted.firstOrNull { it.height in 1 until target }
        return if (higherFirst) higher ?: lower ?: sorted.first() else lower ?: higher ?: sorted.first()
    }
}
