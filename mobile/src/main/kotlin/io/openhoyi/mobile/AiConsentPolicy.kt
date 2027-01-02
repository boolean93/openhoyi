package io.openhoyi.mobile

import android.content.Context

/** Disclosure versions are independent of credentials and encrypted conversation storage. */
internal object AiConsentPolicy {
    const val PREFS_NAME = "ai_consent"
    const val VERSION_KEY = "deepseek_consent_version"
    // v2 discloses four searches per reply; the legacy boolean disclosed only two.
    const val CURRENT_VERSION = 2
    const val PROVIDER_CONSENT_VERSION = 1

    fun accepts(version: Int) = version == CURRENT_VERSION

    fun providerKey(providerId: String): String = "provider_consent_v1_$providerId"

    fun providerToken(baseUrl: String): String = "$PROVIDER_CONSENT_VERSION|${AiEndpointPolicy.normalizedSchemeHostKey(baseUrl)}"

    fun isConsented(context: Context, provider: AiProviderConfig): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (provider.id == AiProviderCatalog.DEEPSEEK_ID) {
            return accepts(prefs.getInt(VERSION_KEY, 0))
        }
        val stored = prefs.getString(providerKey(provider.id), null) ?: return false
        return stored == providerToken(provider.baseUrl)
    }

    fun recordConsent(context: Context, provider: AiProviderConfig): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return if (provider.id == AiProviderCatalog.DEEPSEEK_ID) {
            prefs.edit().putInt(VERSION_KEY, CURRENT_VERSION).commit()
        } else {
            prefs.edit().putString(providerKey(provider.id), providerToken(provider.baseUrl)).commit()
        }
    }
}
