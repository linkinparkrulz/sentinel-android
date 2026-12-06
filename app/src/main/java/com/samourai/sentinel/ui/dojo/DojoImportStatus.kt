package com.samourai.sentinel.ui.dojo

import com.samourai.sentinel.helpers.SafeJson

/**
 * What Dojo's `GET /xpub/:xpub/import/status` says about one public key.
 *
 * Dojo answers `{"status":"ok","data":{...}}` whether or not an import is
 * running; `data.import_in_progress` is the part that says which. While one
 * runs, `data.status` is `"rescan"` (walking the address chains) or
 * `"import"` (writing what it found to its database), and `data.hits` is the
 * number of transactions found so far.
 */
sealed class DojoImportStatus {
    /** No import of this key is running on the Dojo. */
    object Idle : DojoImportStatus()

    /** Walking the address chains. [found] transactions so far. */
    data class Scanning(val found: Int) : DojoImportStatus()

    /** The scan is over and [found] transactions are being saved. */
    data class Saving(val found: Int) : DojoImportStatus()

    /** The answer was missing, an error, or not in the shape above. */
    object Unknown : DojoImportStatus()
}

/** Dojo's error text when an import of the same key is already running. */
internal const val DOJO_IMPORT_OVERLAP = "Import in progress"

internal fun parseImportStatus(code: Int, body: String?): DojoImportStatus {
    if (code !in 200..299 || body.isNullOrBlank()) return DojoImportStatus.Unknown
    val json = try {
        SafeJson.parseObject(body)
    } catch (e: Exception) {
        return DojoImportStatus.Unknown
    }
    if (json.optString("status") != "ok") return DojoImportStatus.Unknown
    val data = json.optJSONObject("data") ?: return DojoImportStatus.Unknown
    if (!data.has("import_in_progress")) return DojoImportStatus.Unknown
    if (!data.optBoolean("import_in_progress", false)) return DojoImportStatus.Idle
    val found = data.optInt("hits", 0).coerceAtLeast(0)
    return if (data.optString("status") == "import") {
        DojoImportStatus.Saving(found)
    } else {
        DojoImportStatus.Scanning(found)
    }
}

/** How Dojo answered a rescan request (`POST /xpub`, `type=restore`). */
internal sealed class RescanAnswer {
    /** The scan ran to the end. */
    object Done : RescanAnswer()

    /** A scan of this key was already running, so Dojo did not start another. */
    object AlreadyRunning : RescanAnswer()

    /** Anything else. [reason] is Dojo's error text, or the HTTP code. */
    data class Rejected(val reason: String) : RescanAnswer()
}

internal fun classifyRescanAnswer(successful: Boolean, code: Int, body: String?): RescanAnswer {
    val json = try {
        if (body.isNullOrBlank()) null else SafeJson.parseObject(body)
    } catch (e: Exception) {
        null
    }
    if (successful && json?.optString("status") == "ok") return RescanAnswer.Done
    val error = json?.optString("error").orEmpty()
    if (error == DOJO_IMPORT_OVERLAP) return RescanAnswer.AlreadyRunning
    return RescanAnswer.Rejected(error.ifBlank { "HTTP $code" })
}

internal enum class ImportWait {
    /** Dojo reported no import running. */
    FINISHED,

    /** Still running when the wait ran out. */
    STILL_RUNNING,

    /** Too many answers in a row could not be read. */
    UNREADABLE,
}

/**
 * Polls [fetchStatus] until Dojo reports no import running, [maxWaitMillis]
 * has passed, or [maxUnreadable] answers in a row could not be read. Every
 * answer is passed to [onStatus] so the caller can show it.
 *
 * [fetchStatus] must not throw for an ordinary failure: it returns
 * [DojoImportStatus.Unknown] instead. [now] and [sleep] are parameters so the
 * loop can be tested without waiting.
 */
internal suspend fun waitForImportToFinish(
    fetchStatus: suspend () -> DojoImportStatus,
    onStatus: (DojoImportStatus) -> Unit,
    pollMillis: Long,
    maxWaitMillis: Long,
    maxUnreadable: Int,
    now: () -> Long,
    sleep: suspend (Long) -> Unit,
): ImportWait {
    val deadline = now() + maxWaitMillis
    var unreadable = 0
    while (true) {
        val status = fetchStatus()
        onStatus(status)
        when (status) {
            DojoImportStatus.Idle -> return ImportWait.FINISHED
            DojoImportStatus.Unknown -> {
                unreadable++
                if (unreadable >= maxUnreadable) return ImportWait.UNREADABLE
            }
            else -> unreadable = 0
        }
        if (now() + pollMillis > deadline) return ImportWait.STILL_RUNNING
        sleep(pollMillis)
    }
}
