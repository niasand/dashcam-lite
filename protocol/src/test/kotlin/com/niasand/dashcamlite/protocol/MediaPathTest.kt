package com.niasand.dashcamlite.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class MediaPathTest {
    @Test
    fun driveLetterPathKeepsDirectoryAfterSlash() {
        assertEquals(
            "http://192.168.1.254/CARDV/MOVIE/a.MOV",
            httpFileUrl("192.168.1.254", "A:\\CARDV\\MOVIE\\a.MOV"),
        )
    }

    @Test
    fun sdVolumePrefixIsStrippedLikeTheOriginalApp() {
        assertEquals(
            "http://192.168.1.254/DCIM/MOVIE/a.MOV",
            httpFileUrl("192.168.1.254", "SD:\\DCIM\\MOVIE\\a.MOV"),
        )
    }

    @Test
    fun pathWithoutDriveLetterIsNotStripped() {
        assertEquals(
            "http://192.168.1.254/DCIM/MOVIE/a.MOV",
            httpFileUrl("192.168.1.254", "DCIM\\MOVIE\\a.MOV"),
        )
    }

    @Test
    fun absoluteAndHttpPaths() {
        assertEquals("http://192.72.1.1/SD/Normal/a.MOV", httpFileUrl("192.72.1.1", "/SD/Normal/a.MOV"))
        assertEquals("http://192.168.1.1:8080/mnt/a.MOV", httpFileUrl("192.168.1.1", "http://192.168.1.1:8080/mnt/a.MOV"))
    }

    @Test
    fun liveCandidatesKeepEveryFamily() {
        assertTrue(LiveCatalog.of("novatek", "192.168.1.254").first().endsWith("/xxxx.mov"))
        assertTrue(LiveCatalog.of("novatek", "192.168.1.254").any { it.contains(":8192") })
        assertTrue(LiveCatalog.of("mstar", "192.72.1.1").any { it.contains("liveRTSP/av4") })
        assertTrue(LiveCatalog.of("hisilicon", "192.168.11.1").any { it.contains("livestream/0") })
        assertTrue(LiveCatalog.of("goke", "192.168.63.9").any { it.contains("ch1_0") })
        assertTrue(LiveCatalog.of("grain", "192.168.201.1").any { it.contains("ch00_0") })
        assertTrue(LiveCatalog.of("jieli", "192.168.1.1").any { it.contains("avi_pcma_rt") })
        assertTrue(LiveCatalog.isMjpeg("http://192.168.1.254:8192"))
        assertFalse(LiveCatalog.isMjpeg("rtsp://192.168.1.254/xxxx.mov"))
        assertFalse(LiveCatalog.isMjpeg("http://192.168.1.254/DCIM/a.MOV"))
    }

    @Test
    fun liveAttemptsPreferUdpThenMjpegWhenRtspIsAdvertised() {
        val attempts = LiveCatalog.attempts("novatek", "192.168.1.254", rtspPortOpen = true, format = LiveFormat.RTSP)
        assertEquals("rtsp://192.168.1.254/xxxx.mov", attempts[0].url)
        assertFalse(attempts[0].rtpOverTcp)
        assertEquals(attempts[0].url, attempts[1].url)
        assertTrue(attempts[1].rtpOverTcp)
        assertTrue(attempts[2].url.contains(":8192"))
        assertFalse(attempts.drop(2).any { it.rtpOverTcp })
    }

    @Test
    fun liveAttemptsStartWithMjpegWhenPort554IsClosed() {
        val attempts = LiveCatalog.attempts("novatek", "192.168.1.254", rtspPortOpen = false, format = null)
        assertTrue(attempts.first().url.contains(":8192"))
        assertFalse(attempts.first().rtpOverTcp)
        assertEquals(1, attempts.count { it.url.trimEnd('/').endsWith(":8192") })
        val forced = LiveCatalog.attempts("novatek", "192.168.1.254", rtspPortOpen = true, format = LiveFormat.MJPEG)
        assertTrue(forced.first().url.contains(":8192"))
    }

    @Test
    fun oversizedJpegFrameIsDroppedInsteadOfBuffered() {
        val padding = ByteArray(24)
        padding[0] = 0xFF.toByte()
        padding[1] = 0xD8.toByte()
        val small = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0xFF.toByte(), 0xD9.toByte())
        val frame = JpegFrames.next(ByteArrayInputStream(padding + small), maxBytes = 8)
        assertEquals(5, frame!!.size)
        assertEquals(0x11, frame[2].toInt() and 0xFF)
    }

    @Test
    fun jpegStreamReadsConsecutiveFrames() {
        val frame = byteArrayOf(0x00, 0xFF.toByte(), 0xD8.toByte(), 0x11, 0xFF.toByte(), 0xD9.toByte(), 0xFF.toByte(), 0xD8.toByte(), 0x22, 0xFF.toByte(), 0xD9.toByte())
        val input = ByteArrayInputStream(frame)
        val first = JpegFrames.next(input)
        val second = JpegFrames.next(input)
        assertEquals(0xFF, first!![0].toInt() and 0xFF)
        assertEquals(0xD8, first[1].toInt() and 0xFF)
        assertEquals(0xD9, first.last().toInt() and 0xFF)
        assertEquals(0x22, second!![2].toInt() and 0xFF)
    }

    @Test
    fun cameraHostPrefersGatewayOverTypedDefaultAndIgnoresOwnAddress() {
        assertEquals(
            "192.72.1.1",
            CameraHost.pick("192.72.1.1", listOf("192.72.1.50"), "192.168.1.254"),
        )
        assertEquals(
            "192.168.1.254",
            CameraHost.pick("192.168.1.20", listOf("192.168.1.20"), "192.168.1.254"),
        )
        assertEquals("10.0.0.1", CameraHost.pick(null, emptyList(), "10.0.0.1"))
    }

    @Test
    fun downloadCandidatesKeepPrimaryAndFamilyFallbacks() {
        val novatek = DownloadUrls.candidates(
            "novatek",
            "192.168.1.254",
            "SD:\\DCIM\\MOVIE\\a.MOV",
            "a.MOV",
        )
        assertEquals("http://192.168.1.254/DCIM/MOVIE/a.MOV", novatek.first())
        assertTrue(novatek.any { it.endsWith("/CARDV/MOVIE/a.MOV") })
        assertTrue(novatek.any { it.endsWith("/CARDV/Movie/a.MOV") })
        val mstar = DownloadUrls.candidates("mstar", "192.72.1.1", "/SD/Normal/F/a.MOV", "a.MOV")
        assertEquals("http://192.72.1.1/SD/Normal/F/a.MOV", mstar.first())
        val jieli = DownloadUrls.candidates("jieli", "192.168.1.1", "mnt/sd/a.MOV", "a.MOV")
        assertTrue(jieli.any { it.startsWith("http://192.168.1.1:8080/") })
    }

    @Test
    fun xmlErrorBodyIsNotAVideo() {
        assertTrue(looksLikeCameraErrorBody("<Function><Status>-1</Status></Function>".toByteArray(), 40))
        assertFalse(looksLikeCameraErrorBody(byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70), 2_000_000))
    }

    @Test
    fun downloadFirstSkipsXmlAndUsesTheNextUrl() {
        val http = object : HttpTransport {
            val hits = mutableListOf<String>()
            override fun getText(url: String) = getBytes(url).text()
            override fun getBytes(url: String, rangeFrom: Long?): HttpBody {
                hits += url
                assertEquals(null, rangeFrom)
                return if (url.contains("/CARDV/")) {
                    HttpBody(200, "ftyp-video-bytes-padding".toByteArray(), 24)
                } else {
                    HttpBody(200, "<Function><Status>-1</Status></Function>".toByteArray(), 40)
                }
            }
        }
        val dest = java.io.File.createTempFile("download", ".mov")
        val used = FileDownloader(http).downloadFirst(
            listOf(
                "http://192.168.1.254/DCIM/MOVIE/a.MOV",
                "http://192.168.1.254/CARDV/MOVIE/a.MOV",
            ),
            dest,
        )
        assertEquals("http://192.168.1.254/CARDV/MOVIE/a.MOV", used)
        assertEquals(2, http.hits.size)
        dest.delete()
    }

    @Test
    fun chunkCopyNeverReadsMoreThanTheBuffer() {
        val payload = ByteArray(20 * 1024) { it.toByte() }
        val reads = mutableListOf<Int>()
        val input = object : java.io.InputStream() {
            private var pos = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= payload.size) return -1
                val n = minOf(len, payload.size - pos)
                reads += n
                System.arraycopy(payload, pos, b, off, n)
                pos += n
                return n
            }
            override fun read(): Int = error("unused")
        }
        val output = java.io.ByteArrayOutputStream()
        val copied = ChunkCopy.copy(input, output)
        assertEquals(payload.size.toLong(), copied)
        assertTrue(reads.all { it <= ChunkCopy.BUFFER_BYTES })
        assertTrue(output.toByteArray().contentEquals(payload))
    }

    @Test
    fun downloadErrorsDistinguishMemoryStorageAndHttp() {
        val oom = explainDownloadFailure("novatek", "192.168.1.254", "a.MOV", OutOfMemoryError("Java heap space"))
        assertTrue(oom.contains("内存不足"))
        assertFalse(oom.contains("HTTP"))
        val disk = explainDownloadFailure("novatek", "192.168.1.254", "a.MOV", java.io.IOException("No space left on device"))
        assertTrue(disk.contains("存储空间不足"))
        assertFalse(disk.contains("内存不足"))
        val http = explainDownloadFailure("mstar", "192.72.1.1", "a.MOV", IllegalStateException("HTTP 404 http://192.72.1.1/a.MOV"))
        assertTrue(http.contains("404"))
        assertFalse(http.contains("内存不足"))
    }

    @Test
    fun thumbPlanKeepsSmallJpegAndDoesNotLoadAVideo() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val ftyp = byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70)
        assertEquals(ThumbPlan.INLINE, thumbPlan(80_000, jpeg))
        assertEquals(ThumbPlan.PHOTO_FILE, thumbPlan(null, jpeg))
        assertEquals(ThumbPlan.PHOTO_FILE, thumbPlan(12L * 1024 * 1024, jpeg))
        assertEquals(ThumbPlan.PHOTO_FILE, thumbPlan(3L * 1024 * 1024, jpeg))
        assertEquals(ThumbPlan.INLINE, thumbPlan(50_000_000, jpeg))
        assertEquals(ThumbPlan.EMBEDDED, thumbPlan(50_000_000, ftyp))
        assertEquals(ThumbPlan.SKIP, thumbPlan(null, byteArrayOf(0x00)))
        val lyingButShort = jpeg + ByteArray(40) + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        assertTrue(inlineImage(lyingButShort, prefixEof = false)!!.contentEquals(lyingButShort))
        val truncated = jpeg + ByteArray(80)
        assertEquals(null, inlineImage(truncated, prefixEof = false))
        val embedded = ftyp + ByteArray(30) + jpeg + ByteArray(90) + byteArrayOf(0xFF.toByte(), 0xD9.toByte()) + ftyp
        val found = findEmbeddedJpeg(embedded)
        assertTrue(found != null && isJpegMagic(found) && jpegHasEoi(found))
        assertTrue(found!!.size < embedded.size)
        assertEquals(8, thumbSampleSize(4000, 3000, 240))
        assertEquals(1, thumbSampleSize(320, 240, 240))
    }

    @Test
    fun novatekThumbUrlsTryTheThumbnailCommandBeforeTheWholeFile() {
        val file = MediaFile(
            name = "a.MOV",
            remotePath = "A:\\CARDV\\MOVIE\\a.MOV",
            url = "http://192.168.1.254/CARDV/MOVIE/a.MOV",
            thumbUrl = "http://192.168.1.254/CARDV/MOVIE/a.MOV?custom=1&cmd=4001",
            size = 50_000_000,
            time = "",
            kind = MediaKind.NORMAL,
        )
        val urls = thumbCandidates("novatek", "192.168.1.254", file)
        assertEquals(file.thumbUrl, urls[0])
        assertTrue(urls[1].contains("cmd=4001&str=A%3A%5CCARDV%5CMOVIE%5Ca.MOV"))
        assertEquals(file.url, urls.last())
    }

    @Test
    fun boundedReadStopsAtTheCap() {
        val payload = ByteArray(20 * 1024) { it.toByte() }
        val shortRead = readAtMost(ByteArrayInputStream(payload), 3000)
        assertEquals(3000, shortRead.bytes.size)
        assertFalse(shortRead.eof)
        val all = readAtMost(ByteArrayInputStream(payload), 30 * 1024)
        assertEquals(payload.size, all.bytes.size)
        assertTrue(all.eof)
        val output = java.io.ByteArrayOutputStream()
        val copied = ChunkCopy.copyAtMost(ByteArrayInputStream(payload), output, 10 * 1024L)
        assertEquals(10 * 1024L, copied)
        assertTrue(output.size() <= 10 * 1024)
    }

    @Test
    fun videoMagicIsNotDecodedAsAPhoto() {
        val ftyp = byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70)
        assertFalse(shouldDecodeAsImage(50_000_000, ftyp))
        assertFalse(shouldDecodeAsImage(null, ftyp))
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        assertTrue(shouldDecodeAsImage(80_000, jpeg))
        assertFalse(shouldDecodeAsImage(MAX_IMAGE_BYTES + 1, jpeg))
    }

    @Test
    fun timeoutDoesNotWalkEveryDownloadUrl() {
        val http = object : HttpTransport {
            val hits = mutableListOf<String>()
            override fun getText(url: String) = getBytes(url).text()
            override fun getBytes(url: String, rangeFrom: Long?): HttpBody {
                hits += url
                throw java.net.SocketTimeoutException("timeout")
            }
        }
        val dest = java.io.File.createTempFile("download", ".mov")
        val error = runCatching {
            FileDownloader(http).downloadFirst(
                listOf("http://192.168.1.254/a.MOV", "http://192.168.1.254/b.MOV"),
                dest,
            )
        }.exceptionOrNull()
        assertEquals(1, http.hits.size)
        assertTrue(isTimeout(error!!))
        assertFalse(shouldRetryDownload(error))
        val unbound = explainDownloadFailure("novatek", "192.168.1.254", "a.MOV", error, wifiBound = false)
        assertTrue(unbound.contains("超时"))
        assertTrue(unbound.contains("未绑定记录仪 Wi-Fi"))
        val bound = explainDownloadFailure("novatek", "192.168.1.254", "a.MOV", error, wifiBound = true)
        assertTrue(bound.contains("已绑定记录仪 Wi-Fi"))
        assertFalse(bound.contains("未绑定"))
        dest.delete()
    }

    @Test
    fun rejectedStopAndAutoResumeAreExplicit() {
        val rejected = runCatching {
            requireCommandOk("<Function><Status>-11</Status></Function>", "停止录像")
        }.exceptionOrNull()
        assertTrue(rejected!!.message!!.contains("状态 -11"))
        requireCommandOk("<Function><Cmd>2001</Cmd></Function>", "停止录像")
        assertEquals(false, stillRecording("<Function><Value>0</Value></Function>"))
        assertEquals(true, stillRecording("<Function><Value>1</Value></Function>"))
        assertFalse(allowAutoResume(userStopped = true))
        assertTrue(allowAutoResume(userStopped = false))
        val text = explainOperation(
            "停止录像",
            "novatek",
            "192.168.1.254",
            java.net.SocketTimeoutException("timeout"),
            wifiBound = false,
        )
        assertTrue(text.contains("超时"))
        assertTrue(text.contains("未绑定记录仪 Wi-Fi"))
        assertTrue(text.contains("停止录像"))
    }

    @Test
    fun failureTextNamesChipAndHost() {
        val text = describeFailure("novatek", "192.168.1.254", "预览", IllegalStateException("HTTP 404 http://192.168.1.254/a.MOV"))
        assertTrue(text.contains("novatek"))
        assertTrue(text.contains("192.168.1.254"))
        assertTrue(text.contains("404"))
    }
}