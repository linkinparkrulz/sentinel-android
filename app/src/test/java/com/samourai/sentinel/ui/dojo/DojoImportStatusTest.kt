package com.samourai.sentinel.ui.dojo

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Bodies are the shapes Dojo's HttpServer produces: sendOkData wraps every
 * answer as {"status":"ok","data":...}, and sendError as
 * {"status":"error","error":"..."} with HTTP 400.
 */
class DojoImportStatusTest {

    // ---- parseImportStatus ----

    @Test
    fun idleWhenNoImportIsRunning() {
        val body = """{"status":"ok","data":{"import_in_progress":false}}"""
        assertEquals(DojoImportStatus.Idle, parseImportStatus(200, body))
    }

    @Test
    fun scanningCarriesTheHitsSoFar() {
        val body = """{"status":"ok","data":{"import_in_progress":true,"status":"rescan","hits":12}}"""
        assertEquals(DojoImportStatus.Scanning(12), parseImportStatus(200, body))
    }

    @Test
    fun savingOnceTheScanIsOver() {
        val body = """{"status":"ok","data":{"import_in_progress":true,"status":"import","hits":340}}"""
        assertEquals(DojoImportStatus.Saving(340), parseImportStatus(200, body))
    }

    @Test
    fun anUnknownPhaseIsStillAScan() {
        val body = """{"status":"ok","data":{"import_in_progress":true,"status":"later","hits":3}}"""
        assertEquals(DojoImportStatus.Scanning(3), parseImportStatus(200, body))
    }

    @Test
    fun missingOrNegativeHitsReadAsZero() {
        val noHits = """{"status":"ok","data":{"import_in_progress":true,"status":"rescan"}}"""
        val negative = """{"status":"ok","data":{"import_in_progress":true,"status":"rescan","hits":-4}}"""
        assertEquals(DojoImportStatus.Scanning(0), parseImportStatus(200, noHits))
        assertEquals(DojoImportStatus.Scanning(0), parseImportStatus(200, negative))
    }

    @Test
    fun aBareOkIsNotProofOfIdle() {
        // "status":"ok" is on every answer, running or not. Without the
        // import_in_progress field nothing is known.
        assertEquals(DojoImportStatus.Unknown, parseImportStatus(200, """{"status":"ok"}"""))
        assertEquals(DojoImportStatus.Unknown, parseImportStatus(200, """{"status":"ok","data":{}}"""))
    }

    @Test
    fun errorsAndJunkAreUnknown() {
        assertEquals(DojoImportStatus.Unknown, parseImportStatus(400, """{"status":"error","error":"Invalid xpub"}"""))
        assertEquals(DojoImportStatus.Unknown, parseImportStatus(200, """{"status":"error","error":"x"}"""))
        assertEquals(DojoImportStatus.Unknown, parseImportStatus(401, null))
        assertEquals(DojoImportStatus.Unknown, parseImportStatus(200, ""))
        assertEquals(DojoImportStatus.Unknown, parseImportStatus(200, "<html>bad gateway</html>"))
        // A 5xx is not read even when its body looks healthy.
        assertEquals(
            DojoImportStatus.Unknown,
            parseImportStatus(502, """{"status":"ok","data":{"import_in_progress":false}}""")
        )
    }

    // ---- classifyRescanAnswer ----

    @Test
    fun okIsDone() {
        assertEquals(RescanAnswer.Done, classifyRescanAnswer(true, 200, """{"status":"ok"}"""))
    }

    @Test
    fun overlapIsAlreadyRunning() {
        val body = """{"status":"error","error":"Import in progress"}"""
        assertEquals(RescanAnswer.AlreadyRunning, classifyRescanAnswer(false, 400, body))
    }

    @Test
    fun otherDojoErrorsAreRejectedWithTheirText() {
        val body = """{"status":"error","error":"Invalid xpub"}"""
        assertEquals(RescanAnswer.Rejected("Invalid xpub"), classifyRescanAnswer(false, 400, body))
    }

    @Test
    fun withoutAnErrorTextTheCodeIsTheReason() {
        assertEquals(RescanAnswer.Rejected("HTTP 502"), classifyRescanAnswer(false, 502, null))
        assertEquals(RescanAnswer.Rejected("HTTP 502"), classifyRescanAnswer(false, 502, "<html/>"))
        assertEquals(RescanAnswer.Rejected("HTTP 200"), classifyRescanAnswer(true, 200, "{}"))
    }

    @Test
    fun okOnAFailedResponseIsNotDone() {
        assertEquals(RescanAnswer.Rejected("HTTP 500"), classifyRescanAnswer(false, 500, """{"status":"ok"}"""))
    }

    // ---- waitForImportToFinish ----

    /** A fake Dojo answering from [answers] in order, on a virtual clock. */
    private class Script(vararg answers: DojoImportStatus) {
        private val queue = ArrayDeque(answers.toList())
        var clock = 0L
        var polls = 0
        val seen = mutableListOf<DojoImportStatus>()

        suspend fun run(maxWaitMillis: Long = 60_000L, maxUnreadable: Int = 3): ImportWait =
            waitForImportToFinish(
                fetchStatus = { polls++; queue.removeFirstOrNull() ?: DojoImportStatus.Scanning(0) },
                onStatus = { seen += it },
                pollMillis = 10_000L,
                maxWaitMillis = maxWaitMillis,
                maxUnreadable = maxUnreadable,
                now = { clock },
                sleep = { clock += it },
            )
    }

    @Test
    fun finishesWhenTheDojoGoesIdle() = runBlocking {
        val script = Script(
            DojoImportStatus.Scanning(1),
            DojoImportStatus.Scanning(5),
            DojoImportStatus.Saving(5),
            DojoImportStatus.Idle,
        )
        assertEquals(ImportWait.FINISHED, script.run())
        assertEquals(4, script.polls)
        assertEquals(DojoImportStatus.Idle, script.seen.last())
    }

    @Test
    fun idleOnTheFirstLookFinishesAtOnce() = runBlocking {
        val script = Script(DojoImportStatus.Idle)
        assertEquals(ImportWait.FINISHED, script.run())
        assertEquals(1, script.polls)
        assertEquals(0L, script.clock)
    }

    @Test
    fun stopsAtTheDeadlineWhileStillRunning() = runBlocking {
        val script = Script() // scans forever
        assertEquals(ImportWait.STILL_RUNNING, script.run(maxWaitMillis = 35_000L))
        // Polls at 0, 10s, 20s and 30s; a fifth at 40s would pass the deadline.
        assertEquals(4, script.polls)
        assertEquals(30_000L, script.clock)
    }

    @Test
    fun givesUpAfterTooManyUnreadableAnswersInARow() = runBlocking {
        val script = Script(
            DojoImportStatus.Unknown,
            DojoImportStatus.Unknown,
            DojoImportStatus.Unknown,
        )
        assertEquals(ImportWait.UNREADABLE, script.run(maxUnreadable = 3))
        assertEquals(3, script.polls)
    }

    @Test
    fun aReadableAnswerResetsTheUnreadableCount() = runBlocking {
        val script = Script(
            DojoImportStatus.Unknown,
            DojoImportStatus.Unknown,
            DojoImportStatus.Scanning(2),
            DojoImportStatus.Unknown,
            DojoImportStatus.Unknown,
            DojoImportStatus.Idle,
        )
        assertEquals(ImportWait.FINISHED, script.run(maxUnreadable = 3))
        assertEquals(6, script.polls)
    }
}
