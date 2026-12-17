package com.aispace.aicommit.settings

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.ide.passwordSafe.PasswordSafe

// Persists per-profile API keys in IntelliJ PasswordSafe. Callers must invoke these methods off the EDT.
object ApiKeyStore {
    private const val SERVICE_NAME_PREFIX = "com.aispace.aicommit.apiKey."

    fun getApiKey(profileId: String): String? {
        return PasswordSafe.instance.getPassword(createAttributes(profileId))
    }

    // Stores the API key, or clears the existing credential when the input is null or blank.
    fun setApiKey(profileId: String, apiKey: String?) {
        val attributes = createAttributes(profileId)
        if (apiKey == null || apiKey.isBlank()) {
            PasswordSafe.instance.set(attributes, null)
            return
        }
        PasswordSafe.instance.set(attributes, Credentials(profileId, apiKey))
    }

    fun removeApiKey(profileId: String) {
        PasswordSafe.instance.set(createAttributes(profileId), null)
    }

    private fun createAttributes(profileId: String): CredentialAttributes {
        return CredentialAttributes(serviceName = "$SERVICE_NAME_PREFIX$profileId")
    }
}
