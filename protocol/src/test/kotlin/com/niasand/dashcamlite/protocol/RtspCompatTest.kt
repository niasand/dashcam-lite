package com.niasand.dashcamlite.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketException

class RtspCompatTest {
    @Test
    fun novatekRtspPrefersTrailingSlash() {
        val variants = novatekRtspPlayUrlVariants("rtsp://192.168.1.254/xxx.mov")
        assertEquals("rtsp://192.168.1.254/xxx.mov/", variants.first())
        assertTrue(variants.contains("rtsp://192.168.1.254/xxx.mov"))
    }

    @Test
    fun userCancelRecognizesSocketClosed() {
        assertTrue(isUserCancelledTransfer(SocketException("Socket closed")))
        assertFalse(isUserCancelledTransfer(IOException("timeout")))
    }
}