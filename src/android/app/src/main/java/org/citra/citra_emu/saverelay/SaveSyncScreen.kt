// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.lang.ref.WeakReference
import java.util.Locale
import org.citra.citra_emu.R
import org.citra.citra_emu.features.settings.ui.SettingsActivity

/**
 * The Android side of the Save sync screen (#27, #28, #29, save-relay#732): runs
 * [SaveSyncAccount]'s steps off the main thread, opens the browser sign-in page in a Custom Tab,
 * and presents the Nextcloud app-password form. The settings screen calls these; without
 * save-relay in the build [account] is null and the screen has no Save sync entry.
 */
object SaveSyncScreen {
    private var cachedAccount: SaveSyncAccount? = null

    /** The shared account steps, or null when this build has no save-relay. */
    @Synchronized
    fun account(context: Context): SaveSyncAccount? {
        cachedAccount?.let { return it }
        val appContext = context.applicationContext
        val created = SaveSync.accountRelay(appContext)?.let {
            SaveSyncAccount(it, SaveSync.needsSignInStore(appContext))
        }
        if (created != null) cachedAccount = created
        return created
    }

    /**
     * Opens the Save sync screen and immediately starts sign-in for the currently configured
     * service (#36). Uses the same loopback / Nextcloud flow as the Save sync screen.
     */
    fun startSignInAgain(activity: Activity) {
        SettingsActivity.launchSaveSyncSignIn(activity)
    }

    /** The settings screen is in front (true) or not (false): a sign-in waits for this. */
    fun setForeground(active: Boolean) = SaveSync.accountForeground(active)

    /**
     * Runs [step] on a thread of its own and hands its answer to [done] on the activity's thread
     * if the activity is still alive. The steps block while the browser is open or the server
     * answers, so they never run on the main thread.
     */
    fun <T> run(activity: Activity, step: () -> T, done: (T) -> Unit) {
        val ref = WeakReference(activity)
        Thread({
            val result = step()
            val target = ref.get() ?: return@Thread
            target.runOnUiThread {
                val live = ref.get() ?: return@runOnUiThread
                if (!live.isFinishing && !live.isDestroyed) {
                    done(result)
                }
            }
        }, "save-relay sign-in screen").start()
    }

    /**
     * Opens [url] in a Custom Tab, Chrome first (#45): the default browser's Custom Tabs service
     * can be Firefox, which 404s Dropbox's Allow. The default browser only when no Custom Tab
     * provider fits [TabProvider.choose].
     */
    fun openPage(activity: Activity, url: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "https" && scheme != "http") return
        val installed = activity.packageManager
            .queryIntentServices(Intent("android.support.customtabs.action.CustomTabsService"), 0)
            .mapNotNull { it.serviceInfo?.packageName }
            .distinct()
        val systemDefault = CustomTabsClient.getPackageName(activity, null)
        val pkg = TabProvider.choose(installed, systemDefault)
        try {
            // A Custom Tab launch that finds no activity falls back to a plain ACTION_VIEW.
            TabProvider.openWithFallback(
                useTab = pkg != null,
                openTab = {
                    val tab = CustomTabsIntent.Builder().build()
                    tab.intent.setPackage(pkg)
                    tab.launchUrl(activity, uri)
                },
                openView = { activity.startActivity(Intent(Intent.ACTION_VIEW, uri)) },
                notFound = { it is ActivityNotFoundException || it is SecurityException }
            )
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(
                activity.applicationContext,
                R.string.save_sync_browser_unavailable,
                Toast.LENGTH_LONG
            ).show()
        } catch (_: SecurityException) {
            Toast.makeText(
                activity.applicationContext,
                R.string.save_sync_browser_unavailable,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /**
     * Shows the Nextcloud sign-in form (#29): server address, user name, and a hidden app password
     * field with plain instructions to use an app password from Nextcloud's security settings.
     * Validates with [SaveSyncAccount.validateNextcloud] before calling [onSubmit].
     */
    fun showNextcloudDialog(
        activity: Activity,
        onSubmit: (server: String, user: String, password: String) -> Unit
    ): AlertDialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val density = activity.resources.displayMetrics.density
        val padH = (24 * density).toInt()
        val padTop = (16 * density).toInt()
        val gap = (8 * density).toInt()
        val minTouch = (48 * density).toInt()

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padTop, padH, gap)
        }
        val instructions = TextView(activity).apply {
            setText(R.string.save_sync_nextcloud_instructions)
            setPadding(0, 0, 0, gap)
            setTextColor(
                MaterialColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorOnSurfaceVariant,
                    currentTextColor
                )
            )
        }
        val errorView = TextView(activity).apply {
            visibility = View.GONE
            setPadding(0, gap, 0, 0)
            setTextColor(
                MaterialColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorError,
                    Color.RED
                )
            )
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val clearError = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) =
                Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) =
                Unit

            override fun afterTextChanged(s: Editable?) {
                if (errorView.visibility == View.VISIBLE) {
                    errorView.visibility = View.GONE
                }
            }
        }
        fun outlinedField(
            hintRes: Int,
            inputTypeValue: Int,
            imeOptionValue: Int,
            isPassword: Boolean = false
        ): Pair<TextInputLayout, TextInputEditText> {
            val layout = TextInputLayout(
                activity,
                null,
                com.google.android.material.R.attr.textInputOutlinedStyle
            ).apply {
                hint = activity.getString(hintRes)
                if (isPassword) {
                    endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
                }
            }
            val edit = TextInputEditText(layout.context).apply {
                inputType = inputTypeValue
                imeOptions = imeOptionValue
                minHeight = minTouch
                isSingleLine = true
                if (isPassword) {
                    transformationMethod = PasswordTransformationMethod.getInstance()
                }
                addTextChangedListener(clearError)
            }
            layout.addView(edit)
            return layout to edit
        }
        val (serverLayout, serverInput) = outlinedField(
            R.string.save_sync_nextcloud_server_hint,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            EditorInfo.IME_ACTION_NEXT
        )
        val (userLayout, userInput) = outlinedField(
            R.string.save_sync_nextcloud_user_hint,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
            EditorInfo.IME_ACTION_NEXT
        )
        val (passwordLayout, passwordInput) = outlinedField(
            R.string.save_sync_nextcloud_password_hint,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            EditorInfo.IME_ACTION_DONE,
            isPassword = true
        )
        fun fieldLp(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = gap }

        container.addView(instructions)
        container.addView(serverLayout, fieldLp())
        container.addView(userLayout, fieldLp())
        container.addView(passwordLayout, fieldLp())
        container.addView(errorView)

        val scroll = ScrollView(activity).apply { addView(container) }

        val dialog = runCatching {
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.save_sync_nextcloud)
                .setView(scroll)
                .setPositiveButton(R.string.save_sync_sign_in, null)
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }.getOrNull() ?: return null

        var submitted = false
        val submit = {
            if (!submitted && !activity.isFinishing && !activity.isDestroyed) {
                val server = serverInput.text?.toString().orEmpty()
                val user = userInput.text?.toString().orEmpty()
                val password = passwordInput.text?.toString().orEmpty()
                val problem = SaveSyncAccount.validateNextcloud(server, user, password)
                if (problem != null) {
                    errorView.text = problem
                    errorView.visibility = View.VISIBLE
                    scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
                } else {
                    submitted = true
                    dialog.dismiss()
                    onSubmit(server, user, password)
                }
            }
        }
        dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.setOnClickListener { submit() }
        passwordInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else {
                false
            }
        }
        return dialog
    }
}
