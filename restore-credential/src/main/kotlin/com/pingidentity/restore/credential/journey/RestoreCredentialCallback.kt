/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.restore.credential.journey

import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialProviderConfigurationException
import androidx.credentials.exceptions.CreateCredentialUnsupportedException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import androidx.credentials.exceptions.publickeycredential.GetPublicKeyCredentialDomException
import androidx.credentials.exceptions.restorecredential.CreateRestoreCredentialDomException
import com.pingidentity.journey.plugin.AbstractCallback
import com.pingidentity.journey.plugin.Journey
import com.pingidentity.journey.plugin.JourneyAware
import com.pingidentity.journey.plugin.ValueCallback
import com.pingidentity.journey.plugin.callbacks
import com.pingidentity.logger.Logger
import com.pingidentity.orchestrate.ContinueNode
import com.pingidentity.orchestrate.ContinueNodeAware
import com.pingidentity.restore.credential.Constants
import com.pingidentity.restore.credential.RestoreCredentialClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

internal object RestoreCredentialClientProvider {
    var factory: (Logger) -> RestoreCredentialClient = { logger ->
        RestoreCredentialClient { this.logger = logger }
    }
}

internal class RestoreCredentialCallbackParseException(
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

/** Shared Journey wiring, outcome submission, and error mapping for restore callbacks. */
abstract class RestoreCredentialCallback internal constructor(
    private val expectedAction: String,
) : JourneyAware, ContinueNodeAware, AbstractCallback() {

    override lateinit var continueNode: ContinueNode
    override lateinit var journey: Journey

    protected val logger: Logger by lazy { journey.config.logger }
    private var supportsJsonResponse: Boolean = false

    final override fun init(name: String, value: JsonElement) {
        if (name != Constants.DATA) return
        val input = value as? JsonObject
            ?: throw RestoreCredentialCallbackParseException("Restore credential data must be a JSON object")
        try {
            input.requireString(Constants.ACTION).let { action ->
                if (action != expectedAction) {
                    throw RestoreCredentialCallbackParseException("Unexpected restore credential action")
                }
            }
            if (input.requireString(Constants.CREDENTIAL_INTENT) != Constants.CREDENTIAL_INTENT_RESTORE) {
                throw RestoreCredentialCallbackParseException("Unexpected restore credential intent")
            }
            supportsJsonResponse =
                (input[Constants.SUPPORTS_JSON_RESPONSE] as? JsonPrimitive)?.booleanOrNull ?: false
            initialize(input)
        } catch (e: RestoreCredentialCallbackParseException) {
            throw e
        } catch (e: Exception) {
            throw RestoreCredentialCallbackParseException("Invalid restore credential data", e)
        }
    }

    protected abstract fun initialize(input: JsonObject)

    internal fun JsonObject.requireString(field: String): String =
        (this[field] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            ?: throw RestoreCredentialCallbackParseException("Missing or invalid field: $field")

    internal fun JsonObject.requireObject(field: String): JsonObject =
        this[field] as? JsonObject
            ?: throw RestoreCredentialCallbackParseException("Missing or invalid field: $field")

    internal fun JsonObject.optionalString(field: String): String? =
        (this[field] as? JsonPrimitive)?.contentOrNull

    protected fun valueCallback(value: String) {
        logger.d("Setting restore credential WebAuthn outcome")
        continueNode.callbacks.filterIsInstance<ValueCallback>()
            .find { it.id == Constants.WEB_AUTHN_OUTCOME }
            ?.let { it.value = value }
            ?: logger.w("Restore credential WebAuthn outcome callback not found")
    }

    protected fun formatOutcome(response: JsonObject, legacyData: String): String =
        if (supportsJsonResponse) {
            Json.encodeToString(
                RestoreCredentialJsonResponse(
                    response.optionalString(Constants.AUTHENTICATOR_ATTACHMENT)
                        ?: Constants.AUTHENTICATOR_PLATFORM,
                    legacyData,
                ),
            )
        } else {
            legacyData
        }

    protected fun handleError(error: Throwable) {
        logger.e("Restore credential operation failed: ${error::class.simpleName}")
        when (error) {
            is CreateCredentialUnsupportedException,
            is GetCredentialUnsupportedException,
            is CreateCredentialProviderConfigurationException,
            is GetCredentialProviderConfigurationException,
                -> valueCallback(Constants.ERROR_UNSUPPORTED)

            is CreateCredentialCancellationException,
            is GetCredentialCancellationException,
                -> setError(Constants.ERROR_NOT_ALLOWED, error.message)

            is NoCredentialException ->
                setError(Constants.ERROR_NOT_FOUND, error.message)

            is CreateRestoreCredentialDomException ->
                setError(error.domError::class.simpleName, error.message)

            is GetPublicKeyCredentialDomException ->
                setError(error.domError::class.simpleName, error.message)

            else -> setError(Constants.ERROR_UNKNOWN, error.message)
        }
    }

    private fun setError(error: String?, message: String?) {
        valueCallback("${Constants.ERROR_PREFIX}$error:$message")
    }
}
