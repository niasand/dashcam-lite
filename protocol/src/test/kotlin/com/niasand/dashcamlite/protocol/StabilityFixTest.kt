package com.niasand.dashcamlite.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.concurrent.CancellationException

class StabilityFixTest {
    @Test
    fun heartbeatSkippedDuringTransferOrOnlinePreview() {
        assertTrue(shouldSkipHeartbeat(transferBusy = true, onlinePreview = false, pauseHeartbeat = false))
        assertTrue(shouldSkipHeartbeat(transferBusy = false, onlinePreview = true, pauseHeartbeat = false))
        assertTrue(shouldSkipHeartbeat(transferBusy = false, onlinePreview = false, pauseHeartbeat = true))
        assertFalse(shouldSkipHeartbeat(transferBusy = false, onlinePreview = false, pauseHeartbeat = false))
    }

    @Test
    fun recordingResumeWaitsForTransferOrPreviewNotOnlyLock() {
        assertTrue(shouldDeferRecordingResume(transferBusy = true, onlinePreview = false, lockBusy = false))
        assertTrue(shouldDeferRecordingResume(transferBusy = false, onlinePreview = true, lockBusy = false))
        assertTrue(shouldDeferRecordingResume(transferBusy = false, onlinePreview = false, lockBusy = true))
        assertFalse(shouldDeferRecordingResume(transferBusy = false, onlinePreview = false, lockBusy = false))
        assertFalse(canOpenFilePreview(downloadBusy = true))
        assertTrue(canOpenFilePreview(downloadBusy = false))
    }

    @Test
    fun cancellationIsRethrownAndNotWrapped() {
        try {
            runCatchingKeepCancel<Unit> { throw CancellationException("cancelled") }
            fail("CancellationException should propagate")
        } catch (error: CancellationException) {
            assertEquals("cancelled", error.message)
        }
        val kept = runCatchingKeepCancel { error("业务失败") }
        assertTrue(kept.isFailure)
        assertTrue(kept.exceptionOrNull()?.message?.contains("业务失败") == true)
    }

    @Test
    fun lateWifiCallbackDroppedAfterReleaseOrEpochBump() {
        assertTrue(bindEpochAccepts(callbackEpoch = 3, currentEpoch = 3, released = false))
        assertFalse(bindEpochAccepts(callbackEpoch = 3, currentEpoch = 4, released = false))
        assertFalse(bindEpochAccepts(callbackEpoch = 4, currentEpoch = 4, released = true))
    }

    @Test
    fun invalidWebhookUrlRejectedAndCellularFallbackDisabledWhenDashcamBound() {
        assertNotNull(webhookUrlProblem(""))
        assertNotNull(webhookUrlProblem("not a url"))
        assertNotNull(webhookUrlProblem("ftp://example.com/hook"))
        assertNull(webhookUrlProblem("https://api2.cursor.sh/automations/webhook/demo"))
        assertTrue(uploadMustUseCellular(dashcamBound = true))
        assertFalse(uploadMustUseCellular(dashcamBound = false))
        assertTrue(cellularUploadUnavailableMessage().contains("移动数据"))
        assertTrue(cellularUploadUnavailableMessage().contains("记录仪"))
    }

    @Test
    fun jieliMalformedFrameLengthsAreRejected() {
        assertNull(JieliClient.jieliFrameLengthProblem(topicLen = 8, bodyLen = 32))
        assertNotNull(JieliClient.jieliFrameLengthProblem(topicLen = -1, bodyLen = 8))
        assertNotNull(JieliClient.jieliFrameLengthProblem(topicLen = 8, bodyLen = -4))
        assertNotNull(JieliClient.jieliFrameLengthProblem(topicLen = JieliClient.MAX_JIELI_TOPIC_BYTES + 1, bodyLen = 8))
        assertNotNull(JieliClient.jieliFrameLengthProblem(topicLen = 8, bodyLen = JieliClient.MAX_JIELI_BODY_BYTES + 1))
    }

    @Test
    fun logTailReadsOnlyTheEndOfRotatedFiles() {
        val dir = File.createTempFile("tail", "dir").apply {
            delete()
            mkdirs()
        }
        val log = RotatingLog(dir, maxBytes = 40, keep = 3)
        repeat(12) { log.append("line-$it-xxxxxxxxxxxxxxxxxxxx") }
        val tail = log.tailText(24)
        assertTrue(tail.length <= 24)
        assertTrue(log.mergedText().endsWith(tail) || log.mergedText().contains(tail.takeLast(8)))
        dir.deleteRecursively()
    }
}
