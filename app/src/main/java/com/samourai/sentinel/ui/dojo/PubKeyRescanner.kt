package com.samourai.sentinel.ui.dojo

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.repository.TransactionsRepository
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.util.apiScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * "Rescan Xpub" - asks the connected Dojo to re-run its restore import for a
 * set of public keys.
 *
 * Shared by every entry point (Settings, the collection overflow menu, and the
 * per-key options dialog) so the privacy warning and the wording are identical
 * wherever the user starts from.
 *
 * The underlying call is [ApiService.rescanPubKey], which both registers a key
 * the Dojo has never tracked and rescans one it already knows.
 */
object PubKeyRescanner {

    /** How often the elapsed time in the progress dialog is redrawn. */
    private const val ELAPSED_TICK_MILLIS = 1_000L

    /** First look at the Dojo's progress. A quick rescan is over before this. */
    private const val FIRST_STATUS_POLL_MILLIS = 5_000L

    /**
     * How often to ask the Dojo how far its scan has got. The answer is an
     * in-memory lookup on the Dojo and the polls share one connection.
     */
    private const val STATUS_POLL_MILLIS = 10_000L

    /**
     * After the rescan request times out, or finds a scan of the key already
     * running, how much longer to follow that scan before leaving it to run
     * on its own.
     */
    private val FOLLOW_UP_MAX_MILLIS = TimeUnit.MINUTES.toMillis(20)

    /** Unreadable status answers in a row before giving up on following. */
    private const val MAX_UNREADABLE_STATUS = 3

