package com.trevornk.ramblr

import android.app.Notification
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.Looper
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Runs [ModelDownloader.download] as WorkManager work instead of a bare
 * `Thread` bound to an Activity. WorkManager persists the request, so it
 * survives Activity recreation and (short of the OS reclaiming the whole
 * process) app backgrounding, and [enqueue] uses a name unique per model
 * archive so a second tap while one is already pending/running is a no-op
 * at the WorkManager level, not just in the UI.
 */
class ModelDownloadWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {

    override fun doWork(): Result {
        val archive = inputData.getString(KEY_ARCHIVE)
            ?: return Result.failure(errorData("Missing archive name"))
        val model = (MODEL_CATALOG + STREAMING_MODEL_CATALOG + LOCAL_CLEANUP_MODEL_CATALOG + VAD_MODEL_CATALOG).firstOrNull { it.archive == archive }
            ?: return Result.failure(errorData("Unknown model: $archive"))
        val access = ModelDownloadAccess.forArchive(archive)
        val generation = inputData.getString(KEY_GENERATION)
        val cancelled = { isStopped || access.isCancelled(generation) }
        return access.exclusive {
            if (cancelled()) Result.failure() else download(model, access, cancelled)
        }
    }

    private fun download(model: Model, access: ModelDownloadAccess, cancelled: () -> Boolean): Result {
        val archive = model.archive
        DownloadNotifications.ensureChannel(applicationContext)
        var lastNotifiedPercent = -100
        var lastProgressPercent = -100
        var failure: DownloadState.Error? = null
        ModelDownloader.download(applicationContext, model, isCancelled = cancelled, publish = { rename ->
            access.publish(cancelled, rename)
        }) { state ->
            when (state) {
                is DownloadState.Downloading -> {
                    val percent = (state.progress * 100).toInt().coerceIn(0, 100)
                    // Same 5%-step throttle the notification uses (#86): unthrottled, this was
                    // one Room write per 16 KB chunk (~29k writes for a 465 MB model).
                    if (DownloadNotifications.shouldPostUpdate(lastProgressPercent, percent)) {
                        lastProgressPercent = percent
                        setProgressAsync(
                            Data.Builder()
                                .putString(KEY_PHASE, PHASE_DOWNLOADING)
                                .putFloat(KEY_PROGRESS, state.progress)
                                .build()
                        )
                    }
                    if (DownloadNotifications.shouldPostUpdate(lastNotifiedPercent, percent)) {
                        lastNotifiedPercent = percent
                        postForeground(archive, DownloadNotifications.progress(applicationContext, model.name, percent))
                    }
                }
                is DownloadState.Extracting -> {
                    setProgressAsync(Data.Builder().putString(KEY_PHASE, PHASE_EXTRACTING).build())
                    postForeground(archive, DownloadNotifications.extracting(applicationContext, model.name))
                }
                is DownloadState.Done -> {}
                is DownloadState.Error -> failure = state
            }
        }

        // A user-cancelled download surfaces as a terminal DownloadCancelledException; WorkManager
        // has already marked the work CANCELLED, so return quietly without a failure notification.
        if (cancelled()) return Result.failure()

        val failed = failure ?: run {
            DownloadNotifications.postSuccess(applicationContext, archive, model.name)
            if (model.isLocalCleanup) {
                // A re-download replaces the GGUF in place, but LocalCleanupModelHolder still holds
                // an mmap of the previous file keyed by the (unchanged) path and would serve stale
                // weights until the 5-minute idle unload. Drop the held instance so the next cleanup
                // loads the freshly downloaded file (L9).
                LocalCleanupModelHolder.releaseAsync()
            }
            notifyServiceModelReady(archive)
            return Result.success()
        }

        // Transient network trouble is exactly what WorkManager's backoff exists to absorb
        // (#86) -- and the resume support keeps the bytes already on disk, so a retry is cheap.
        // Terminal failures (checksum mismatch, not enough space, catalog bugs) fail fast with
        // a notification as before. Retries stay silent: the foreground notification simply
        // reappears when the next attempt starts.
        if (shouldRetry(failed.cause, runAttemptCount)) {
            // WorkManager reports a backing-off retry as plain ENQUEUED, which the UI used to
            // render as "Starting download..." forever -- carry the reason along (#368).
            setProgressAsync(
                Data.Builder()
                    .putString(KEY_PHASE, PHASE_RETRYING)
                    .putString(KEY_ERROR, failed.message.take(RETRY_MESSAGE_MAX_CHARS))
                    .putInt(KEY_ATTEMPT, runAttemptCount + 1)
                    .putInt(KEY_MAX_ATTEMPTS, MAX_ATTEMPTS)
                    .build()
            )
            return Result.retry()
        }
        DownloadNotifications.postFailure(applicationContext, archive, model.name, failed.message)
        return Result.failure(errorData(failed.message))
    }

