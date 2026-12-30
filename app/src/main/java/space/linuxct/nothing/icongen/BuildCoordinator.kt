package space.linuxct.nothing.icongen

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.app.job.JobWorkItem
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.CancellationException

/** UI state and durable, coalesced requests. Only the job's single worker runs the pipeline. */
object BuildCoordinator {
    enum class Phase { IDLE, QUEUED, SCANNING, GENERATING, COMPILING, INSTALLING, WAITING_PERMISSION, WAITING_CONFIRMATION, DONE, FAILED, STOPPED }

    data class State(
        val phase: Phase = Phase.IDLE,
        val message: String = "",
        val percent: Int = 0,
        val detail: String? = null,
        val error: String? = null,
        val apkPath: String? = null,
        val startedAt: Long = 0L,
    ) {
        val isRunning: Boolean
            get() = phase == Phase.SCANNING || phase == Phase.GENERATING ||
                phase == Phase.COMPILING || phase == Phase.INSTALLING
    }

    @Volatile var state: State = State()
        private set
    private val listeners = java.util.concurrent.CopyOnWriteArraySet<(State) -> Unit>()
    private const val PREFS = "build_queue"
    private const val REQUESTED = "requested"
    private const val COMPLETED = "completed"
    private const val MANUAL = "manual"
    private const val CHANGED_PACKAGES = "changed_packages"
    private const val CANCELLATION = "cancellation_generation"
    private const val STOPPED_MESSAGE = "stopped_message"
    private const val DEFER_UNTIL = "defer_until"
    private const val FIRST_SETTLE_MS = 5_000L
    private const val BURST_SETTLE_MS = 30_000L
    // Android throttles silent updates of the same package for 30 seconds of uptime.
    private const val SILENT_INSTALL_COOLDOWN_MS = 31_000L
    private const val LAST_PACK_INSTALL_UPTIME = "last_pack_install_uptime"
    private var active: Cancellation? = null
    private var activePreparation: Cancellation? = null
    const val JOB_ID = 4401
    const val SETTLE_JOB_ID = 4404
    const val WARM_JOB_ID = 4410

    /** Captured before dispatch, so queued threads cannot escape a subsequent Stop. */
    class Cancellation internal constructor(
        private val context: Context,
        private val generation: Long,
        private val stopped: () -> Boolean,
    ) {
        @Volatile private var cancelled = false
        private var process: Process? = null

        fun checkpoint() {
            if (cancelled || stopped() || context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getLong(CANCELLATION, 0) != generation) {
                cancel()
                throw CancellationException("Icon pack generation stopped")
            }
        }

        @Synchronized fun cancel() {
            cancelled = true
            process?.destroyForcibly()
        }

        @Synchronized fun attach(process: Process) {
            try {
                checkpoint()
                this.process = process
            } catch (failure: CancellationException) {
                process.destroyForcibly()
                throw failure
            }
        }

        @Synchronized fun detach(process: Process) {
            if (this.process === process) this.process = null
        }

        /** Stop and irreversible submission have a single ordering point. */
        @Synchronized fun <T> commit(block: () -> T): T {
            checkpoint()
            return block()
        }

        private var installing = false

        /** Cancelling inside install() leaves the pack waiting for a manual Install tap, so only before it. */
        @Synchronized fun supersede(): Boolean {
            if (!installing) cancel()
            return !installing
        }

        @Synchronized fun beginInstall() {
            checkpoint()
            installing = true
        }

        fun update(block: (State) -> State) {
            synchronized(BuildCoordinator) {
                checkpoint()
                BuildCoordinator.update(block)
            }
        }
    }

    @Synchronized
    fun cancellation(context: Context, stopped: () -> Boolean = { false }): Cancellation =
        Cancellation(context.applicationContext,
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(CANCELLATION, 0), stopped)

