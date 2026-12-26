package com.niasand.dashcamlite.log

import com.niasand.dashcamlite.protocol.webhookSecretMissing
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebhookLogSettingsTest {
    @Test
    fun secretMissingMatchesProtocolHelper() {
        assertTrue(webhookSecretMissing(null))
        assertTrue(webhookSecretMissing("  "))
        assertFalse(webhookSecretMissing("abc"))
    }
}