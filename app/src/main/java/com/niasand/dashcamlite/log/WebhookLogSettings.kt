package com.niasand.dashcamlite.log

import android.content.Context

/** Webhook URL 与 Bearer 密钥仅存本地，绝不写入代码库。 */
class WebhookLogSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun webhookUrl(): String = prefs.getString(KEY_URL, DEFAULT_WEBHOOK_URL) ?: DEFAULT_WEBHOOK_URL

    fun setWebhookUrl(url: String) {
        prefs.edit().putString(KEY_URL, url.trim()).apply()
    }

    fun bearerSecret(): String? = prefs.getString(KEY_SECRET, null)?.trim()?.takeIf { it.isNotEmpty() }

    fun setBearerSecret(secret: String) {
        prefs.edit().putString(KEY_SECRET, secret.trim()).apply()
    }

    fun clearSecret() {
        prefs.edit().remove(KEY_SECRET).apply()
    }

    companion object {
        private const val PREF_NAME = "dashcam_webhook_log"
        private const val KEY_URL = "webhook_url"
        private const val KEY_SECRET = "webhook_secret"
        const val DEFAULT_WEBHOOK_URL =
            "https://api2.cursor.sh/automations/webhook/dbc0a5e4-74d8-55e2-89d4-95b75da07b12"
    }
}