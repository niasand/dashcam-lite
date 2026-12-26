package com.niasand.dashcamlite.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.GZIPInputStream

class LogUploadTest {
    @Test
    fun truncatesTailAndMarksTruncated() {
        val raw = ByteArray(LOG_UPLOAD_MAX_RAW_BYTES + 100) { it.toByte() }
        val pkg = buildLogUploadPackage(raw, "note", "1.1.16 (18)", "device", logId = "dc-test-0001")
        assertTrue(pkg.truncated)
        assertEquals(raw.size, pkg.rawBytes)
        assertTrue(pkg.jsonBody.contains("\"truncated\":true"))
        assertTrue(pkg.jsonBody.contains("\"logId\":\"dc-test-0001\""))
    }

    @Test
    fun gzipRoundTripSmallerThanRaw() {
        val raw = "hello dashcam log\n".repeat(200).toByteArray(Charsets.UTF_8)
        val pkg = buildLogUploadPackage(raw, "", "1.0 (1)", "test device")
        assertFalse(pkg.truncated)
        val decoded = GZIPInputStream(gzipBytes(raw).inputStream()).use { it.readBytes() }
        assertTrue(decoded.contentEquals(raw))
        assertTrue(pkg.gzipBytes < raw.size)
        assertTrue(pkg.jsonBody.contains("\"note\":\"\""))
    }

    @Test
    fun webhookSecretMissing() {
        assertTrue(webhookSecretMissing(null))
        assertTrue(webhookSecretMissing(""))
        assertTrue(webhookSecretMissing("   "))
        assertFalse(webhookSecretMissing("token"))
    }

    @Test
    fun logIdFormat() {
        val id = newLogUploadId(randomHex = "abcd")
        assertTrue(id.startsWith("dc-"))
        assertTrue(id.endsWith("-abcd"))
    }
}