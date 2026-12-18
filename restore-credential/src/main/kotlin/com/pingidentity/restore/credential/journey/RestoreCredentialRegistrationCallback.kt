/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.restore.credential.journey

import com.pingidentity.restore.credential.Constants
import com.pingidentity.restore.credential.RestoreCredentialCreationCustomizer
import com.pingidentity.restore.credential.base64DefaultToUrlSafe
import com.pingidentity.restore.credential.base64ToIntStr
import com.pingidentity.restore.credential.base64ToStr
import com.pingidentity.restore.credential.toBase64
import com.pingidentity.restore.credential.toBase64Str
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Creates a system-managed restore key for a Journey registration callback. */
class RestoreCredentialRegistrationCallback :
    RestoreCredentialCallback(Constants.ACTION_REGISTRATION) {

    /** The transformed WebAuthn public key credential creation options. */
    public lateinit var publicKeyCredentialCreationOptions: JsonObject
        private set

    override fun initialize(input: JsonObject) {
        publicKeyCredentialCreationOptions = transform(input)
    }

    /**
     * Creates a restore credential and submits the formatted attestation to `webAuthnOutcome`.
     *
     * @param deviceName Device label appended to the legacy attestation response.
     * @param block Customizes the AndroidX restore credential creation request.
     * @return The parsed attestation response, or the operation/formatting failure.
     */
    suspend fun createRestoreKey(
        deviceName: String = "RestoreCredential",
        block: RestoreCredentialCreationCustomizer.() -> Unit = {},
    ): Result<JsonObject> {
        val result = try {
            RestoreCredentialClientProvider.factory(logger).create(
                publicKeyCredentialCreationOptions,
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
            val attestation = response.requireObject(Constants.RESPONSE)
            val data = listOf(
                attestation.requireString(Constants.CLIENT_DATA_JSON).base64ToStr(),
                attestation.requireString(Constants.ATTESTATION_OBJECT).base64ToIntStr(),
                response.requireString(Constants.RAW_ID),
                deviceName,
            ).joinToString(Constants.DATA_SEPARATOR)
            currentCoroutineContext().ensureActive()
            valueCallback(formatOutcome(response, data))
            result
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val failure = e as? RestoreCredentialCallbackParseException
                ?: RestoreCredentialCallbackParseException(
                    "Invalid restore credential creation response",
                    e,
                )
            handleError(failure)
            Result.failure(failure)
        }
    }

    private fun transform(input: JsonObject): JsonObject {
        val challenge = input.requireString(Constants.CHALLENGE).base64DefaultToUrlSafe()
        val timeout = input.optionalString(Constants.TIMEOUT)?.let {
            it.toIntOrNull()
                ?: throw RestoreCredentialCallbackParseException("Missing or invalid field: timeout")
        } ?: Constants.DEFAULT_TIMEOUT
        val params = input[Constants.PUB_KEY_CRED_PARAMS] as? JsonArray
            ?: throw RestoreCredentialCallbackParseException(
                "Missing or invalid field: ${Constants.PUB_KEY_CRED_PARAMS}"
            )

        return buildJsonObject {
            put(Constants.CHALLENGE, challenge)
            put(Constants.TIMEOUT, timeout)
            put(
                Constants.ATTESTATION,
                input.optionalString(Constants.ATTESTATION_PREFERENCE)
                    ?: Constants.DEFAULT_ATTESTATION,
            )
            putJsonObject(Constants.RP) {
                put(Constants.NAME, input.requireString(Constants.RELYING_PARTY_NAME))
                put(Constants.ID, input.requireString(Constants.RELYING_PARTY_ID))
            }
            putJsonObject(Constants.USER) {
                put(Constants.ID, input.requireString(Constants.USER_ID).toBase64Str())
                put(Constants.NAME, input.requireString(Constants.USER_NAME))
                put(Constants.DISPLAY_NAME, input.requireString(Constants.DISPLAY_NAME))
            }
            put(
                Constants.PUB_KEY_CRED_PARAMS,
                JsonArray(
                    params.map { element ->
                        val parameter = element as? JsonObject
                            ?: throw RestoreCredentialCallbackParseException(
                                "Invalid public key credential parameter"
                            )
                        val algorithm = (parameter[Constants.ALG] as? JsonPrimitive)?.intOrNull
                            ?: throw RestoreCredentialCallbackParseException(
                                "Missing or invalid credential algorithm"
                            )
                        parameter.requireString(Constants.TYPE)
                        JsonObject(parameter + (Constants.ALG to JsonPrimitive(algorithm)))
                    },
                ),
            )
            put(
                Constants.EXCLUDE_CREDENTIALS,
                input.transformCredentialDescriptors(Constants.EXCLUDE_CREDENTIALS),
            )
            val selection = input[Constants.AUTHENTICATOR_SELECTION]?.let {
                it as? JsonObject
                    ?: throw RestoreCredentialCallbackParseException(
                        "Invalid authenticator selection"
                    )
            }.orEmpty()
            put(
                Constants.AUTHENTICATOR_SELECTION,
                JsonObject(
                    selection + mapOf(
                        Constants.USER_VERIFICATION to JsonPrimitive(
                            selection[Constants.USER_VERIFICATION]?.let(::requireContent)
                                ?: Constants.DEFAULT_USER_VERIFICATION,
                        ),
                    ),
                ),
            )
            (input[Constants.EXTENSIONS] as? JsonObject)?.let {
                put(Constants.EXTENSIONS, it)
            }
        }
    }
}

internal fun JsonObject.transformCredentialDescriptors(field: String): JsonArray {
    val descriptors = this[field]?.let {
        it as? JsonArray
            ?: throw RestoreCredentialCallbackParseException("Invalid credential descriptor list")
    } ?: return JsonArray(emptyList())
    return JsonArray(
        descriptors.map { element ->
            val descriptor = element as? JsonObject
                ?: throw RestoreCredentialCallbackParseException("Invalid credential descriptor")
            (descriptor[Constants.TYPE] as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() }
                ?: throw RestoreCredentialCallbackParseException(
                    "Missing or invalid credential descriptor type"
                )
            JsonObject(descriptor + (Constants.ID to JsonPrimitive(descriptor.descriptorId())))
        },
    )
}

/**
 * Normalizes a credential descriptor id to unpadded base64url. The id is either a JSON array of
 * signed byte values or a base64/base64url string.
 */
private fun JsonObject.descriptorId(): String = when (val id = this[Constants.ID]) {
    is JsonArray -> {
        val bytes = ByteArray(id.size) { index ->
            val value = (id[index] as? JsonPrimitive)?.intOrNull
                ?: throw RestoreCredentialCallbackParseException(
                    "Invalid credential descriptor byte"
                )
            if (value !in Byte.MIN_VALUE..Byte.MAX_VALUE) {
                throw RestoreCredentialCallbackParseException(
                    "Invalid credential descriptor byte"
                )
            }
            value.toByte()
        }
        bytes.toBase64()
    }

    is JsonPrimitive -> id.takeIf { it.isString && it.content.isNotEmpty() }?.content
        ?.let { encoded ->
            try {
                encoded.replace('-', '+').replace('_', '/').trimEnd('=')
                    .let { it + "=".repeat((4 - it.length % 4) % 4) }
                    .base64DefaultToUrlSafe()
            } catch (e: IllegalArgumentException) {
                throw RestoreCredentialCallbackParseException(
                    "Invalid credential descriptor id encoding",
                    e,
                )
            }
        }
        ?: throw RestoreCredentialCallbackParseException(
            "Missing or invalid credential descriptor id"
        )

    else -> throw RestoreCredentialCallbackParseException(
        "Missing or invalid credential descriptor id"
    )
}

private fun JsonObject?.orEmpty(): JsonObject = this ?: JsonObject(emptyMap())

private fun requireContent(element: kotlinx.serialization.json.JsonElement): String =
    (element as? JsonPrimitive)?.content
        ?: throw RestoreCredentialCallbackParseException("Invalid authenticator selection")
