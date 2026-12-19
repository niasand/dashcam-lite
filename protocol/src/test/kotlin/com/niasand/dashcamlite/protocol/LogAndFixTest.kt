package com.niasand.dashcamlite.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LogAndFixTest {
    @Test
    fun secretsAreRedactedAndRotationKeepsRecentFiles() {
        val redacted = redactSecrets("GET /?PASSPHRASE=secret123&cmd=3029 password=abc")
        assertFalse(redacted.contains("secret123"))
        assertFalse(redacted.contains("abc"))
        assertTrue(redacted.contains("***"))

        val dir = File.createTempFile("logs", "dir").apply {
            delete()
            mkdirs()
        }
        val log = RotatingLog(dir, maxBytes = 40, keep = 3)
        repeat(8) { log.append("line-$it-xxxxxxxxxxxxxxxxxxxx") }
        val names = dir.list()?.sorted().orEmpty()
        assertTrue(names.contains("dashcam.log"))
        assertTrue(names.any { it.startsWith("dashcam.") && it.endsWith(".log") })
        assertTrue(names.size <= 3)
        assertTrue(log.mergedText().contains("line-7"))
        dir.deleteRecursively()
    }

    @Test
    fun previewCacheDropsOldestFilesFirst() {
        val dir = File.createTempFile("preview", "dir").apply {
            delete()
            mkdirs()
        }
        val old = File(dir, "old.mov").apply { writeBytes(ByteArray(30)); setLastModified(1_000) }
        val newer = File(dir, "new.mov").apply { writeBytes(ByteArray(30)); setLastModified(2_000) }
        PreviewCache.trim(dir, maxBytes = 40)
        assertFalse(old.exists())
        assertTrue(newer.exists())
        dir.deleteRecursively()
    }

    @Test
    fun fileUrlsEncodeSpacesAndChinese() {
        val url = httpFileUrl("192.168.1.254", "A:\\DCIM\\MOVIE\\我的 录像.MOV")
        assertTrue(url.contains("%"))
        assertFalse(url.contains(" "))
        assertFalse(url.contains("我"))
        assertEquals("A%26B", encodeQueryValue("A&B"))
    }

    @Test
    fun jieliFileUrlUsesPort8080() {
        val files = JieliClient.parseFileJson("""{"name":"a.MOV","path":"mnt/a.MOV"}""", "192.168.1.1")
        assertEquals("http://192.168.1.1:8080/mnt/a.MOV", files.single().url)
    }
}
