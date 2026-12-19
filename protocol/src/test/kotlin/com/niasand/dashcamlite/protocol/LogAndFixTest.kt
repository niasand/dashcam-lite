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
    fun fileListLogCountsMissingPaths() {
        val lines = mutableListOf<String>()
        DashcamLog.writer = { lines += it }
        try {
            val xml = """
                <LIST>
                  <File><NAME>a.MOV</NAME><FPATH>A:\DCIM\a.MOV</FPATH><SIZE>1</SIZE></File>
                  <File><NAME>b.MOV</NAME><SIZE>1</SIZE></File>
                </LIST>
            """.trimIndent()
            val files = NovatekClient.parseFileList(xml, "192.168.1.254")
            assertEquals(2, files.size)
            assertTrue(lines.any { it.contains("解析 2 条") && it.contains("缺少路径 1 条") })
        } finally {
            DashcamLog.writer = null
        }
    }

    @Test
    fun sessionIdAndExportSnapshotStayFreeOfSecrets() {
        val lines = mutableListOf<String>()
        DashcamLog.writer = { lines += it }
        try {
            val id = DashcamLog.beginSession()
            DashcamLog.i("ui", "点击下载")
            assertTrue(id.startsWith("S"))
            assertTrue(lines.single().contains(" $id "))
            val snap = formatExportSnapshot(
                versionName = "1.1.9",
                versionCode = 11,
                model = "Pixel",
                android = "14",
                freeBytes = 1234,
                gateway = "192.168.1.254",
                localIp = "192.168.1.20",
                ssid = "CARDV",
                bound = true,
                vendor = "novatek",
                firmware = "1.0",
            )
            assertTrue(snap.contains("192.168.1.254"))
            assertTrue(snap.contains("novatek"))
            assertFalse(snap.contains("password", ignoreCase = true))
            DashcamLog.endSession()
        } finally {
            DashcamLog.writer = null
            DashcamLog.endSession()
        }
    }

    @Test
    fun jieliFileUrlUsesPort8080() {
        val files = JieliClient.parseFileJson("""{"name":"a.MOV","path":"mnt/a.MOV"}""", "192.168.1.1")
        assertEquals("http://192.168.1.1:8080/mnt/a.MOV", files.single().url)
    }
}
