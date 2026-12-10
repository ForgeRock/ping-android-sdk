/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.restore.credential

import com.pingidentity.logger.Logger
import com.pingidentity.orchestrate.Module
import com.pingidentity.utils.PingDsl
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val HTTP_UNAUTHORIZED = 401

/**
 * Workflow module that removes the device's restore credential when the session ends.
 *
 * - On sign-off the restore credential is always cleared before the sign-off request is sent.
 * - When [RestoreCredentialConfig.clearOnUnauthorized] is enabled (default), an HTTP 401 observed
 *   on orchestrated traffic also clears the restore credential.
 *
 * Clearing is best-effort: a failure is logged without sensitive data and never blocks or
 * replaces the result of sign-off. Coroutine cancellation is always propagated.
 * Only traffic that flows through the workflow is observed; requests made by other HTTP
 * clients in the host application are not.
 *
 * The module deletes only the restore key. It does not call the plain
 * `ClearCredentialStateRequest()` that resets credential provider session state, since a 401 is
 * not always a sign-out; the host's sign-out flow should make that call, and also deactivate the
 * credential on the server.
 *
 * Register with `module(RestoreCredentialModule) { clearOnUnauthorized = true }`.
 */
val RestoreCredentialModule: Module<RestoreCredentialConfig> =
    Module.of(::RestoreCredentialConfig) {
        response { response ->
            if (config.clearOnUnauthorized && response.status == HTTP_UNAUTHORIZED) {
                logger.w("Unauthorized response received, clearing restore credential")
                clearBestEffort(config.client ?: defaultClient(logger), logger)
            }
        }

        signOff { request ->
            clearBestEffort(config.client ?: defaultClient(logger), logger)
            request
        }
    }

/**
 * Configuration for [RestoreCredentialModule].
 */
@PingDsl
class RestoreCredentialConfig {
    /**
     * Whether to clear the restore credential when an orchestrated response has HTTP status 401.
     * Default is `true`. Sign-off always clears regardless of this setting.
     */
    var clearOnUnauthorized: Boolean = true

    /** Client used to clear the restore credential, defaults to a client using the workflow logger. */
    internal var client: RestoreCredentialClient? = null
}

private fun defaultClient(logger: Logger): RestoreCredentialClient =
    RestoreCredentialClient { this.logger = logger }

/**
 * Clears the restore credential, logging a non-sensitive message on failure.
 * Cancellation of the calling coroutine is propagated; any other failure is swallowed.
 */
private suspend fun clearBestEffort(client: RestoreCredentialClient, logger: Logger) {
    try {
        client.clear().onFailure { error ->
            currentCoroutineContext().ensureActive()
            logger.w("Failed to clear restore credential: ${error::class.simpleName}")
        }
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        logger.w("Failed to clear restore credential: ${e::class.simpleName}")
    }
}
