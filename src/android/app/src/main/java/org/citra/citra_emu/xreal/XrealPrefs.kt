// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.xreal

import android.content.Context
import org.citra.citra_emu.display.SecondaryDisplayLayout

object XrealPrefs {
    private const val PREFS_NAME = "azahar_xreal_prefs"
    private const val KEY_AUTO_MODE = "xreal_auto_mode"
    private const val KEY_GLASSES_LAYOUT = "xreal_glasses_layout"
    private const val KEY_LAST_NONZERO_DEPTH = "xreal_last_nonzero_depth"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isAutoModeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_MODE, true)

    fun setAutoModeEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_MODE, enabled).apply()
    }

    fun glassesLayout(context: Context): Int =
        prefs(context).getInt(KEY_GLASSES_LAYOUT, SecondaryDisplayLayout.TOP_SCREEN.int)

    fun setGlassesLayout(context: Context, layout: Int) {
        prefs(context).edit().putInt(KEY_GLASSES_LAYOUT, layout).apply()
    }

    fun lastNonZeroDepth(context: Context): Int = XrealModeResolver.clampNonZeroDepth(
        prefs(context).getInt(KEY_LAST_NONZERO_DEPTH, XrealModeResolver.DEFAULT_AUTO_3D_DEPTH)
    )

    fun setLastNonZeroDepth(context: Context, depth: Int) {
        if (depth <= 0) return
        val clamped = XrealModeResolver.clampNonZeroDepth(depth)
        val p = prefs(context)
        if (p.getInt(KEY_LAST_NONZERO_DEPTH, -1) != clamped) {
            p.edit().putInt(KEY_LAST_NONZERO_DEPTH, clamped).apply()
        }
    }
}