    /** Promotes this Worker to a foreground service showing [notification], so a download that
     *  outlives MainActivity being on-screen still stays visible (see [DownloadNotifications]).
     *  Never allowed to fail [doWork]: a missing POST_NOTIFICATIONS grant (or any other
     *  notification-layer error) just means the download proceeds without one, exactly as it did
     *  before this change. */
    private fun postForeground(archive: String, notification: Notification) {
        try {
            setForegroundAsync(
                ForegroundInfo(
                    DownloadNotifications.notificationId(archive),
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            )
        } catch (_: Exception) {
        }
    }

    private fun errorData(message: String) = Data.Builder().putString(KEY_ERROR, message).build()

    /**
     * Tell each currently running dictation surface to load a model that just finished downloading
     * (#H5, #143). Both hosts re-read selected-model prefs, so this changes no user selection.
     * The IME bridge submits into its generation-gated native queue and is a no-op when no IME is
     * active. LOCAL_CLEANUP and VAD remain on-demand and therefore need no native reload.
     */
    private fun notifyServiceModelReady(archive: String) {
        val reloadKind = reloadKindFor(archive) ?: return
        WhisperAccessibilityService.instance?.let { service ->
            when (reloadKind) {
                ModelReloadKind.TRANSCRIPTION -> service.reloadModel()
                ModelReloadKind.STREAMING -> service.reloadStreamingModel()
                ModelReloadKind.LOCAL_CLEANUP, ModelReloadKind.VAD -> {}
            }
        }
        ProcessActiveImeModelReadyReload.notifyModelReady(reloadKind)
    }

    /** Which running-service reload a freshly-downloaded model needs, keyed by which catalog it's
     *  in. TRANSCRIPTION and STREAMING are held in native slots that must be reloaded;
     *  LOCAL_CLEANUP and VAD are loaded on demand by path so they need none. */
    enum class ModelReloadKind { TRANSCRIPTION, STREAMING, LOCAL_CLEANUP, VAD }

    companion object {
        const val KEY_ARCHIVE = "archive"
        private const val KEY_GENERATION = "model_download_generation"
        const val KEY_PHASE = "phase"
        const val KEY_PROGRESS = "progress"
        const val KEY_ERROR = "error"
        const val PHASE_DOWNLOADING = "downloading"
        const val PHASE_EXTRACTING = "extracting"
        const val PHASE_RETRYING = "retrying"
        const val KEY_ATTEMPT = "attempt"
        const val KEY_MAX_ATTEMPTS = "max_attempts"
        const val RETRY_MESSAGE_MAX_CHARS = 120

        /** "Retrying (2 of 3): <message>" -- the message is trimmed, capped and omitted if blank. */
        fun retryStatusText(attempt: Int, max: Int, message: String?): String {
            val head = "Retrying ($attempt of $max)"
            val msg = message?.trim().orEmpty().take(RETRY_MESSAGE_MAX_CHARS)
            return if (msg.isEmpty()) head else "$head: $msg"
        }

        /** The retry line for a work row, or null unless it is an ENQUEUED job that reported
         *  [PHASE_RETRYING] progress. */
        fun retryStatusFor(state: WorkInfo.State, progress: Data): String? {
            if (state != WorkInfo.State.ENQUEUED) return null
            if (progress.getString(KEY_PHASE) != PHASE_RETRYING) return null
            return retryStatusText(
                progress.getInt(KEY_ATTEMPT, 1),
                progress.getInt(KEY_MAX_ATTEMPTS, MAX_ATTEMPTS),
                progress.getString(KEY_ERROR),
            )
        }

        /** WorkManager coalesces requests with KEEP. [ModelDownloadAccess] serializes disk writes. */
        fun workName(archive: String): String = "model-download:$archive"

        /** True if [state] represents a download already in flight for a model row.
         *  Used by the UI to skip re-enqueuing (WorkManager's KEEP policy would
         *  ignore it anyway) and to keep a stray tap from resetting live progress. */
        fun isInFlight(state: WorkInfo.State?): Boolean =
            state == WorkInfo.State.ENQUEUED || state == WorkInfo.State.RUNNING

        /** Which running-service reload (if any) a freshly-downloaded [archive] needs (#H5),
         *  determined by which catalog owns it. Streaming and local-cleanup catalogs are checked
         *  first since their archive names are disjoint from the offline catalog; an unknown
         *  archive returns null (nothing to reload). */
        fun reloadKindFor(archive: String): ModelReloadKind? = when {
            STREAMING_MODEL_CATALOG.any { it.archive == archive } -> ModelReloadKind.STREAMING
            LOCAL_CLEANUP_MODEL_CATALOG.any { it.archive == archive } -> ModelReloadKind.LOCAL_CLEANUP
            VAD_MODEL_CATALOG.any { it.archive == archive } -> ModelReloadKind.VAD
            MODEL_CATALOG.any { it.archive == archive } -> ModelReloadKind.TRANSCRIPTION
            else -> null
        }

        /** Give up after this many attempts of a transient failure -- bounded so a
         *  persistently-broken URL (404 reads as an IOException) can't retry forever (#86). */
        const val MAX_ATTEMPTS = 3

        /**
         * Pure retry classification (#86): retry only transient, IO-shaped failures, and only
         * while attempts remain. [ChecksumMismatchException] (complete-but-wrong bytes) and
         * [NotEnoughSpaceException] are terminal IOExceptions; anything non-IO (catalog bugs,
         * traversal rejection) is terminal by definition. [runAttemptCount] is 0-based on the
         * first attempt, matching WorkManager's Worker.getRunAttemptCount.
         */
        fun shouldRetry(cause: Exception?, runAttemptCount: Int): Boolean {
            if (runAttemptCount >= MAX_ATTEMPTS - 1) return false
            return when (cause) {
                // DownloadCancelledException is terminal: a user cancel must not be retried by the
                // backoff (L10). ChecksumMismatch/NotEnoughSpace are terminal for their own reasons.
                is DownloadCancelledException, is ChecksumMismatchException, is NotEnoughSpaceException,
                is ModelInstallException -> false
                is IOException -> true
                else -> false
            }
        }

        /**
         * Enqueues a download, refusing any model whose license the user hasn't accepted.
         *
         * The guard lives here rather than in each caller because this is the single chokepoint
         * every download path funnels through (onboarding, the transcription/cleanup pickers, and
         * the auto-download-on-feature-enable paths). Enforcing at the call sites instead would
         * mean the policy holds only as long as every future caller remembers it -- exactly the
         * kind of "one missed branch reintroduces the violation" gap that made the non-free
         * default model downloadable in a single onboarding tap in the first place.
         *
         * Returns false (and enqueues nothing) when consent is required but absent, so a caller
         * can show the license prompt and re-enqueue. Callers that legitimately can't prompt
         * simply don't download, which is the safe direction to fail.
         * Requests during explicit removal are coalesced away until removal finishes.
         */
        fun enqueue(ctx: Context, model: Model): Boolean {
            if (!ModelLicenseConsent.canDownload(ctx, model)) return false
            ModelDownloadAccess.forArchive(model.archive).enqueue { generation ->
                val request = OneTimeWorkRequestBuilder<ModelDownloadWorker>()
                    .setInputData(Data.Builder().putString(KEY_ARCHIVE, model.archive)
                        .putString(KEY_GENERATION, generation).build())
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                    .build()
                WorkManager.getInstance(ctx)
                    .enqueueUniqueWork(workName(model.archive), ExistingWorkPolicy.KEEP, request)
            }
            return true
        }

        /** Cancels in-flight and queued attempts while keeping staged bytes for the next request. */
        fun cancel(ctx: Context, model: Model) {
            ModelDownloadAccess.forArchive(model.archive).cancel {
                WorkManager.getInstance(ctx).cancelUniqueWork(workName(model.archive))
            }
        }

        internal fun isRemoving(model: Model): Boolean = ModelDownloadAccess.forArchive(model.archive).removing

        /** Fence existing work immediately, then wait for durable cancellation and disk access
         *  off the main thread. Deliver settings updates on the main thread. */
        fun remove(ctx: Context, model: Model, onComplete: (kotlin.Result<Unit>) -> Unit) {
            val access = ModelDownloadAccess.forArchive(model.archive)
            if (!access.beginRemoval()) return
            val app = ctx.applicationContext
            thread {
                val result = runCatching {
                    WorkManager.getInstance(app).cancelUniqueWork(workName(model.archive)).result.get()
                    access.exclusive { ModelDownloader.delete(app, model) }
                }
                Handler(Looper.getMainLooper()).post {
                    access.endRemoval()
                    onComplete(result)
                }
            }
        }
    }
}
