/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.restore.credential.journey

import com.pingidentity.restore.credential.Constants
import com.pingidentity.restore.credential.RestoreCredentialRetrievalCustomizer
import com.pingidentity.restore.credential.base64DefaultToUrlSafe
import com.pingidentity.restore.credential.base64ToIntStr
import com.pingidentity.restore.credential.base64ToStr
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Retrieves and submits a system-managed restore credential for a Journey sign-in callback. */
class RestoreCredentialAuthenticationCallback :
    RestoreCredentialCallback(Constants.ACTION_AUTHENTICATION) {

    /** The transformed WebAuthn public key credential request options. */
    lateinit var publicKeyCredentialRequestOptions: JsonObject
        private set

    override fun initialize(input: JsonObject) {
        publicKeyCredentialRequestOptions = transform(input)
    }

    /**
     * Retrieves a restore credential and submits the formatted assertion to `webAuthnOutcome`.
     *
     * @param block Customizes the AndroidX restore credential option.
     * @return The parsed assertion response, or the operation/formatting failure.
     */
    suspend fun authenticate(
        block: RestoreCredentialRetrievalCustomizer.() -> Unit = {},
    ): Result<JsonObject> {
        val result = try {
            RestoreCredentialClientProvider.factory(logger).retrieve(
                publicKeyCredentialRequestOptions,
                block,
            )
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Result.failure(e)
        }

        result.exceptionOrNull()?.let { error ->
            currentCoroutineContext().ensureActive()
            handleError(error)
            return result
        }

        return try {
            val response = result.getOrThrow()
            val assertion = response.requireObject(Constants.RESPONSE)
            val data = listOf(
                assertion.requireString(Constants.CLIENT_DATA_JSON).base64ToStr(),
                assertion.requireString(Constants.AUTHENTICATOR_DATA).base64ToIntStr(),
                assertion.requireString(Constants.SIGNATURE).base64ToIntStr(),
                response.requireString(Constants.RAW_ID),
                assertion.optionalString(Constants.USER_HANDLE)?.base64ToStr() ?: "",
            ).joinToString(Constants.DATA_SEPARATOR)
            currentCoroutineContext().ensureActive()
            valueCallback(formatOutcome(response, data))
            result
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val failure = e as? RestoreCredentialCallbackParseException
                ?: RestoreCredentialCallbackParseException(
                    "Invalid restore credential authentication response",
                    e,
                )
            handleError(failure)
            Result.failure(failure)
        }
    }

    private fun transform(input: JsonObject): JsonObject = buildJsonObject {
        put(
            Constants.CHALLENGE,
            input.requireString(Constants.CHALLENGE).base64DefaultToUrlSafe(),
        )
        put(
            Constants.TIMEOUT,
            input.optionalString(Constants.TIMEOUT)?.let {
                it.toIntOrNull()
                    ?: throw RestoreCredentialCallbackParseException(
                        "Missing or invalid field: ${Constants.TIMEOUT}"
                    )
            } ?: Constants.DEFAULT_TIMEOUT,
        )
        put(Constants.RP_ID, input.requireString(Constants.RELYING_PARTY_ID))
        put(
            Constants.ALLOW_CREDENTIALS,
            input.transformCredentialDescriptors(Constants.ALLOW_CREDENTIALS),
        )
        put(
            Constants.USER_VERIFICATION,
            input.optionalString(Constants.USER_VERIFICATION)
                ?: Constants.DEFAULT_USER_VERIFICATION,
        )
        (input[Constants.EXTENSIONS] as? JsonObject)?.let {
            put(Constants.EXTENSIONS, it)
        }
    }
}