    fun isStopped(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(STOPPED_MESSAGE)

    internal fun prepareManualInstall(context: Context, cancellation: Cancellation) {
        cancellation.update {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(STOPPED_MESSAGE).commit()
            State(phase = Phase.INSTALLING, message = "Preparing installation")
        }
    }

    fun addListener(listener: (State) -> Unit) {
        listeners.add(listener)
        listener(state)
    }
    fun removeListener(listener: (State) -> Unit) { listeners.remove(listener) }

    @Synchronized fun update(block: (State) -> State) {
        state = block(state)
        listeners.forEach { it(state) }
    }
    fun reset() { update { State() } }

    @Synchronized
    fun start(context: Context, trigger: String, changedPackages: Set<String> = emptySet()) {
        val automatic = trigger.startsWith("package:")
        if (automatic && (!OnboardingState.isComplete(context) || !autoUpdateEnabled(context))) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val next = prefs.getLong(REQUESTED, 0) + 1
        val now = System.currentTimeMillis()
        // Store updates install apps one by one. A change during the short wait or the build
        // means a burst: drop the build and wait for a longer quiet gap.
        val burst = automatic && (now < prefs.getLong(DEFER_UNTIL, 0) || active != null || state.isRunning)
        val settle = if (!automatic) 0L else if (burst) BURST_SETTLE_MS else FIRST_SETTLE_MS
        val editor = prefs.edit().putLong(REQUESTED, next).remove(STOPPED_MESSAGE)
        if (automatic) {
            // Warm preparation consumes dirty cache leases before comparison. Retain the
            // actual package events until the coalesced generation is acknowledged.
            val packages = prefs.getStringSet(CHANGED_PACKAGES, null).orEmpty() + changedPackages
            editor.putLong(DEFER_UNTIL, now + settle).putStringSet(CHANGED_PACKAGES, packages)
        } else editor.putLong(MANUAL, next).remove(DEFER_UNTIL)
        editor.commit()
        Log.d("BuildCoordinator", "Requested generation=$next trigger=$trigger settle=$settle")
        if (burst && active?.supersede() == true) {
            Log.d("BuildCoordinator", "Superseded running build; packages are still changing")
            IconPackBuildService.cancelProgress(context)
            update { State(phase = Phase.QUEUED, message = "Waiting for app updates to finish") }
        }
        if (!state.isRunning && state.phase != Phase.WAITING_PERMISSION && state.phase != Phase.WAITING_CONFIRMATION) {
            if (automatic) update { State(phase = Phase.QUEUED, message = "Waiting for app updates to finish") }
            else waitingForScheduler(context)
        }
        schedule(context)
    }

    /** A dispatched timer may be older than the latest package change; honor the saved deadline. */
    @Synchronized fun settled(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if ((!prefs.contains(DEFER_UNTIL) && !prefs.contains(LAST_PACK_INSTALL_UPTIME)) ||
            prefs.getLong(REQUESTED, 0) <= prefs.getLong(COMPLETED, 0)) return
        if (System.currentTimeMillis() >= prefs.getLong(DEFER_UNTIL, 0)) {
            prefs.edit().remove(DEFER_UNTIL).commit()
        }
        schedule(context)
    }

    fun stopAll(context: Context) {
        // Do not acquire the installer lock while holding the coordinator lock: installer
        // callbacks acknowledge requests in the opposite direction.
        synchronized(this) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs.edit().putLong(CANCELLATION, prefs.getLong(CANCELLATION, 0) + 1)
                .putLong(COMPLETED, prefs.getLong(REQUESTED, 0))
                .remove(CHANGED_PACKAGES).putString(STOPPED_MESSAGE, "All generation stopped").commit()
            active?.cancel()
            activePreparation?.cancel()
            DirtyIconQueue.discard(context)
            update { State(phase = Phase.STOPPED, message = "All generation stopped") }
            context.getSystemService(JobScheduler::class.java).run {
                cancel(JOB_ID); cancel(SETTLE_JOB_ID); cancel(WARM_JOB_ID)
            }
        }
        val message = IconPackInstaller.stopPending(context)
        synchronized(this) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (prefs.contains(STOPPED_MESSAGE)) {
                prefs.edit().putString(STOPPED_MESSAGE, message).commit()
                update { State(phase = Phase.STOPPED, message = message) }
            }
        }
        IconPackBuildService.cancelNotifications(context)
    }

    fun setAutoUpdateEnabled(context: Context, enabled: Boolean) {
        // A warm lease is independent of manual generation's cancellation generation.
        context.getSharedPreferences(PackageChangeReceiver.PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(PackageChangeReceiver.KEY_ENABLED, enabled).commit()
        synchronized(this) {
            activePreparation?.cancel()
            DirtyIconQueue.discard(context)
            context.getSystemService(JobScheduler::class.java).cancel(WARM_JOB_ID)
        }
        // Enabling is not an installation event. Consume changes made while disabled.
        PackageChangeMonitor.observeCurrent(context)
        if (enabled) PackageChangeMonitor.ensureScheduled(context)
        else context.getSystemService(JobScheduler::class.java).cancel(PackageChangeMonitor.JOB_ID)
    }

    @Synchronized fun completeRequest(context: Context, request: Long) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (request > prefs.getLong(COMPLETED, 0)) {
            val edit = prefs.edit().putLong(COMPLETED, request)
            if (request == prefs.getLong(REQUESTED, 0)) edit.remove(CHANGED_PACKAGES)
            edit.commit()
        }
        Log.d("BuildCoordinator", "Acknowledged generation=$request")
    }

    internal fun changedPackages(context: Context): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(CHANGED_PACKAGES, null).orEmpty()

    internal fun recordPackInstall(context: Context) {
        check(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(LAST_PACK_INSTALL_UPTIME, SystemClock.uptimeMillis()).commit()) {
            "Could not persist icon pack install cooldown"
        }
    }

    private fun delayBeforeBuild(prefs: android.content.SharedPreferences): Long {
        val uptime = SystemClock.uptimeMillis()
        val lastInstall = prefs.getLong(LAST_PACK_INSTALL_UPTIME, -1)
        val cooldown = if (lastInstall in 0..uptime) SILENT_INSTALL_COOLDOWN_MS - (uptime - lastInstall) else 0
        return maxOf(0, cooldown, prefs.getLong(DEFER_UNTIL, 0) - System.currentTimeMillis())
    }

    /** Always schedule from the durable deadline, including recovery and early worker delivery.
     *  Enqueue immediate work rather than replacing a running build; delayed work uses its own job. */
    private fun schedule(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val settleMs = delayBeforeBuild(prefs)
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val component = ComponentName(context, IconPackBuildJobService::class.java)
        val result = if (settleMs > 0) scheduler.schedule(JobInfo.Builder(SETTLE_JOB_ID, component)
            .setMinimumLatency(settleMs).setOverrideDeadline(settleMs).build())
        else scheduler.enqueue(JobInfo.Builder(JOB_ID, component).setOverrideDeadline(0).build(), JobWorkItem(Intent()))
        if (result != JobScheduler.RESULT_SUCCESS) update {
            it.copy(phase = Phase.FAILED, message = "Could not schedule icon pack update",
                error = "Android rejected the build job; open the app to retry")
        }
    }

    @Synchronized fun resumeQueued(context: Context) {
        if (!OnboardingState.isComplete(context)) return
        resumePreparation(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getLong(REQUESTED, 0) > prefs.getLong(COMPLETED, 0)) {
            if (!state.isRunning && state.phase != Phase.WAITING_PERMISSION && state.phase != Phase.WAITING_CONFIRMATION) {
                waitingForScheduler(context)
            }
            schedule(context)
        }
        else prefs.getString(STOPPED_MESSAGE, null)?.let { message ->
            update { State(phase = Phase.STOPPED, message = message) }
        }
    }

    @Synchronized
    fun waitingForScheduler(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.contains(STOPPED_MESSAGE) ||
            prefs.getLong(REQUESTED, 0) <= prefs.getLong(COMPLETED, 0)) return
        update { State(phase = Phase.QUEUED, message = "Queued — waiting for Android to permit generation") }
    }

    /** Acknowledge only a recoverable install or a verified match against the live pack. */
    fun runPending(context: Context, stopped: () -> Boolean) {
        if (stopped()) return
        IconPackInstaller.restoreState(context)
        if (!OnboardingState.isComplete(context)) return
        while (!stopped() && !IconPackInstaller.hasPendingOperation(context)) {
            val target: Long
            val automatic: Boolean
            val cancellation: Cancellation
            synchronized(this) {
                val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                target = prefs.getLong(REQUESTED, 0)
                if (target <= prefs.getLong(COMPLETED, 0)) return
                // Early delivery (including after deep sleep) must not skip the uptime cooldown.
                if (delayBeforeBuild(prefs) > 0) {
                    schedule(context)
                    return
                }
                // A manual request is a force-build until acknowledged, even when a later
                // package event supersedes its worker and becomes the new generation.
                automatic = prefs.getLong(MANUAL, 0) <= prefs.getLong(COMPLETED, 0)
                if (automatic && !autoUpdateEnabled(context)) {
                    completeRequest(context, target)
                    update { State() }
                    return
                }
                cancellation = BuildCoordinator.cancellation(context, stopped)
                active = cancellation
            }
            try {
                cancellation.checkpoint()
                if (!IconPackInstaller.beginBuild(context, cancellation)) return
                val sources = PackageChangeMonitor.identities(context)
                val fingerprint = PackageChangeMonitor.fingerprint(sources)
                cancellation.checkpoint()
                Log.d("BuildCoordinator", "Building generation=$target fingerprint=$fingerprint")
                when (val result = IconPackBuildService.build(context, cancellation, automatic, sources)) {
                    is IconPackBuildService.Outcome.Compiled -> {
                        cancellation.beginInstall()
                        IconPackInstaller.install(context, result.apk, target, fingerprint, cancellation)
                    }
                    is IconPackBuildService.Outcome.Unchanged -> {
                        // Same lock order as an install result. Stop and superseding requests must
                        // not race refresh scheduling, snapshot publication or the terminal state.
                        synchronized(IconPackInstaller) {
                            cancellation.update { previous ->
                                if (IconPackInstaller.refreshUnchanged(context, result.installedVersion, result.refresh)) {
                                    PackageChangeMonitor.installed(context, fingerprint)
                                    completeRequest(context, target)
                                    State(phase = Phase.DONE, message = "Your icon pack is up to date", percent = 100)
                                } else {
                                    // The pack disappeared or was replaced during comparison. The
                                    // unacknowledged request will be rebuilt against the new baseline.
                                    previous
                                }
                            }
                        }
                    }
                }
            } catch (_: CancellationException) {
                // Explicit Stop consumed the queue. Framework interruption leaves it durable
                // for redelivery, but neither path may publish stale failure/success state.
                if (stopped()) waitingForScheduler(context)
                return
            } catch (failure: Exception) {
                try {
                    cancellation.update {
                        completeRequest(context, target)
                        it.copy(phase = Phase.FAILED, message = "Icon pack update failed", error = failure.stackTraceToString())
                    }
                    cancellation.commit {
                        Log.e("BuildCoordinator", "Generation $target failed", failure)
                        IconPackBuildService.postResult(context, "Icon pack update failed",
                            failure.message ?: failure.javaClass.simpleName, IconPackBuildService.ResultKind.ERROR)
                    }
                } catch (_: CancellationException) { return }
            } finally {
                synchronized(this) { if (active === cancellation) active = null }
            }
        }
    }

    internal fun automationEnabled(context: Context): Boolean =
        OnboardingState.isComplete(context) && autoUpdateEnabled(context)

    /** An independent finite job can render during the build's persisted quiet period. */
    @Synchronized internal fun resumePreparation(context: Context) {
        if (!automationEnabled(context) || isStopped(context)) return
        val snapshot = DirtyIconQueue.snapshot(context)
        if (snapshot.entries.isEmpty()) return
        val scheduler = context.getSystemService(JobScheduler::class.java)
        scheduler.enqueue(JobInfo.Builder(WARM_JOB_ID,
            ComponentName(context, IconPackBuildJobService::class.java)).setOverrideDeadline(0).build(),
            JobWorkItem(Intent()))
        // Failure is recoverable: reconciliation/startup will see the same durable lease.
    }

    /** Called only by the process-wide worker; no rendering under monitor/UI locks. */
    internal fun runPreparation(
        context: Context,
        stopped: () -> Boolean,
        inventory: () -> Map<String, String> = { PackageChangeMonitor.identities(context) },
        prepare: (Set<String>, Cancellation) -> Unit = { packages, cancellation ->
            IconGeneratorEngine.warmPackages(context, packages, cancellation)
        },
    ) {
        val snapshot: DirtyIconQueue.Snapshot
        val cancellation: Cancellation
        synchronized(this) {
            if (stopped() || !automationEnabled(context) || isStopped(context)) return
            snapshot = DirtyIconQueue.snapshot(context)
            cancellation = BuildCoordinator.cancellation(context) {
                stopped() || !automationEnabled(context) || isStopped(context) ||
                    !DirtyIconQueue.isCurrent(context, snapshot)
            }
            activePreparation = cancellation
        }
        try {
            cancellation.checkpoint()
            for ((packageName, entries) in snapshot.entries.entries.groupBy { it.key.substringAfter(':') }) {
                cancellation.checkpoint()
                val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                // Once quiet has expired the final build fills misses; do not delay it with warming.
                if (System.currentTimeMillis() >= prefs.getLong(DEFER_UNTIL, 0)) break
                val before = inventory()
                val valid = entries.filter { before[it.key] == it.value.identity }.associate { it.toPair() }
                if (valid.isEmpty()) continue // Inaccessible profiles and missed updates stay durable.
                prepare(setOf(packageName), cancellation)
                cancellation.checkpoint()
                val after = inventory()
                cancellation.checkpoint()
                DirtyIconQueue.acknowledge(context, snapshot.copy(entries = valid), after)
            }
        } catch (_: CancellationException) {
            // Framework interruption retains leases; explicit Stop/off discards them itself.
        } finally {
            synchronized(this) {
                if (activePreparation === cancellation) activePreparation = null
            }
        }
    }

    private fun autoUpdateEnabled(context: Context): Boolean =
        context.getSharedPreferences(PackageChangeReceiver.PREFS, Context.MODE_PRIVATE)
            .getBoolean(PackageChangeReceiver.KEY_ENABLED, true)
}
