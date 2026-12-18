/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.restore.credential

import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CreateRestoreCredentialRequest
import androidx.credentials.CreateRestoreCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetRestoreCredentialOption
import androidx.credentials.RestoreCredential
import androidx.credentials.exceptions.restorecredential.E2eeUnavailableException
import com.pingidentity.android.ContextProvider
import com.pingidentity.logger.Logger
import com.pingidentity.utils.PingDsl
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Credential Manager boundary for Android Restore Credentials.
 *
 * Applications use the Journey callbacks as the entry points:
 * [com.pingidentity.restore.credential.journey.RestoreCredentialRegistrationCallback.createRestoreKey]
 * and
 * [com.pingidentity.restore.credential.journey.RestoreCredentialAuthenticationCallback.authenticate].
 * The callbacks and [RestoreCredentialModule] use this client to create, retrieve, and clear the
 * restore credential. Only [clear] is public, for hosts that invalidate the server-side session
 * on their own and need to remove the restore key manually.
 *
 * The client handles the Android operation only. The host's relying-party server remains
 * responsible for WebAuthn registration, assertion verification, and credential lifecycle.
 */
class RestoreCredentialClient private constructor(
    private val config: RestoreCredentialClientConfig,
) {

    /**
     * Creates a restore credential from server-provided WebAuthn creation options.
     *
     * Cloud backup is enabled for the first attempt. An [E2eeUnavailableException] causes
     * exactly one retry with cloud backup disabled; other failures are returned unchanged.
     *
     * Coroutine cancellation is propagated and never triggers the fallback.
     *
     * @param input The WebAuthn public key credential creation options.
     * @param block Customizes the AndroidX restore credential creation request.
     * @return The parsed registration response, or the operation failure.
     */
    internal suspend fun create(
        input: JsonObject,
        block: RestoreCredentialCreationCustomizer.() -> Unit = {},
    ): Result<JsonObject> {
        val customizer = RestoreCredentialCreationCustomizer().apply(block)
        config.logger.d("Create restore credential: cloud backup attempt")
        return try {
            val response = createRestoreCredential(input, customizer, isCloudBackupEnabled = true)
            config.logger.d("Create restore credential: success")
            Result.success(response)
        } catch (e: E2eeUnavailableException) {
            currentCoroutineContext().ensureActive()
            config.logger.w("Create restore credential: cloud backup unavailable; local fallback", e)
            try {
                val response =
                    createRestoreCredential(input, customizer, isCloudBackupEnabled = false)
                config.logger.d("Create restore credential: local fallback success")
                Result.success(response)
            } catch (fallbackError: Exception) {
                currentCoroutineContext().ensureActive()
                config.logger.e("Create restore credential: local fallback failure", fallbackError)
                Result.failure(fallbackError)
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            config.logger.e("Create restore credential: failure", e)
            Result.failure(e)
        }
    }

    private suspend fun createRestoreCredential(
        input: JsonObject,
        customizer: RestoreCredentialCreationCustomizer,
        isCloudBackupEnabled: Boolean,
    ): JsonObject {
        val credentialManager = CredentialManager.create(ContextProvider.context)
        val request = customizer.customizer(
            CreateRestoreCredentialRequest(input.toString(), isCloudBackupEnabled),
        )
        val result = credentialManager.createCredential(
            context = ContextProvider.currentActivity,
            request = request,
        )
        return when (result) {
            is CreateRestoreCredentialResponse ->
                parseResponse(result.responseJson, "creation")

            else -> throw RestoreCredentialException("Unexpected credential creation response type")
        }
    }

    /**
     * Retrieves a restore credential using only a single restore option.
     *
     * Coroutine cancellation is propagated.
     *
     * @param input The WebAuthn public key credential request options.
     * @param block Customizes the AndroidX restore credential option.
     * @return The parsed authentication response, or the operation failure.
     */
    internal suspend fun retrieve(
        input: JsonObject,
        block: RestoreCredentialRetrievalCustomizer.() -> Unit = {},
    ): Result<JsonObject> {
        config.logger.d("Retrieve restore credential: started")
        return try {
            val customizer = RestoreCredentialRetrievalCustomizer().apply(block)
            val credentialManager = CredentialManager.create(ContextProvider.context)
            val option = customizer.customizer(GetRestoreCredentialOption(input.toString()))
            val result = credentialManager.getCredential(
                context = ContextProvider.currentActivity,
                request = GetCredentialRequest(listOf(option)),
            )
            when (val credential = result.credential) {
                is RestoreCredential -> {
                    val response = parseResponse(
                        credential.authenticationResponseJson,
                        "retrieval",
                    )
                    config.logger.d("Retrieve restore credential: success")
                    Result.success(response)
                }

                else -> throw RestoreCredentialException("Unexpected retrieved credential type")
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            config.logger.e("Retrieve restore credential: failure", e)
            Result.failure(e)
        }
    }

    /**
     * Clears only the restore credential state from the device and cloud backup.
     *
     * This sends a `TYPE_CLEAR_RESTORE_CREDENTIAL` request. It does not make the plain
     * `ClearCredentialStateRequest()` call that resets credential provider session state, does not
     * delete any local "restore key created" marker the host app keeps, and does not deactivate the
     * credential on the server. A sign-out flow should do those separately.
     *
     * Coroutine cancellation is propagated; any other failure is returned in the [Result].
     *
     * @return A successful unit result, or the clear operation failure.
     */
    suspend fun clear(): Result<Unit> {
        config.logger.d("Clear restore credential: started")
        return try {
            val credentialManager = CredentialManager.create(ContextProvider.context)
            credentialManager.clearCredentialState(
                ClearCredentialStateRequest(
                    ClearCredentialStateRequest.TYPE_CLEAR_RESTORE_CREDENTIAL,
                ),
            )
            config.logger.d("Clear restore credential: success")
            Result.success(Unit)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            config.logger.e("Clear restore credential: failure", e)
            Result.failure(e)
        }
    }

    private fun parseResponse(response: String, operation: String): JsonObject = try {
        Json.parseToJsonElement(response).jsonObject
    } catch (e: Exception) {
        throw RestoreCredentialException(
            "Restore credential $operation response is not a JSON object",
            e,
        )
    }

    companion object {
        /**
         * Creates a configured restore credential client.
         *
         * @param block Configures the client.
         * @return A new [RestoreCredentialClient].
         */
        operator fun invoke(
            block: RestoreCredentialClientConfig.() -> Unit = {},
        ): RestoreCredentialClient =
            RestoreCredentialClient(RestoreCredentialClientConfig().apply(block))
    }
}

/**
 * Customizes AndroidX restore credential creation requests.
 */
@PingDsl
class RestoreCredentialCreationCustomizer {
    internal var customizer: (CreateRestoreCredentialRequest) -> CreateRestoreCredentialRequest =
        { it }

    /**
     * Sets a transformation applied before each Credential Manager creation attempt.
     *
     * @param block The request transformation.
     */
    fun onCreateRestoreCredentialRequest(
        block: (CreateRestoreCredentialRequest) -> CreateRestoreCredentialRequest,
    ) {
        customizer = block
    }
}

/**
 * Customizes AndroidX restore credential retrieval options.
 */
@PingDsl
class RestoreCredentialRetrievalCustomizer {
    internal var customizer: (GetRestoreCredentialOption) -> GetRestoreCredentialOption = { it }

    /**
     * Sets a transformation applied to the single restore credential option.
     *
     * @param block The option transformation.
     */
    fun onGetRestoreCredentialOption(
        block: (GetRestoreCredentialOption) -> GetRestoreCredentialOption,
    ) {
        customizer = block
    }
}

/**
 * Configuration for [RestoreCredentialClient].
 */
@PingDsl
class RestoreCredentialClientConfig {
    /** Logger receiving non-sensitive operation categories. */
    var logger: Logger = Logger.logger
}

internal class RestoreCredentialException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
