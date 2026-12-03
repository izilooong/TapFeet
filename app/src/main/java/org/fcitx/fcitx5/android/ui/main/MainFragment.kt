/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2025 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.getSystemService
import androidx.core.os.ConfigurationCompat
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.ui.common.PaddingPreferenceFragment
import org.fcitx.fcitx5.android.ui.main.settings.SettingsRoute
import org.fcitx.fcitx5.android.update.UpdateChecker
import org.fcitx.fcitx5.android.update.UpdateInfo
import org.fcitx.fcitx5.android.update.UpdateManager
import org.fcitx.fcitx5.android.utils.addCategory
import org.fcitx.fcitx5.android.utils.addPreference
import org.fcitx.fcitx5.android.utils.navigateWithAnim
import org.fcitx.fcitx5.android.utils.setup
import timber.log.Timber

class MainFragment : PaddingPreferenceFragment() {

    // "Check for updates" preference; its summary reflects the cached / last-check state.
    private var checkUpdatePref: Preference? = null

    // Set when we jumped to settings to grant the "install unknown apps" permission;
    // cleared once the install is (re)triggered or the user denies it.
    private var awaitingInstallPermission = false

    // Runtime version of the *actually installed* APK. BuildConfig.VERSION_CODE / VERSION_NAME are
    // compile-time constants that stay stale until the process restarts — after an in-app update
    // the running settings process can still report the OLD version, making an update look
    // permanently available. PackageManager always reflects the package truly on disk.
    @Suppress("DEPRECATION")
    private val currentVersionCode: Long
        get() = runCatching {
            val ctx = requireContext()
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else pi.versionCode.toLong()
        }.getOrDefault(BuildConfig.VERSION_CODE.toLong())

    private val currentVersionName: String
        get() = runCatching {
            val ctx = requireContext()
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName.orEmpty()
        }.getOrDefault(BuildConfig.VERSION_NAME)

    override fun onStart() {
        super.onStart()
        refreshLanguageSummary()
        // Show any cached result immediately, then refresh in the background (throttled).
        checkUpdatePref?.let { refreshSummaryFromCache(it) }
        maybeAutoCheck()
    }

