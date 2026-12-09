package cn.toside.music.nativeapp.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.Uri
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import cn.toside.music.nativeapp.R
import cn.toside.music.nativeapp.data.AppPreferences
import cn.toside.music.nativeapp.update.NativeRelease
import cn.toside.music.nativeapp.update.NativeReleases
import cn.toside.music.nativeapp.update.NativeUpdates
import cn.toside.music.nativeapp.update.UpdateNotes
import cn.toside.music.nativeapp.update.UpdateChecker
import cn.toside.music.nativeapp.update.UpdateCheckPreferences
import cn.toside.music.nativeapp.update.UpdateProgress
import cn.toside.music.nativeapp.utils.DiagnosticLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Share a successful check with the page without opening a window or interrupting navigation. */
internal object NativeUpdateNotice {
    val release = MutableStateFlow<NativeRelease?>(null)
    private var checker: UpdateChecker? = null
    @Synchronized fun checks(context: Context): UpdateChecker = checker ?: run {
        val application = context.applicationContext
        UpdateChecker(CoroutineScope(SupervisorJob() + Dispatchers.IO), UpdateCheckPreferences(application),
            { NativeReleases.latest(application) }, { remember(application, it) }).also { checker = it }
    }
    @Synchronized fun restore(context: Context) {
        if (release.value != null) return
        release.value = runCatching {
            val saved = context.getSharedPreferences("native-updates", Context.MODE_PRIVATE).getString("release-notice", null) ?: return
            val json = JSONObject(saved)
            NativeRelease(json.getString("version"), json.getString("url"), json.getString("notes"),
                json.optString("apkUrl").takeIf { it.isNotBlank() }, json.optLong("size"),
                json.optString("digest").takeIf { it.isNotBlank() }, json.optBoolean("withModel"))
                .takeIf { it.withModel == NativeReleases.hasBundledModel(context) }
        }.getOrNull()
    }
    @Synchronized fun remember(context: Context, value: NativeRelease?) {
        context.getSharedPreferences("native-updates", Context.MODE_PRIVATE).edit().apply {
            if (value == null) remove("release-notice")
            else putString("release-notice", JSONObject().put("version", value.version).put("url", value.url).put("notes", value.notes)
                .put("apkUrl", value.apkUrl.orEmpty()).put("size", value.size).put("digest", value.digest.orEmpty())
                .put("withModel", value.withModel).toString())
        }.apply()
        release.value = value
    }
}

