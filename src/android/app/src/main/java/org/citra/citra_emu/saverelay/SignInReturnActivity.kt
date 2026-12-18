// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import org.citra.citra_emu.features.settings.model.CitraSettings
import org.citra.citra_emu.features.settings.ui.SettingsActivity

/**
 * The browser's way back from a sign-in (`docs/android.md`, "Return through a separate activity").
 * It brings the settings screen the sign-in started from back to the front rather than copying it,
 * and finishes. It calls no save-relay code, so it is in every build; the manifest gives it the
 * `BROWSABLE` filter for [SCHEME].
 */
class SignInReturnActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val link = intent?.data
        val isReturn = intent?.action == Intent.ACTION_VIEW &&
            link != null &&
            link.scheme.equals(SCHEME, ignoreCase = true) &&
            link.host.equals(HOST, ignoreCase = true)
        if (isReturn) {
            runCatching {
                startActivity(
                    Intent(this, SettingsActivity::class.java)
                        .putExtra(SettingsActivity.ARG_MENU_TAG, CitraSettings.SECTION_SAVE_SYNC)
                        .addFlags(
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                Intent.FLAG_ACTIVITY_NEW_TASK
                        )
                )
            }
        }
        finish()
    }

    companion object {
        const val SCHEME = "azahar-signin"
        const val HOST = "signed-in"
    }
}
