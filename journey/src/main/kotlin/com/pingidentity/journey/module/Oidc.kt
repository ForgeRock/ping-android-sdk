/*
 * Copyright (c) 2024 - 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.journey.module

import android.net.Uri
import com.pingidentity.exception.ApiException
import com.pingidentity.journey.Constants.ACCEPT
import com.pingidentity.journey.Constants.ALLOW
import com.pingidentity.journey.Constants.APPLICATION_JSON
import com.pingidentity.journey.Constants.CSRF
import com.pingidentity.journey.Constants.DECISION
import com.pingidentity.journey.Constants.OIDC_CLIENT
import com.pingidentity.journey.Journey
import com.pingidentity.journey.SSOToken
import com.pingidentity.journey.journey
import com.pingidentity.journey.options
import com.pingidentity.journey.prepareUser
import com.pingidentity.network.isSuccess
import com.pingidentity.oidc.Constants.USER_CODE
import com.pingidentity.oidc.OidcClient
import com.pingidentity.oidc.OidcClientConfig
import com.pingidentity.oidc.OidcUser
import com.pingidentity.oidc.module.VERIFICATION_URI_COMPLETE
import com.pingidentity.oidc.module.deviceUserCode
import com.pingidentity.orchestrate.EmptySession
import com.pingidentity.orchestrate.Module
import com.pingidentity.orchestrate.SuccessNode

// Defines the OIDC module for handling OpenID Connect (OIDC) flows
val Oidc =
    Module.of(::OidcClientConfig) {

        init {
            // Propagate the HTTP client and logger configuration from the workflow to the module
            config.httpClient = journey.config.httpClient
            config.logger = journey.config.logger
            config.init()

            val clone = config.clone().also {
                // Update the session agent with the current session or an empty session
                it.updateAgent(
                    sessionAgent(
                        journey.options.cookie,
                        { journey.deleteSession() }) {
                        journey.session() ?: EmptySession
                    })
            }

            // Store the OIDC client in the shared context
            sharedContext[OIDC_CLIENT] = OidcClient(clone)
        }

        /*
         * Revalidate an approval URI before user-code extraction, fallback-session access, or POST.
         * Named Journey starts perform this check before authentication; direct generic/resumed
         * inputs rely on this mandatory sink check, which can run after authentication and session
         * persistence. Rejection throws IllegalArgumentException without an opt-out.
         */
        success { success ->
            val approvalUri = flowContext.getValue<Uri>(VERIFICATION_URI_COMPLETE)
            if (approvalUri != null) {
                val serverUrl = journey.options.let {
                    if (it.isServerUrlInitialized) it.serverUrl else null
                }
                approvalUriRejection(approvalUri, serverUrl)?.let { reason ->
                    logger.w("OidcDevice: device approval rejected: $reason")
                    throw IllegalArgumentException(reason)
                }
            }

            val successNode = SuccessNode(
                success.input,
                prepareUser(journey, OidcUser(journey.oidcClient()), success.session as SSOToken)
            )

            // Check if the user code is present before making the request
            val userCode = flowContext.deviceUserCode() ?: return@success successNode
            // The session value may be empty due to NoSession or re-run existing Journey,
            val existingSession = success.session.takeIf { it.value.isNotEmpty() } ?: journey.session() ?: success.session

            val response = httpClient.request {
                url = approvalUri.toString()
                header(ACCEPT, APPLICATION_JSON)
                header(journey.options.cookie, existingSession.value)
                form {
                    put(USER_CODE, userCode)
                    put(DECISION, ALLOW)
                    // csrf must equal the SSO token value (AM CSRF protection)
                    put(CSRF, existingSession.value)
                }
            }

            if (!response.status.isSuccess()) {
                logger.w("OidcDevice: device-user POST returned status ${response.status}")
                throw ApiException(response.status, response.body())
            }

            logger.i("OidcDevice: device authorization POST completed with status ${response.status}")
            successNode
        }

        // Defines the behavior for signing off the user
        signOff { request ->
            // Use the OIDC client to end the session
            journey.oidcClient().endSession()
            request
        }
    }

/**
 * Returns a safe structural reason when [uri] cannot receive a device approval for [serverUrl].
 * Both values must describe usable absolute HTTPS URIs with hosts; missing or malformed server
 * configuration fails closed. Hosts must match case-insensitively and effective ports must match
 * exactly, with omitted HTTPS ports treated as 443. Paths and queries are not compared.
 * Rejection reasons never contain either URI, query data, user codes, or credentials.
 */
internal fun approvalUriRejection(uri: Uri, serverUrl: String?): String? {
    val configuredUri = serverUrl?.let {
        runCatching { Uri.parse(it) }.getOrNull()
    } ?: return "Configured server URL is missing or malformed"
    val serverPort = effectiveHttpsPort(configuredUri)
        ?: return "Configured server URL must be an absolute HTTPS URL with a valid host and port"
    val approvalPort = effectiveHttpsPort(uri)
        ?: return "Device approval URI must be an absolute HTTPS URI with a valid host and port"

    if (!configuredUri.host.equals(uri.host, ignoreCase = true)) {
        return "Device approval URI host does not match configured server"
    }
    if (serverPort != approvalPort) {
        return "Device approval URI port does not match configured server"
    }
    return null
}

private fun effectiveHttpsPort(uri: Uri): Int? {
    if (!uri.scheme.equals("https", ignoreCase = true) || !uri.isHierarchical || uri.host.isNullOrBlank()) {
        return null
    }
    val port = runCatching { uri.port }.getOrNull() ?: return null
    // Uri.port returns -1 both when the port is absent and when an explicit port cannot be parsed.
    val hostAndPort = uri.encodedAuthority.orEmpty().substringAfterLast('@')
    // The bracket check prevents colons inside an IPv6 host being treated as a port separator.
    val portSeparator = hostAndPort.lastIndexOf(':')
    val hasNonEmptyPortText = portSeparator > hostAndPort.lastIndexOf(']') &&
        portSeparator < hostAndPort.lastIndex
    return when (port) {
        -1 -> if (hasNonEmptyPortText) null else 443
        in 1..65535 -> port
        else -> null
    }
}

/**
 * Retrieves the OIDC client for the current journey.
 */
fun Journey.oidcClient(): OidcClient {
    sharedContext.getValue<OidcClient>(OIDC_CLIENT)?.let {
        return it
    }
    throw IllegalStateException("Oidc module is not initialized")
}