    private fun PreferenceCategory.addDestinationPreference(
        @StringRes title: Int,
        @DrawableRes icon: Int,
        route: SettingsRoute
    ): Preference {
        val pref = Preference(context).apply {
            setup(title = context.getString(title), icon = icon) { navigateWithAnim(route) }
        }
        addPreference(pref)
        return pref
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext()).apply {
            addCategory("Fcitx") {
                addDestinationPreference(
                    R.string.global_options,
                    R.drawable.ic_baseline_tune_24,
                    SettingsRoute.GlobalConfig
                )
                addDestinationPreference(
                    R.string.input_methods,
                    R.drawable.ic_baseline_language_24,
                    SettingsRoute.InputMethodList
                )
                addDestinationPreference(
                    R.string.addons,
                    R.drawable.ic_baseline_extension_24,
                    SettingsRoute.AddonList
                )
                addDestinationPreference(
                    R.string.dictionary,
                    R.drawable.ic_baseline_library_books_24,
                    SettingsRoute.Dictionary
                )
            }
            addCategory("Android") {
                addDestinationPreference(
                    R.string.theme,
                    R.drawable.ic_baseline_palette_24,
                    SettingsRoute.Theme
                )
                addDestinationPreference(
                    R.string.virtual_keyboard,
                    R.drawable.ic_baseline_keyboard_24,
                    SettingsRoute.VirtualKeyboard
                )
                addDestinationPreference(
                    R.string.hardware_keyboard,
                    R.drawable.ic_baseline_keyboard_24,
                    SettingsRoute.HardwareKeyboard
                )
                addDestinationPreference(
                    R.string.shortcut_keys,
                    R.drawable.ic_baseline_keyboard_tab_24,
                    SettingsRoute.ShortcutKeys
                )
                addDestinationPreference(
                    R.string.voice_input,
                    R.drawable.ic_baseline_mic_24,
                    SettingsRoute.VoiceInput
                )
                addDestinationPreference(
                    R.string.custom_keyboard,
                    R.drawable.ic_baseline_keyboard_24,
                    SettingsRoute.CustomKeyboard
                )
                addDestinationPreference(
                    R.string.panel_cycle_settings,
                    R.drawable.ic_baseline_view_module_24,
                    SettingsRoute.PanelCycle
                )
                addDestinationPreference(
                    R.string.input_effects,
                    R.drawable.ic_baseline_auto_awesome_24,
                    SettingsRoute.Effects
                )
                addDestinationPreference(
                    R.string.candidates_window,
                    R.drawable.ic_baseline_list_alt_24,
                    SettingsRoute.CandidatesWindow
                )
                addDestinationPreference(
                    R.string.candidate_bar_options,
                    R.drawable.ic_baseline_list_alt_24,
                    SettingsRoute.CandidateBar
                )
                addDestinationPreference(
                    R.string.clipboard,
                    R.drawable.ic_clipboard,
                    SettingsRoute.Clipboard
                )
                addDestinationPreference(
                    R.string.emoji_and_symbols,
                    R.drawable.ic_baseline_emoji_symbols_24,
                    SettingsRoute.Symbol
                )
                addDestinationPreference(
                    R.string.plugins,
                    R.drawable.ic_baseline_android_24,
                    SettingsRoute.Plugin
                )
                addDestinationPreference(
                    R.string.advanced,
                    R.drawable.ic_baseline_more_horiz_24,
                    SettingsRoute.Advanced
                )
                if (AppPrefs.getInstance().internal.appDisplayNameUnlocked.getValue()) {
                    addDestinationPreference(
                        R.string.app_display_name,
                        R.drawable.ic_baseline_text_format_24,
                        SettingsRoute.AppDisplayName
                    )
                }
                addDestinationPreference(
                    R.string.lab,
                    R.drawable.ic_baseline_science_24,
                    SettingsRoute.Lab
                )
            }
            addCategory(R.string.about) {
                isIconSpaceReserved = false
                val pref = Preference(requireContext()).apply {
                    setup(
                        title = getString(R.string.check_update),
                        icon = R.drawable.ic_baseline_sync_24
                    ) { checkForUpdates(manual = true) }
                    setSummary(R.string.update_status_unknown)
                }
                checkUpdatePref = pref
                addPreference(pref)
                addPreference(
                    R.string.about_app,
                    BuildConfig.VERSION_NAME,
                    R.drawable.ic_baseline_info_24
                ) {
                    navigateWithAnim(SettingsRoute.About)
                }
                addDestinationPreference(
                    R.string.changelog,
                    R.drawable.ic_baseline_list_alt_24,
                    SettingsRoute.Changelog
                )
                addDestinationPreference(
                    R.string.user_manual,
                    R.drawable.ic_baseline_library_books_24,
                    SettingsRoute.UserManual
                )
                val languagePref = Preference(requireContext()).apply {
                    setup(
                        title = getString(R.string.app_language),
                        icon = R.drawable.ic_baseline_language_24
                    ) { showLanguagePicker() }
                }
                languagePreference = languagePref
                addPreference(languagePref)
            }
        }
    }

    private var languagePreference: Preference? = null

    /** Current app UI language. Empty app locales means "follow system". */
    private fun currentLanguageTag(): String {
        val appLocales = AppCompatDelegate.getApplicationLocales()
        val systemLocales = ConfigurationCompat.getLocales(resources.configuration)
        val locale = when {
            !appLocales.isEmpty -> appLocales[0]
            systemLocales != null && !systemLocales.isEmpty -> systemLocales[0]
            else -> null
        }
        return locale?.language.orEmpty()
    }

    private fun languageLabel(tag: String): String = when {
        tag.startsWith("zh") -> getString(R.string.app_language_zh)
        else -> getString(R.string.app_language_en)
    }

    private fun refreshLanguageSummary() {
        languagePreference?.summary = languageLabel(currentLanguageTag())
    }

    private fun showLanguagePicker() {
        val tags = arrayOf("zh-CN", "en")
        val labels = arrayOf(getString(R.string.app_language_zh), getString(R.string.app_language_en))
        val current = currentLanguageTag()
        var checked = if (current.startsWith("zh")) 0 else 1
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.app_language)
            .setSingleChoiceItems(labels, checked) { _, which -> checked = which }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val tag = tags[checked]
                if (tag != current) {
                    AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
                }
            }
            .show()
    }

    // ============ Online update logic ============

    private fun isNetworkAvailable(): Boolean {
        val cm = requireContext().getSystemService<ConnectivityManager>() ?: return true
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            // Be optimistic when the system API can't give a definitive answer:
            // some devices/ROMs (e.g. Q25) report a null activeNetwork or null
            // capabilities even with a working connection. Only treat a *confirmed*
            // lack of INTERNET capability as "no network"; otherwise let the real
            // request decide and surface the result via the failure branch.
            val nw = cm.activeNetwork ?: return true
            val caps = cm.getNetworkCapabilities(nw) ?: return true
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            @Suppress("DEPRECATION")
            cm.activeNetworkInfo?.isConnected != false
        }
    }

    private fun lastCheckAgeMillis(): Long {
        val ts = runCatching {
            AppPrefs.getInstance().internal.lastUpdateCheckTime.getValue().toLong()
        }.getOrDefault(0L)
        return System.currentTimeMillis() - ts
    }

    /** Background refresh, at most once every 6 hours. */
    private fun maybeAutoCheck() {
        if (lastCheckAgeMillis() < 6 * 60 * 60 * 1000L) return
        if (!isNetworkAvailable()) return
        checkForUpdates(manual = false)
    }

    private fun refreshSummaryFromCache(pref: Preference) {
        val prefs = AppPrefs.getInstance().internal
        val cachedCode = prefs.cachedUpdateVersionCode.getValue().toLongOrNull() ?: 0
        pref.summary = when {
            // Only show "available" if the cached newer version is actually newer than what's
            // installed on disk. After an in-app update the running process may still hold the old
            // version, but PackageManager (currentVersionCode) reflects the real installed build.
            prefs.cachedUpdateAvailable.getValue() && cachedCode > currentVersionCode ->
                getString(R.string.update_status_available, prefs.cachedUpdateVersionName.getValue())
            prefs.lastUpdateCheckTime.getValue() != "0" ->
                getString(R.string.update_status_uptodate, currentVersionName)
            else -> getString(R.string.update_status_unknown)
        }
    }

    private fun checkForUpdates(manual: Boolean) {
        val pref = checkUpdatePref ?: return
        if (manual) pref.summary = getString(R.string.update_status_checking)
        if (!isNetworkAvailable()) {
            if (manual) {
                Toast.makeText(requireContext(), R.string.network_unavailable, Toast.LENGTH_SHORT).show()
            }
            refreshSummaryFromCache(pref)
            return
        }
        lifecycleScope.launch {
            val override = AppPrefs.getInstance().internal.updateInfoUrlOverride.getValue()
            val result = UpdateChecker.fetchUpdateInfo(override)
            if (!isAdded) return@launch
            result.onSuccess { info ->
                val prefs = AppPrefs.getInstance().internal
                prefs.lastUpdateCheckTime.setValue(System.currentTimeMillis().toString())
                if (UpdateChecker.isUpdateAvailable(info, currentVersionCode)) {
                    prefs.cachedUpdateAvailable.setValue(true)
                    prefs.cachedUpdateVersionName.setValue(info.versionName)
                    prefs.cachedUpdateVersionCode.setValue(info.versionCode.toString())
                    prefs.cachedUpdateDownloadUrl.setValue(info.downloadUrl)
                    prefs.cachedUpdateReleaseNotes.setValue(info.releaseNotes)
                    pref.summary = getString(R.string.update_status_available, info.versionName)
                    if (manual) showUpdateDialog(info)
                } else {
                    prefs.cachedUpdateAvailable.setValue(false)
                    pref.summary = getString(R.string.update_status_uptodate, currentVersionName)
                    if (manual) {
                        Toast.makeText(
                            requireContext(),
                            getString(R.string.update_status_uptodate, currentVersionName),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }.onFailure {
                Timber.e(it, "Failed to fetch update info")
                if (manual) {
                    // Surface the concrete failure reason so connectivity problems
                    // (DNS/timeout/TLS) are distinguishable from HTTP/payload errors.
                    val reason = when {
                        it is java.net.UnknownHostException -> "域名无法解析"
                        it is java.net.SocketTimeoutException -> "连接超时"
                        it is javax.net.ssl.SSLException -> "TLS/证书错误"
                        it.message?.startsWith("HTTP ") == true -> it.message
                        else -> it.javaClass.simpleName
                    }
                    val prefix = if (it.message?.startsWith("HTTP ") == true) "检查失败" else "网络不可用"
                    Toast.makeText(requireContext(), "$prefix：$reason", Toast.LENGTH_LONG).show()
                }
                refreshSummaryFromCache(pref)
            }
        }
    }

    private fun showUpdateDialog(info: UpdateInfo) {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.update_found_title)
            .setMessage(getString(R.string.update_found_message, info.versionName, info.releaseNotes))
            .setNegativeButton(R.string.later) { _, _ -> }
            .setPositiveButton(R.string.download_update) { _, _ ->
                startDownload(info)
            }
            .show()
    }

    /**
     * Download the update APK (via OkHttp, following Gitee's foruda redirect) on a
     * background coroutine while showing a real progress bar, then launch the system
     * installer when the bytes are on disk.
     */
    private fun startDownload(info: UpdateInfo) {
        val progressBar = ProgressBar(requireContext(), null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val statusText = TextView(requireContext()).apply {
            setPadding(0, 24, 0, 0)
        }
        val container = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(72, 48, 72, 24)
            addView(progressBar)
            addView(statusText)
        }
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.download_update)
            .setView(container)
            .setCancelable(false)
            .create()
        dialog.show()
        Timber.d("开始下载更新 APK: ${info.downloadUrl}")
        lifecycleScope.launch {
            val result = UpdateManager.downloadApk(requireContext(), info.downloadUrl) { downloaded, total ->
                // onProgress is dispatched on the main thread by UpdateManager
                if (total > 0) {
                    val pct = (downloaded * 100 / total).toInt()
                    progressBar.progress = pct
                    statusText.text = "$pct%  (${downloaded / 1024} KB / ${total / 1024} KB)"
                } else {
                    progressBar.isIndeterminate = true
                    statusText.text = "${downloaded / 1024} KB 下载中…"
                }
            }
            if (!isAdded) { dialog.dismiss(); return@launch }
            dialog.dismiss()
            result.onSuccess { apk ->
                installDownloadedApk()
            }.onFailure {
                Timber.e(it, "APK download failed")
                val reason = when {
                    it is java.net.UnknownHostException -> "域名无法解析"
                    it is java.net.SocketTimeoutException -> "连接超时"
                    it is javax.net.ssl.SSLException -> "TLS/证书错误"
                    it.message?.startsWith("HTTP ") == true -> it.message
                    else -> it.javaClass.simpleName
                }
                Toast.makeText(requireContext(), "下载失败：$reason", Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Install the already-downloaded APK, handling the API 26+ "install unknown apps" gate.
     * If the permission is missing we open settings and remember that we're waiting; [onResume]
     * re-triggers the install once the user grants it — so the APK is never downloaded twice.
     */
    private fun installDownloadedApk() {
        val apk = UpdateManager.apkFile(requireContext())
        if (!apk.exists()) return
        if (UpdateManager.isInstallPermissionGranted(requireContext())) {
            awaitingInstallPermission = false
            UpdateManager.startInstall(requireContext(), apk)
        } else {
            awaitingInstallPermission = true
            Toast.makeText(requireContext(), R.string.grant_install_permission, Toast.LENGTH_LONG).show()
            UpdateManager.openInstallSettings(requireContext())
        }
    }

    override fun onResume() {
        super.onResume()
        if (awaitingInstallPermission) {
            if (UpdateManager.isInstallPermissionGranted(requireContext())) {
                awaitingInstallPermission = false
                installDownloadedApk()
            } else {
                // Came back from settings but still denied — stop retrying and let the
                // user re-trigger from the update dialog if they change their mind.
                awaitingInstallPermission = false
                Toast.makeText(requireContext(), R.string.install_permission_denied, Toast.LENGTH_LONG).show()
            }
        }
    }

}