internal fun checkNativeUpdatesOnStartup(activity: Activity, scope: CoroutineScope, available: (NativeRelease) -> Unit = {}): Job? {
    val settings = AppPreferences(activity)
    NativeUpdateNotice.restore(activity)
    if (!settings.bool("version.autoCheck", true)) return null
    val checks = NativeUpdateNotice.checks(activity)
    return scope.launch {
        try {
            val release = checks.check()?.release ?: return@launch
            @Suppress("DEPRECATION") val current = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty()
            val foreground = (activity as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true
            if (foreground && !activity.isFinishing && !activity.isDestroyed && settings.bool("version.autoCheck", true) &&
                NativeReleases.compare(release.version, current) > 0 && settings.string("version.ignored", "") != release.version) available(release)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { DiagnosticLog(activity).record("update", e.javaClass.simpleName, "INFO") }
    }
}

internal fun showUpdateMeteredDialog(activity: Activity, release: NativeRelease, start: (Boolean) -> Unit): AlertDialog {
    val message = if (release.size > 0) activity.getString(R.string.update_metered_size,
        Formatter.formatShortFileSize(activity, release.size)) else activity.getString(R.string.update_metered_unknown)
    return AlertDialog.Builder(activity)
        .setTitle(R.string.update_metered_title)
        .setMessage(message)
        .setNeutralButton(android.R.string.cancel, null)
        .setNegativeButton(R.string.update_wait_unmetered) { _, _ -> start(false) }
        .setPositiveButton(R.string.update_continue_download) { _, _ -> start(true) }
        .show()
}

internal class AboutPage(
    private val activity: Activity,
    parentScope: CoroutineScope,
    private val content: LinearLayout,
    private val styles: LxStyles,
    private val palette: UiPalette,
    private val noticeChanged: () -> Unit = {},
) : AutoCloseable {
    private data class TransferSnapshot(val progress: UpdateProgress?, val savedVersion: String?, val waitingForUnmetered: Boolean)

    private val work = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val preferences = AppPreferences(activity)
    private val updates = NativeUpdates(activity)
    @Suppress("DEPRECATION") private val info = activity.packageManager.getPackageInfo(activity.packageName, 0)
    private val actionColor = if (ColorUtils.calculateContrast(palette.primary, palette.surface) >= 4.5) palette.primary
        else ColorUtils.blendARGB(palette.primary, palette.foreground, .60f)
    private var available: NativeRelease? = null
    private var notesRelease: NativeRelease? = null
    private var transferSnapshot: TransferSnapshot? = null
    private var transferRevision = 0
    private var transferError: String? = null
    private var busy = false
    private var transferNotice: String? = null
    private var networkDialog: AlertDialog? = null
    private val status = label("", color = palette.muted).apply {
        tag = "update-status"; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE; visibility = View.GONE
    }
    private val updateCard = column().apply {
        tag = "update-card"
        val tint = ColorUtils.blendARGB(palette.surface, palette.primary, if (palette.theme.dark) .12f else .07f)
        background = styles.shape(tint, radius = 12, border = palette.divider)
        setPadding(dp(16), dp(14), dp(16), dp(8))
        visibility = View.GONE
    }
    private val releaseStatus = label("", 13f, actionColor).apply { setTypeface(null, Typeface.BOLD) }
    private val releaseVersion = label("", 30f).apply { tag = "update-version"; setTypeface(null, Typeface.BOLD); isAccessibilityHeading = true }
    private val transferStatus = label("", 13f, palette.muted).apply {
        tag = "update-transfer"
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(0, dp(8), 0, 0)
    }
    private val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
        tag = "update-progress"
        max = 100
        progressTintList = ColorStateList.valueOf(actionColor)
        indeterminateTintList = ColorStateList.valueOf(actionColor)
        contentDescription = activity.getString(R.string.update_transfer_title)
    }
    private val actionsRow = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
    private val notesSection = column().apply { visibility = View.GONE }
    private val notes = label("", 13f, palette.muted).apply { tag = "update-notes"; setTextIsSelectable(true) }
    private val details = label("", 13f, palette.muted).apply { tag = "update-notes-details"; setTextIsSelectable(true) }
    private val notesDetails = column().apply { visibility = View.GONE }
    private val check = button(R.string.update_check_action) { check() }.apply {
        tag = "update-check"
        background = styles.touch(palette.surface, radius = 8, border = palette.divider)
    }
    private val download = button(R.string.update_download_action, primary = true) { available?.let(::begin) }.apply { tag = "update-download" }
    private val ignore = button(R.string.update_ignore) {
        available?.let {
            preferences.set("version.ignored", it.version)
            renderUpdate()
            noticeChanged()
        }
    }.apply { tag = "update-ignore"; setTextColor(palette.muted) }
    private val install = button(R.string.update_install, primary = true) { install() }.apply { tag = "update-install" }
    private val cancel = button(R.string.update_cancel_action) { cancel() }.apply {
        tag = "update-cancel"; setTextColor(palette.muted)
    }
    private val notesToggle = disclosure(R.string.update_notes_expand, "update-notes-toggle", notesDetails, R.string.update_notes_collapse)

    init {
        NativeUpdateNotice.restore(activity)
        content.addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(column().apply {
                addView(label(activity.getString(R.string.app_name), 18f).apply {
                    setTypeface(null, Typeface.BOLD); isAccessibilityHeading = true
                })
                addView(label(activity.getString(R.string.update_current_version, info.versionName, info.longVersionCode.toString()), 13f, palette.muted).apply {
                    tag = "about-version"; setPadding(0, dp(4), 0, 0)
                })
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            addView(check, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6); bottomMargin = dp(12) })
        content.addView(status)
        content.addView(updateCard)
        updateCard.addView(releaseStatus)
        updateCard.addView(releaseVersion)
        updateCard.addView(transferStatus)
        updateCard.addView(progressBar, LinearLayout.LayoutParams(MATCH_PARENT, dp(12)).apply { topMargin = dp(6) })
        actionsRow.addView(column().apply {
            addView(download, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(install, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        actionsRow.addView(ignore, LinearLayout.LayoutParams(0, WRAP_CONTENT, .67f).apply { marginStart = dp(6) })
        actionsRow.addView(cancel, LinearLayout.LayoutParams(0, WRAP_CONTENT, .67f).apply { marginStart = dp(6) })
        updateCard.addView(actionsRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        updateCard.addView(notesSection, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        divider(notesSection)
        notesSection.addView(label(activity.getString(R.string.update_notes_heading)).apply {
            setTypeface(null, Typeface.BOLD); isAccessibilityHeading = true
            setPadding(0, dp(10), 0, dp(4))
        })
        notesSection.addView(notes)
        notesSection.addView(notesToggle)
        notesSection.addView(notesDetails)
        notesDetails.addView(details)
        notesDetails.addView(link(R.string.update_view_full_notes) { notesRelease?.let { open(it.url) } }.apply { tag = "update-release-page" })

        @Suppress("UseSwitchCompatOrMaterialCode")
        val autoCheck = Switch(activity).apply {
            tag = "update-auto-check"
            text = activity.getString(R.string.update_auto_check)
            isChecked = preferences.bool("version.autoCheck", true)
            setTextColor(palette.foreground)
            textSize = 15f
            minHeight = dp(52)
            setPadding(dp(4), dp(6), dp(4), dp(6))
            switchPadding = dp(8)
            thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(palette.primary, palette.muted))
            setOnCheckedChangeListener { _, value -> preferences.set("version.autoCheck", value) }
        }
        content.addView(autoCheck, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        divider(content)
        addProjectLinks()
        renderUpdate()
        work.launch { NativeUpdateNotice.release.collect(::showRelease) }
        work.launch { while (true) { refreshTransfer(); delay(500) } }
    }

    private fun addProjectLinks() {
        val project = column().apply { visibility = View.GONE }
        content.addView(disclosure(R.string.about_project_heading, "about-project-toggle", project))
        content.addView(project)
        project.addView(label(activity.getString(R.string.about_project_description), 13f, palette.muted).apply {
            setPadding(dp(4), 0, dp(4), dp(6))
        })
        project.addView(link(R.string.ui_bac19e2d086b) { open(NativeReleases.PAGE) })
        project.addView(link(R.string.ui_88e03b310fe2) { open("https://github.com/${NativeReleases.REPOSITORY}") })
        project.addView(link(R.string.ui_397b5581b4a9) { open("https://github.com/lyswhut/lx-music-mobile") })
        project.addView(link(R.string.ui_45a6d115fdfb) { open("https://lyswhut.github.io/lx-music-doc/mobile/faq") })
        project.addView(link(R.string.ui_31882138222f) { open("https://github.com/${NativeReleases.REPOSITORY}/issues") })
        project.addView(link(R.string.pact_title) { showPact(activity, work) })
        val license = label("").apply { tag = "about-license"; visibility = View.GONE; setTextIsSelectable(true) }
        project.addView(link(R.string.ui_038ad816c53f) {
            if (license.text.isEmpty()) {
                val onnxRuntimeVersion = activity.getString(R.string.onnx_runtime_version)
                val separationLicenses = listOf(
                    "ONNX Runtime $onnxRuntimeVersion — MIT\nhttps://github.com/microsoft/onnxruntime",
                    activity.assets.open("licenses/ONNX-Runtime-MIT.txt").bufferedReader().use { it.readText() },
                    "ONNX Runtime third-party notices\nhttps://cdn.jsdelivr.net/gh/microsoft/onnxruntime@v$onnxRuntimeVersion/ThirdPartyNotices.txt",
                    "MDX-Net — KUIELab\nhttps://github.com/kuielab/mdx-net",
                    activity.assets.open("licenses/Ultimate-Vocal-Remover-MIT.txt").bufferedReader().use { it.readText() },
                ).joinToString("\n\n")
                license.text = "LX Music — Apache License 2.0\n\n" + activity.assets.open("licenses/Apache-2.0.txt").use { it.readBytes().toString(Charsets.UTF_8) } +
                    "\n\nJAudiotagger 3.0.1 — LGPL 2.1 or later\nhttps://www.jthink.net/jaudiotagger/\nSource: https://repo.maven.apache.org/maven2/net/jthink/jaudiotagger/3.0.1/jaudiotagger-3.0.1-sources.jar\n\n" +
                    activity.assets.open("licenses/LGPL-2.1.txt").use { it.readBytes().toString(Charsets.UTF_8) } + "\n\nLAME — LGPL 2.0 or later\nhttps://github.com/lameproject/lame\n\n" + activity.assets.open("licenses/LAME-LGPL-2.0.txt").use { it.readBytes().toString(Charsets.UTF_8) } +
                    "\n\nZXing — Apache License 2.0\nhttps://github.com/zxing/zxing\n\n" + activity.assets.open("licenses/ZXing-APACHE-2.0.txt").use { it.readBytes().toString(Charsets.UTF_8) } +
                    "\n\n" + separationLicenses
            }
            license.isVisible = !license.isVisible
        })
        project.addView(license)
    }

    private fun showRelease(release: NativeRelease?) {
        available = release?.takeIf { NativeReleases.compare(it.version, info.versionName.orEmpty()) > 0 }
        if (check.isEnabled) showStatus(
            if (release != null && available == null) activity.getString(R.string.ui_cda525a300a1, release.version) else ""
        )
        renderUpdate()
    }

    private fun check() {
        check.isEnabled = false
        showStatus(activity.getString(R.string.ui_6b72c3d6855c))
        work.launch {
            try {
                val release = NativeUpdateNotice.checks(activity).check(manual = true)?.release
                check.isEnabled = true
                showRelease(release)
                if (release == null) showStatus(activity.getString(R.string.ui_ca985784214d))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { showStatus(activity.getString(R.string.ui_506c6f6ae493, e.localizedMessage.orEmpty())) }
            finally { check.isEnabled = true }
        }
    }

    private fun showStatus(message: String) {
        status.text = message
        status.isVisible = message.isNotBlank()
    }

    private fun renderNotes(release: NativeRelease?) {
        if (notesRelease == release) return
        notesRelease = release
        notesSection.isVisible = release != null
        setDisclosure(notesToggle, notesDetails, R.string.update_notes_expand, false)
        val preview = release?.let { UpdateNotes.preview(it.notes, summaryLimit = 3) }
        notes.text = preview?.summary?.ifBlank { activity.getString(R.string.ui_1c947644f8de) }.orEmpty()
        details.text = preview?.details.orEmpty()
        details.isVisible = details.text.isNotBlank()
    }

    private fun renderUpdate() {
        val snapshot = transferSnapshot
        val value = snapshot?.progress
        val active = value?.status in setOf(DownloadManager.STATUS_PENDING, DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PAUSED)
        val ready = value?.status == DownloadManager.STATUS_SUCCESSFUL
        val latest = available
        val canResume = value?.status == DownloadManager.STATUS_FAILED && value.current > 0 &&
            latest?.let(value.download::matches) == true
        val ignored = latest != null && latest.version == preferences.string("version.ignored", "")
        val version = if (active || ready) value?.download?.version else latest?.version ?: snapshot?.savedVersion
        val message = transferNotice ?: transferError ?: transferMessage(value, canResume, snapshot?.waitingForUnmetered == true)

        updateCard.isVisible = version != null || message.isNotBlank()
        releaseVersion.isVisible = version != null
        if (releaseVersion.text != version.orEmpty()) releaseVersion.text = version.orEmpty()
        val title = activity.getString(when {
            ready -> R.string.update_downloaded_title
            active -> R.string.update_in_progress_title
            ignored -> R.string.update_ignored_title
            latest != null -> R.string.update_available_title
            else -> R.string.update_transfer_title
        })
        if (releaseStatus.text != title) releaseStatus.text = title
        if (transferStatus.text != message) transferStatus.text = message
        transferStatus.isVisible = message.isNotBlank()

        val total = value?.total ?: 0
        val current = value?.current ?: 0
        val showProgress = value?.status == DownloadManager.STATUS_RUNNING || (active && current > 0 && total > 0)
        progressBar.isVisible = showProgress
        if (showProgress) {
            progressBar.isIndeterminate = total <= 0
            if (total > 0) progressBar.progress = (current.coerceIn(0, total) * 100 / total).toInt()
        }

        val downloadLabel = activity.getString(if (canResume) R.string.update_resume else R.string.update_download_action)
        if (download.text != downloadLabel) download.text = downloadLabel
        download.isVisible = latest?.apkUrl != null && !active && !ready
        download.isEnabled = !busy && (snapshot != null || transferError != null)
        install.isVisible = ready
        install.isEnabled = !busy
        ignore.isVisible = latest != null && !ignored && !active && !ready && snapshot?.savedVersion == null
        ignore.isEnabled = !busy && !ignored
        cancel.isVisible = snapshot?.savedVersion != null
        cancel.isEnabled = !busy
        val cancelLabel = activity.getString(if (active) R.string.update_cancel_action else R.string.update_clear_action)
        if (cancel.text != cancelLabel) cancel.text = cancelLabel
        actionsRow.isVisible = download.isVisible || install.isVisible || ignore.isVisible || cancel.isVisible
        renderNotes(latest?.takeIf { it.version == version })
    }

    private fun transferMessage(value: UpdateProgress?, canResume: Boolean, waitingForUnmetered: Boolean): String = when (value?.status) {
        DownloadManager.STATUS_SUCCESSFUL -> activity.getString(R.string.update_install_hint)
        DownloadManager.STATUS_FAILED -> if (canResume) activity.getString(R.string.update_saved_partial,
            Formatter.formatShortFileSize(activity, value.current)) else activity.getString(R.string.update_download_error, value.reason)
        DownloadManager.STATUS_RUNNING -> {
            val current = Formatter.formatShortFileSize(activity, value.current.coerceAtLeast(0))
            if (value.total > 0) activity.getString(R.string.update_progress, current, Formatter.formatShortFileSize(activity, value.total))
            else activity.getString(R.string.update_progress_unknown, current)
        }
        null -> ""
        else -> activity.getString(if (waitingForUnmetered) R.string.update_waiting_unmetered else R.string.update_waiting)
    }

    private fun begin(release: NativeRelease) {
        if (busy || networkDialog != null) return
        networkDialog = startDownloadWithMeteredConfirmation(preferences, activity.onMeteredNetwork(),
            confirm = { showUpdateMeteredDialog(activity, release, it) }
        ) { allowMetered -> startDownload(release, allowMetered) }
            ?.apply { setOnDismissListener { networkDialog = null } }
    }
    private fun startDownload(release: NativeRelease, allowMetered: Boolean) = transfer {
        withContext(Dispatchers.IO) { updates.start(release, allowMetered) }
    }
    private fun cancel() = transfer {
        withContext(Dispatchers.IO) { updates.cancel() }
        transferNotice = activity.getString(R.string.update_cancelled)
    }
    private fun install() = transfer {
        val current = withContext(Dispatchers.IO) { updates.saved() } ?: error(activity.getString(R.string.update_expired))
        transferNotice = activity.getString(R.string.update_verifying)
        renderUpdate()
        transferNotice = if (updates.install(activity, current)) null else activity.getString(R.string.update_install_permission)
    }

    private fun transfer(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        transferNotice = null
        transferRevision++
        renderUpdate()
        work.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { transferNotice = activity.getString(R.string.update_failed, e.localizedMessage.orEmpty()) }
            finally { busy = false; refreshTransfer(force = true) }
        }
    }

    private suspend fun refreshTransfer(force: Boolean = false) {
        if (busy) return
        val revision = transferRevision
        try {
            val snapshot = withContext(Dispatchers.IO) {
                val value = updates.progress()
                val waiting = value?.status in setOf(DownloadManager.STATUS_PENDING, DownloadManager.STATUS_PAUSED) &&
                    value?.download?.let { it.apkUrl != null && !it.allowMetered } == true
                val network = activity.getSystemService(ConnectivityManager::class.java)
                TransferSnapshot(value, value?.download?.version ?: updates.saved()?.version,
                    waiting && (network?.activeNetwork == null || network.isActiveNetworkMetered))
            }
            if (busy || revision != transferRevision) return
            if (!force && snapshot == transferSnapshot && transferError == null) return
            transferSnapshot = snapshot
            transferError = null
            renderUpdate()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (busy || revision != transferRevision) return
            transferError = activity.getString(R.string.update_failed, e.localizedMessage.orEmpty())
            renderUpdate()
        }
    }

    private fun open(url: String) { runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }
    private fun dp(value: Int) = styles.dp(value)
    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun divider(parent: LinearLayout) {
        parent.addView(View(activity).apply { setBackgroundColor(palette.divider) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)))
    }
    private fun label(value: String, size: Float = 14f, color: Int = palette.foreground) = styles.label(value, size, color).apply {
        setSingleLine(false); setHorizontallyScrolling(false)
        maxLines = Int.MAX_VALUE; ellipsize = null
        gravity = Gravity.TOP or Gravity.START
    }
    private fun button(title: Int, primary: Boolean = false, action: () -> Unit) = styles.button(activity.getString(title), primary, action).apply {
        setTextColor(if (primary) palette.surface else actionColor)
        setPadding(dp(10), dp(8), dp(10), dp(8))
        if (primary) background = styles.touch(actionColor, radius = 8)
    }
    private fun link(title: Int, action: () -> Unit) = button(title, action = action).apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(dp(4), paddingTop, dp(4), paddingBottom)
    }
    private fun disclosure(title: Int, key: String, panel: View, openTitle: Int = title) = link(title) {}.apply {
        tag = key
        setOnClickListener {
            val expand = !panel.isVisible
            setDisclosure(this, panel, if (expand) openTitle else title, expand)
        }
        setDisclosure(this, panel, title, false)
    }
    private fun setDisclosure(button: TextView, panel: View, title: Int, expanded: Boolean) {
        panel.isVisible = expanded
        button.isSelected = expanded
        button.text = activity.getString(title) + if (expanded) "  ⌄" else "  ›"
    }

    override fun close() { networkDialog?.dismiss(); work.cancel() }
}

internal fun diagnosticsContent(activity: Activity, scope: CoroutineScope, content: LinearLayout, export: () -> Unit) {
    val preferences = AppPreferences(activity); val log = DiagnosticLog(activity)
    listOf(R.string.ui_c7520af426a5 to DiagnosticLog.SYNC, R.string.ui_8a57b342c746 to DiagnosticLog.SOURCE).forEach { (label, key) ->
        content.addView(CheckBox(activity).apply {
            text = activity.getString(label); isChecked = preferences.bool(key)
            setOnCheckedChangeListener { _, value -> preferences.set(key, value) }
        })
    }
    val text = TextView(activity).apply { textSize = 12f; setTextIsSelectable(true); minLines = 4; tag = "diagnostics-content" }
    fun refresh() { scope.launch { text.text = log.read().ifBlank { activity.getString(R.string.ui_10fafbeaa7fd) } } }
    content.addView(Button(activity).apply { setText(R.string.ui_76420433f22d); setOnClickListener { export() } })
    content.addView(Button(activity).apply { setText(R.string.ui_1ef3de06b32e); setOnClickListener { scope.launch { log.clear(); refresh() } } })
    content.addView(text); refresh()
}
