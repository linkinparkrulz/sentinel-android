package com.samourai.sentinel.api

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * importXpub and importAddress built a 120s client and threw it away, so
 * they ran on the ordinary client's 60s call timeout. [withMinimumTimeouts]
 * is how they now get the longer limit, and it must never make a client
 * stricter: the Tor client has no call limit and a 180s read limit.
 */
class ImportTimeoutsTest {

    private fun client(connect: Long, read: Long, write: Long, call: Long) =
        OkHttpClient.Builder()
            .connectTimeout(connect, TimeUnit.SECONDS)
            .readTimeout(read, TimeUnit.SECONDS)
            .writeTimeout(write, TimeUnit.SECONDS)
            .callTimeout(call, TimeUnit.SECONDS)
            .build()

    @Test
    fun clearnetDefaultsAreRaisedToTheFloor() {
        // The values buildClient() gives a clearnet client.
        val raised = client(connect = 120, read = 90, write = 10, call = 60)
            .withMinimumTimeouts(120)
        assertEquals(120_000, raised.connectTimeoutMillis)
        assertEquals(120_000, raised.readTimeoutMillis)
        assertEquals(120_000, raised.writeTimeoutMillis)
        assertEquals(120_000, raised.callTimeoutMillis)
    }

    @Test
    fun torClientKeepsItsCeilings() {
        // The values buildClient() gives a client when Tor is on:
        // connect 45s, read and write 180s, and no call limit.
        val raised = client(connect = 45, read = 180, write = 180, call = 0)
            .withMinimumTimeouts(120)
        assertEquals("connect is raised to the floor", 120_000, raised.connectTimeoutMillis)
        assertEquals("a higher read limit is kept", 180_000, raised.readTimeoutMillis)
        assertEquals("a higher write limit is kept", 180_000, raised.writeTimeoutMillis)
        assertEquals("no call limit stays no call limit", 0, raised.callTimeoutMillis)
    }

    @Test
    fun neverLowersAnyTimeout() {
        val original = client(connect = 300, read = 600, write = 900, call = 1200)
        val raised = original.withMinimumTimeouts(120)
        assertEquals(original.connectTimeoutMillis, raised.connectTimeoutMillis)
        assertEquals(original.readTimeoutMillis, raised.readTimeoutMillis)
        assertEquals(original.writeTimeoutMillis, raised.writeTimeoutMillis)
        assertEquals(original.callTimeoutMillis, raised.callTimeoutMillis)
    }

    @Test
    fun sharesTheOriginalConnectionPool() {
        val original = client(connect = 120, read = 90, write = 10, call = 60)
        assertSame(original.connectionPool, original.withMinimumTimeouts(120).connectionPool)
    }

    @Test
    fun restoreBodyOmitsSegwitWhenNull() {
        val body = restoreFormBody("xpubA", segwit = null)
        assertEquals(listOf("xpub", "type"), (0 until body.size).map { body.name(it) })
        assertEquals("xpubA", body.value(0))
        assertEquals("restore", body.value(1))
    }

    @Test
    fun restoreBodySendsEmptySegwitForBip44() {
        // Dojo treats anything that is not "bip49" or "bip84" as BIP44, and
        // importXpub has always sent an empty string for it. Absent is not
        // the same as empty.
        val body = restoreFormBody("xpubA", segwit = "")
        assertEquals(listOf("xpub", "segwit", "type"), (0 until body.size).map { body.name(it) })
        assertEquals("", body.value(1))
    }

    @Test
    fun restoreBodyCarriesTheScheme() {
        val body = restoreFormBody("xpubA", segwit = "bip84")
        assertEquals("bip84", body.value(body.size - 2))
    }
}
