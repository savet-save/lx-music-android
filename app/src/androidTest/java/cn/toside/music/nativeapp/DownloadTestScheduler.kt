package cn.toside.music.nativeapp

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import cn.toside.music.nativeapp.data.MusicDownloadJob

/** CI exercises real loopback transfers without waiting for JobScheduler's batching policy. */
internal class DownloadTestScheduler(private val allowMetered: Boolean = true) {
    private val enabled = InstrumentationRegistry.getArguments().getString("runDownloadJobs") == "true"
    private var lastAttempt = 0L
    var diagnostics = "automatic scheduling"
        private set

    fun runIfEligible(ignoreBackoff: Boolean = false) {
        if (!enabled) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastAttempt < 1000) return
        lastAttempt = now
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val job = MusicDownloadJob.jobId(allowMetered)
        // The plain run command overrides timing delays while still requiring connectivity.
        val constraints = if (ignoreBackoff) "" else "-s "
        val descriptor = instrumentation.uiAutomation.executeShellCommand(
            "cmd jobscheduler run $constraints${instrumentation.targetContext.packageName} $job")
        diagnostics = ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText().trim() }
    }
}