    private val apiService: ApiService by inject(ApiService::class.java)
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)
    private val transactionsRepository: TransactionsRepository by inject(TransactionsRepository::class.java)

    /**
     * Shows the privacy warning, then rescans [keys] if the user continues.
     *
     * [collectionIds] are refreshed from the server afterwards so a recovered
     * balance appears without the user having to pull to refresh.
     */
    fun confirmAndRescan(
        activity: AppCompatActivity,
        keys: List<PubKeyModel>,
        collectionIds: List<String> = emptyList()
    ) {
        if (!prefsUtil.isAPIEndpointEnabled()) {
            info(activity, activity.getString(R.string.rescan_xpub_no_dojo))
            return
        }
        if (keys.isEmpty()) {
            info(activity, activity.getString(R.string.rescan_xpub_no_keys))
            return
        }

        // Drop keys the Dojo has already rescanned in the last few minutes.
        // Done before the dialog, not after: offering Continue and then
        // refusing to do anything would read as a bug.
        val now = System.currentTimeMillis()
        val store = RescanCooldown.load(prefsUtil)
        val eligible = keys.filter { RescanCooldown.isAllowed(store, it.pubKey, now) }

        if (eligible.isEmpty()) {
            val wait = keys.minOf { RescanCooldown.remainingMillis(store, it.pubKey, now) }
            info(activity, cooldownBlockedText(activity, keys.size, wait))
            return
        }

        val skipped = keys.size - eligible.size
        val skippedWait = if (skipped == 0) 0L else keys
            .filterNot { RescanCooldown.isAllowed(store, it.pubKey, now) }
            .minOf { RescanCooldown.remainingMillis(store, it.pubKey, now) }

        MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.rescan_xpub_title))
            .setMessage(activity.getString(R.string.rescan_xpub_warning_message))
            .setPositiveButton(activity.getString(R.string.rescan_xpub_continue)) { _, _ ->
                rescan(activity, eligible, collectionIds, skipped, skippedWait)
            }
            .setNegativeButton(activity.getString(R.string.cancel), null)
            .show()
    }

    private fun rescan(
        activity: AppCompatActivity,
        keys: List<PubKeyModel>,
        collectionIds: List<String>,
        skipped: Int,
        skippedWait: Long
    ) {
        val startedAt = System.currentTimeMillis()
        val progress = MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.rescan_xpub_title))
            .setMessage(progressMessage(activity, ProgressView(1, keys.size), 0L))
            .setCancelable(false)
            // Hiding only closes the dialog. The work carries on and the
            // summary still appears when it ends.
            .setNegativeButton(activity.getString(R.string.rescan_xpub_hide), null)
            .show()

        // apiScope, not the activity scope: the Dojo keeps scanning regardless,
        // so cancelling on rotation would only discard the result.
        apiScope.launch {
            val tally = Tally()
            val view = AtomicReference(ProgressView(1, keys.size))
            val ticker = launch {
                while (isActive) {
                    setProgress(
                        activity,
                        progress,
                        progressMessage(activity, view.get(), System.currentTimeMillis() - startedAt)
                    )
                    delay(ELAPSED_TICK_MILLIS)
                }
            }

            try {
                // One client for every status poll of this rescan, so the
                // polls reuse a connection. Null when no client can be built
                // (Tor not ready); the rescan request then fails on its own.
                val statusClient = try {
                    apiService.importStatusClient()
                } catch (e: Exception) {
                    null
                } catch (e: ApiService.ApiNotConfigured) {
                    null
                }

                for ((index, key) in keys.withIndex()) {
                    view.set(ProgressView(index + 1, keys.size))
                    // A loose address has no import for Dojo to report on.
                    val canFollow = statusClient != null && key.type != AddressTypes.ADDRESS
                    val readStatus: suspend () -> DojoImportStatus =
                        { readImportStatus(statusClient, key) }

                    // Dojo reports no progress on the rescan request itself,
                    // only on the status route, so ask that while we wait.
                    val poller = if (canFollow) launch {
                        delay(FIRST_STATUS_POLL_MILLIS)
                        while (isActive) {
                            val status = readStatus()
                            view.set(view.get().copy(dojo = status))
                            delay(STATUS_POLL_MILLIS)
                        }
                    } else null

                    val answer: RescanAnswer? = try {
                        apiService.rescanPubKey(key.pubKey, key.type).use {
                            classifyRescanAnswer(it.isSuccessful, it.code, it.body?.string())
                        }
                    } catch (e: java.io.InterruptedIOException) {
                        // Covers OkHttp's callTimeout and socket timeouts alike.
                        // Dojo carries on after we stop waiting.
                        null
                    } catch (e: ApiService.ApiNotConfigured) {
                        // No client can be built: Tor is not ready, or the Dojo
                        // was unpaired. Every later key would fail the same way.
                        tally.notReached = keys.size - index
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.e(e, "Rescan failed for ${key.label}")
                        RescanAnswer.Rejected(e.message ?: e.toString())
                    } finally {
                        // Join, not just cancel: the poller runs on another
                        // thread and could otherwise write its view after the
                        // one set below.
                        poller?.cancelAndJoin()
                    }

                    when (answer) {
                        RescanAnswer.Done -> {
                            tally.succeeded++
                            startCooldown(key)
                        }
                        is RescanAnswer.Rejected ->
                            tally.failures += "${key.label}: ${answer.reason}"
                        RescanAnswer.AlreadyRunning, null -> {
                            // Timed out, or a scan of this key was already
                            // running. Either way the Dojo is scanning it now,
                            // which is exactly the case the cooldown exists for.
                            startCooldown(key)
                            val joined = answer == RescanAnswer.AlreadyRunning
                            view.set(
                                view.get().copy(
                                    waiting = if (joined) Waiting.JOINED else Waiting.AFTER_TIMEOUT
                                )
                            )
                            val outcome = if (canFollow) {
                                waitForImportToFinish(
                                    fetchStatus = readStatus,
                                    onStatus = { status -> view.set(view.get().copy(dojo = status)) },
                                    pollMillis = STATUS_POLL_MILLIS,
                                    maxWaitMillis = FOLLOW_UP_MAX_MILLIS,
                                    maxUnreadable = MAX_UNREADABLE_STATUS,
                                    now = System::currentTimeMillis,
                                    sleep = { delay(it) },
                                )
                            } else {
                                ImportWait.UNREADABLE
                            }
                            if (outcome == ImportWait.FINISHED) {
                                tally.succeeded++
                                if (joined) tally.joined++
                            } else {
                                tally.stillRunning++
                            }
                        }
                    }
                }

                // Still inside the ticker's scope: refreshing over Tor can take
                // a while too, and a frozen clock would look like a hang.
                if (tally.succeeded > 0) {
                    collectionIds.forEach { id ->
                        try {
                            transactionsRepository.fetchFromServer(id)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Timber.e(e, "Could not refresh collection $id after rescan")
                        } catch (e: ApiService.ApiNotConfigured) {
                            Timber.e("Could not refresh collection $id after rescan: no endpoint")
                        }
                    }
                }
            } finally {
                ticker.cancel()
            }

            withContext(Dispatchers.Main) {
                if (activity.isFinishing || activity.isDestroyed) return@withContext
                progress.dismiss()
                MaterialAlertDialogBuilder(activity)
                    .setTitle(activity.getString(R.string.rescan_xpub_title))
                    .setMessage(summary(activity, keys.size, tally, skipped, skippedWait))
                    .setPositiveButton(activity.getString(R.string.ok)) { d, _ -> d.dismiss() }
                    .show()
            }
        }
    }

    /**
     * Dojo's progress on [key], or [DojoImportStatus.Unknown] when it cannot
     * be had. Never throws except for cancellation, so a poll that fails
     * cannot end the rescan it is reporting on.
     */
    private suspend fun readImportStatus(client: OkHttpClient?, key: PubKeyModel): DojoImportStatus {
        if (client == null) return DojoImportStatus.Unknown
        return try {
            apiService.getImportStatus(client, key.pubKey)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DojoImportStatus.Unknown
        } catch (e: ApiService.ApiNotConfigured) {
            DojoImportStatus.Unknown
        }
    }

    private suspend fun setProgress(
        activity: AppCompatActivity,
        dialog: AlertDialog,
        text: String
    ) = withContext(Dispatchers.Main) {
        if (!activity.isFinishing && !activity.isDestroyed) {
            dialog.setMessage(text)
        }
    }

    private fun progressText(activity: AppCompatActivity, current: Int, total: Int): String =
        if (total == 1)
            activity.getString(R.string.rescan_xpub_progress)
        else
            activity.getString(R.string.rescan_xpub_progress_multi, current, total)

    private fun progressMessage(
        activity: AppCompatActivity,
        view: ProgressView,
        elapsedMillis: Long
    ): String {
        val lines = mutableListOf(
            when (view.waiting) {
                Waiting.NO -> progressText(activity, view.current, view.total)
                Waiting.AFTER_TIMEOUT -> activity.getString(R.string.rescan_xpub_progress_waiting)
                Waiting.JOINED -> activity.getString(R.string.rescan_xpub_progress_joined)
            }
        )
        when (val dojo = view.dojo) {
            is DojoImportStatus.Scanning ->
                lines += activity.getString(R.string.rescan_xpub_status_scanning, dojo.found)
            is DojoImportStatus.Saving ->
                lines += activity.getString(R.string.rescan_xpub_status_saving, dojo.found)
            else -> Unit
        }
        lines += activity.getString(R.string.rescan_xpub_elapsed, formatElapsed(elapsedMillis))
        return lines.joinToString("\n\n")
    }

    /** Why the dialog is waiting, when it is no longer the rescan request itself. */
    private enum class Waiting { NO, AFTER_TIMEOUT, JOINED }

    /** What the progress dialog shows. [dojo] is the latest status poll, if any. */
    private data class ProgressView(
        val current: Int,
        val total: Int,
        val waiting: Waiting = Waiting.NO,
        val dojo: DojoImportStatus? = null,
    )

    /** Results of one rescan run. Only ever touched by the run's own coroutine. */
    private class Tally {
        var succeeded = 0
        var joined = 0
        var stillRunning = 0
        var notReached = 0
        val failures = mutableListOf<String>()
    }

    /**
     * Marks [key] as rescanned.
     *
     * Only called where the Dojo actually took the work on - a successful
     * import, or a client-side timeout, which means it is still scanning. An
     * outright failure deliberately does not start a cooldown: a rejected
     * xpub or an expired token is worth retrying, and locking the user out for
     * fifteen minutes over it would punish the wrong case.
     */
    private fun startCooldown(key: PubKeyModel) {
        try {
            val store = RescanCooldown.load(prefsUtil)
            RescanCooldown.save(
                prefsUtil,
                RescanCooldown.record(store, key.pubKey, System.currentTimeMillis())
            )
        } catch (e: Exception) {
            // Bookkeeping must never fail the rescan the user asked for.
            Timber.e(e, "Could not record rescan cooldown for ${key.label}")
        }
    }

    /** "14 minutes" / "1 minute" / "less than a minute". */
    private fun waitText(activity: AppCompatActivity, millis: Long): String {
        val minutes = Math.ceil(millis / 60_000.0).toInt()
        return when {
            minutes <= 0 -> activity.getString(R.string.rescan_xpub_cooldown_soon)
            minutes == 1 -> activity.getString(R.string.rescan_xpub_cooldown_one_minute)
            else -> activity.getString(R.string.rescan_xpub_cooldown_minutes, minutes)
        }
    }

    private fun cooldownBlockedText(
        activity: AppCompatActivity,
        total: Int,
        wait: Long
    ): String = if (total == 1)
        activity.getString(R.string.rescan_xpub_cooldown_blocked, waitText(activity, wait))
    else
        activity.getString(
            R.string.rescan_xpub_cooldown_blocked_multi, total, waitText(activity, wait)
        )

    private fun summary(
        activity: AppCompatActivity,
        total: Int,
        tally: Tally,
        skipped: Int,
        skippedWait: Long
    ): String {
        val lines = mutableListOf<String>()
        if (tally.succeeded > 0) {
            lines += if (tally.succeeded == total)
                activity.getString(R.string.rescan_xpub_done)
            else
                activity.getString(R.string.rescan_xpub_done_partial, tally.succeeded, total)
        }
        if (tally.joined > 0) {
            lines += activity.getString(R.string.rescan_xpub_joined, tally.joined)
        }
        if (tally.stillRunning > 0) {
            lines += activity.getString(R.string.rescan_xpub_still_running)
        }
        if (tally.failures.isNotEmpty()) {
            lines += activity.getString(R.string.rescan_xpub_failed, tally.failures.joinToString("\n"))
        }
        if (tally.notReached > 0) {
            lines += activity.getString(R.string.rescan_xpub_no_connection, tally.notReached)
        }
        if (skipped > 0) {
            lines += activity.getString(
                R.string.rescan_xpub_cooldown_skipped, skipped, waitText(activity, skippedWait)
            )
        }
        return lines.joinToString("\n\n")
    }

    private fun info(activity: AppCompatActivity, message: String) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.rescan_xpub_title))
            .setMessage(message)
            .setPositiveButton(activity.getString(R.string.ok)) { d, _ -> d.dismiss() }
            .show()
    }
}

/**
 * "m:ss" for a wait of [millis], e.g. "0:07" or "12:30". A rescan is cut off at
 * ten minutes, so an hours field is never needed; a longer wait just keeps
 * counting minutes. A negative value (a clock that moved backwards) reads as
 * zero.
 */
internal fun formatElapsed(millis: Long): String {
    val totalSeconds = (millis.coerceAtLeast(0L)) / 1_000L
    return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}
