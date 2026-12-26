package com.niasand.dashcamlite.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionFixTest {
    @Test
    fun notifyReconnectBacksOffAndStopsAfterImmediateCloses() {
        assertEquals(1_000L, NotifyReconnect.delayMs(0))
        assertEquals(2_000L, NotifyReconnect.delayMs(1))
        assertEquals(5_000L, NotifyReconnect.delayMs(2))
        assertEquals(10_000L, NotifyReconnect.delayMs(3))
        assertEquals(30_000L, NotifyReconnect.delayMs(4))
        assertEquals(30_000L, NotifyReconnect.delayMs(9))
        assertTrue(NotifyReconnect.immediateClose(livedMs = 5, lines = 0))
        assertFalse(NotifyReconnect.immediateClose(livedMs = 800, lines = 0))
        assertFalse(NotifyReconnect.immediateClose(livedMs = 5, lines = 1))
        assertFalse(NotifyReconnect.shouldStop(3))
        assertTrue(NotifyReconnect.shouldStop(4))
    }

    @Test
    fun notifyGateKeepsOnlyTheLatestLoop() {
        val gate = NotifyGate()
        val first = gate.start()
        assertTrue(gate.active(first))
        val second = gate.start()
        assertFalse(gate.active(first))
        assertTrue(gate.active(second))
        gate.stop()
        assertFalse(gate.active(second))
        assertFalse(gate.active(first))
    }

    @Test
    fun movieLiveViewLinkIsParsedAndTriedFirst() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8" ?>
            <LIST>
              <MovieLiveViewLink>rtsp://192.168.1.254/xxx.mov</MovieLiveViewLink>
              <PhotoLiveViewLink>http://192.168.1.254:8192</PhotoLiveViewLink>
            </LIST>
        """.trimIndent()
        assertEquals("rtsp://192.168.1.254/xxx.mov", parseNovatekLiveLink(xml))
        assertEquals(LiveFormat.RTSP, parseNovatekLiveFormat(xml))
        val http = RecordingTransport { url ->
            if (url.contains("cmd=2019")) xml else RecordingTransport.defaultOk(url)
        }
        val client = NovatekClient("192.168.1.254", http)
        assertEquals(LiveFormat.RTSP, client.liveFormat())
        assertEquals("rtsp://192.168.1.254/xxx.mov", client.liveLink())
        val attempts = LiveCatalog.attempts(
            "novatek",
            "192.168.1.254",
            rtspPortOpen = true,
            format = LiveFormat.RTSP,
            preferred = client.liveLink(),
        )
        assertEquals("rtsp://192.168.1.254/xxx.mov/", attempts[0].url)
        assertFalse(attempts[0].rtpOverTcp)
        assertEquals("rtsp://192.168.1.254/xxx.mov/", attempts[1].url)
        assertTrue(attempts[1].rtpOverTcp)
        assertFalse(attempts[0].url.contains("xxxx.mov"))
        assertFalse(attempts.take(2).any { it.url.contains(":8192") })
    }

    @Test
    fun photoLiveViewLinkIsUsedWhenMovieLinkIsMissing() {
        val xml = "<LIST><PhotoLiveViewLink>http://192.168.1.254:8192</PhotoLiveViewLink></LIST>"
        assertEquals("http://192.168.1.254:8192", parseNovatekLiveLink(xml))
        assertEquals(LiveFormat.MJPEG, parseNovatekLiveFormat(xml))
        val attempts = LiveCatalog.attempts(
            "novatek",
            "192.168.1.254",
            rtspPortOpen = false,
            format = LiveFormat.MJPEG,
            preferred = parseNovatekLiveLink(xml),
        )
        assertEquals("http://192.168.1.254:8192", attempts.first().url)
    }

    @Test
    fun previewToFilesDoesNotResumeRecording() {
        assertFalse(shouldResumeAfterPreview("文件", userStopped = false))
        assertTrue(shouldResumeAfterPreview("设置", userStopped = false))
        assertTrue(shouldResumeAfterPreview("连接", userStopped = false))
        assertFalse(shouldResumeAfterPreview("连接", userStopped = true))
    }

    @Test
    fun reclaimSkipsNetworkWithoutGatewayOrMatchingAddress() {
        assertFalse(usableDashcamNetwork(null, emptyList(), "192.168.1.254"))
        assertFalse(usableDashcamNetwork(null, listOf("10.0.0.8"), "192.168.1.254"))
        assertTrue(usableDashcamNetwork(null, listOf("192.168.1.20"), "192.168.1.254"))
        assertTrue(usableDashcamNetwork("192.168.1.254", emptyList(), "192.168.1.254"))
    }

    @Test
    fun blankTargetRejectsHomeRouterButAcceptsTypicalDashcamWifi() {
        assertFalse(
            dashcamWifiMatches("192.168.31.1", listOf("192.168.31.88"), "", internetValidated = true),
        )
        assertFalse(
            dashcamWifiMatches("192.168.31.1", listOf("192.168.31.88"), "", internetValidated = false),
        )
        assertTrue(
            dashcamWifiMatches("192.168.1.254", listOf("192.168.1.20"), "", internetValidated = false),
        )
        assertTrue(
            dashcamWifiMatches(
                "192.168.1.254",
                listOf("192.168.1.20"),
                "192.168.1.254",
                internetValidated = true,
            ),
        )
        assertTrue(likelyDashcamGateway("192.168.42.254"))
        assertFalse(likelyDashcamGateway("10.0.0.1"))
    }

    @Test
    fun cancelAndLostLinkDoNotWalkTheRestOfTheDownloadUrls() {
        assertFalse(shouldRetryDownload(java.net.SocketException("Socket closed")))
        assertFalse(shouldRetryDownload(java.net.ConnectException("Failed to connect to /192.168.1.254:80")))
        assertFalse(shouldRetryDownload(java.net.SocketTimeoutException("timeout")))
        assertFalse(downloadComplete(50, -1, 100))
        assertTrue(downloadComplete(100, 100, 100))
        assertTrue(downloadComplete(120, -1, 100))
        val http = object : HttpTransport {
            val hits = mutableListOf<String>()
            override fun getText(url: String) = ""
            override fun getBytes(url: String, rangeFrom: Long?) = HttpBody(200, ByteArray(0), 0)
            override fun writeFresh(url: String, dest: java.io.File, onProgress: (Long, Long) -> Unit) {
                hits += url
                throw java.net.SocketException("Socket closed")
            }
        }
        val dest = java.io.File.createTempFile("download", ".ts")
        runCatching {
            FileDownloader(http).downloadFirst(
                listOf(
                    "http://192.168.1.254/CARDV/Movie/a.TS",
                    "http://192.168.1.254/DCIM/MOVIE/a.TS",
                ),
                dest,
            )
        }
        assertEquals(1, http.hits.size)
        dest.delete()
    }

    @Test
    fun routerHtmlIsNotAGrainDashcam() {
        val html = "<!DOCTYPE html><html><title>小米路由器</title><body>0</body></html>"
        assertTrue(looksLikeHtml(html))
        val http = RecordingTransport { html }
        assertFalse(GrainClient("192.168.31.1", http).probe())
        val grain = RecordingTransport { "0" }
        assertTrue(GrainClient("192.168.201.1", grain).probe())
        val hisiHtml = RecordingTransport { html }
        assertFalse(HisiliconClient("192.168.31.1", hisiHtml).probe())
        val hisi = RecordingTransport { "<Function><softversion>Hi</softversion></Function>" }
        assertTrue(HisiliconClient("192.168.11.1", hisi).probe())
        val mstarHtml = RecordingTransport { html }
        assertFalse(MstarClient("192.168.31.1", mstarHtml).probe())
        val mstar = RecordingTransport { "0\nrecord=Standby" }
        assertTrue(MstarClient("192.72.1.1", mstar).probe())
    }

    @Test
    fun missingContentLengthStillUsesTheListedFileSize() {
        assertEquals(0.5f, downloadProgress(50, -1, 100), 0.001f)
        assertEquals(0.25f, downloadProgress(25, 100, 1000), 0.001f)
        assertEquals(0f, downloadProgress(10, -1, 0), 0.001f)
    }

    @Test
    fun playerErrorKeepsTheRtspPlayStatus() {
        val error = IllegalStateException("Source error", IllegalStateException("PLAY 404"))
        val text = playbackFailureMessage("ERROR_CODE_IO_UNSPECIFIED", error, "rtsp://192.168.1.254/xxx.mov")
        assertTrue(text.contains("PLAY 404"))
        assertTrue(text.contains("Source error"))
    }
}
