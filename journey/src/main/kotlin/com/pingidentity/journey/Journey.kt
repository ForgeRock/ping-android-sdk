/*
 * Copyright (c) 2024 - 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.journey

import android.net.Uri
import android.os.LocaleList
import com.pingidentity.journey.Constants.ACCEPT_API_VERSION
import com.pingidentity.journey.Constants.ACCEPT_LANGUAGE
import com.pingidentity.journey.Constants.AUTH_INDEX_TYPE
import com.pingidentity.journey.Constants.AUTH_INDEX_VALUE
import com.pingidentity.journey.Constants.COOKIE
import com.pingidentity.journey.Constants.FORCE_AUTH
import com.pingidentity.journey.Constants.NO_SESSION
import com.pingidentity.journey.Constants.REALM
import com.pingidentity.journey.Constants.RESOURCE_2_1_PROTOCOL_1_0
import com.pingidentity.journey.Constants.SERVICE
import com.pingidentity.journey.Constants.START_REQUEST
import com.pingidentity.journey.Constants.SUSPENDED_ID
import com.pingidentity.journey.module.NodeTransform
import com.pingidentity.journey.module.Oidc
import com.pingidentity.journey.module.RequestUrl
import com.pingidentity.journey.module.Session
import com.pingidentity.journey.module.approvalUriRejection
import com.pingidentity.oidc.JsonConfigKey
import com.pingidentity.oidc.JsonConfigParser
import com.pingidentity.oidc.module.VERIFICATION_URI_COMPLETE
import com.pingidentity.oidc.update
import com.pingidentity.orchestrate.FailureNode
import com.pingidentity.orchestrate.Node
import com.pingidentity.orchestrate.Setup
import com.pingidentity.orchestrate.SharedContext
import com.pingidentity.orchestrate.Workflow
import com.pingidentity.orchestrate.WorkflowConfig
import com.pingidentity.orchestrate.module.CustomHeader
import com.pingidentity.utils.toAcceptLanguage
import kotlinx.serialization.json.JsonObject
import com.pingidentity.network.HttpRequest as Request

typealias Journey = Workflow

/**
 * JourneyConfig is a configuration class for the Journey workflow.
 *
 * @property serverUrl The URL of the server.
 * @property realm The realm to use (default is "root").
 * @property cookie The cookie name (default is "iPlanetDirectoryPro").
 */
class JourneyConfig : WorkflowConfig() {
    lateinit var serverUrl: String
    var realm: String = REALM
    var cookie: String = COOKIE

    /**
     * Whether [serverUrl] has been assigned. Reading [serverUrl] before it is assigned throws
     * `UninitializedPropertyAccessException`, so callers that need to fail gracefully check this
     * first. `isInitialized` is only usable from within the declaring class, hence this accessor.
     */
    internal val isServerUrlInitialized: Boolean
        get() = ::serverUrl.isInitialized
}

/**
 * Extension property to get the server URL from the JourneyConfig.
 */
val Journey.options: JourneyConfig
    get() = this.config as JourneyConfig

/**
 * Extension property to get the workflow from the Setup.
 */
val <T : Any> Setup<T>.journey: Journey
    get() = this.workflow

/**
 * Starts the authentication journey with the specified options.
 *
 * If [option] supplies a `verificationUriComplete`, it must be an absolute HTTPS URI whose ASCII
 * host and effective port match [JourneyConfig.serverUrl] (host comparison is case-insensitive;
 * an omitted HTTPS port is 443). [JourneyConfig.serverUrl] must also be a usable absolute HTTPS
 * URL with an ASCII host. Invalid approval input fails closed with no opt-out before initialization,
 * authentication, state changes, or network traffic. Configure custom approval domains through
 * [JourneyConfig.serverUrl].
 *
 * @param journeyName The name of the journey to start.
 * @param option A lambda function to configure additional options for the journey.
 * @return A Node representing the result of the journey start. Rejected approval input returns a
 * [FailureNode] whose cause is an [IllegalArgumentException].
 */
suspend fun Journey.start(journeyName: String, option: Option.() -> Unit = {}): Node {
    val journeyOption = Option().apply(option)
    val approvalUri = journeyOption.parameters[VERIFICATION_URI_COMPLETE] as? Uri
    if (approvalUri != null) {
        val serverUrl = options.let {
            if (it.isServerUrlInitialized) it.serverUrl else null
        }
        approvalUriRejection(approvalUri, serverUrl)?.let { reason ->
            config.logger.w("OidcDevice: device approval rejected: $reason")
            return FailureNode(IllegalArgumentException(reason))
        }
    }

    return start {
        START_REQUEST to fun Request.() {
            parameter(AUTH_INDEX_TYPE, SERVICE)
            parameter(AUTH_INDEX_VALUE, journeyName)
        }
        option(this, journeyOption)
    }
}

/**
 * Resumes the authentication journey with the specified URI and options.
 *
 * @param uri The URI to resume the journey from.
 * @param option A lambda function to configure additional options for the journey.
 * @return A Node representing the result of the journey resume.
 */
suspend fun Journey.resume(uri: Uri, option: Option.() -> Unit = {}): Node {
    return start {
        uri.getQueryParameter(SUSPENDED_ID)?.let {
            START_REQUEST to fun Request.() {
                parameter(SUSPENDED_ID, it)
            }
        }
        option(this, option)
    }
}

/**
 * Starts the authentication journey from a backchannel (transactional) URI received via
 * push notification, QR code, or deep link.
 *
 * The URI's `authIndexType` and `authIndexValue` query parameters are extracted and forwarded
 * to the AM authenticate endpoint. The URI's host is validated against [JourneyConfig.serverUrl]
 * to ensure the backchannel URI originated from the configured server. All other URI components
 * (path, realm) are ignored; the authenticate endpoint is always reconstructed from
 * [JourneyConfig.serverUrl] and [JourneyConfig.realm].
 *
 * Host validation only establishes that the URI names the configured server. It does not
 * establish that the transaction belongs to the current user, so confirm the transaction
 * details with the user before completing the journey.
 *
 * `authIndexType` is forwarded as supplied by the URI rather than restricted to `transaction`,
 * so this method also works if AM ever routes another `authIndexType` through a backchannel
 * `redirectUri`. See the AM Backchannel Authentication design (SDKS-4734) for the iOS
 * implementation this mirrors.
 *
 * @param backchannelUri The URI supplied by the backchannel initiation (e.g. from a push
 *   notification payload or QR code). Must be a hierarchical URI whose `authIndexType` and
 *   `authIndexValue` query parameters are present and non-blank.
 * @param option A lambda to configure additional options (e.g. [Option.forceAuth],
 *   [Option.noSession]) for this request.
 * @return A [Node] representing the result. Returns [FailureNode] immediately (without a
 *   network call) if the Journey is not configured with a [JourneyConfig] carrying a usable,
 *   absolute HTTP(S) [JourneyConfig.serverUrl], if the URI is opaque (non-hierarchical), if the
 *   URI host does not match [JourneyConfig.serverUrl], or if either required query parameter is
 *   absent or blank.
 */
suspend fun Journey.start(backchannelUri: Uri, option: Option.() -> Unit = {}): Node {
    val journeyConfig = config as? JourneyConfig
        ?: return FailureNode(IllegalArgumentException("JourneyConfig missing"))

    if (!journeyConfig.isServerUrlInitialized) {
        return FailureNode(IllegalArgumentException("JourneyConfig.serverUrl is not configured"))
    }

    val configUri = Uri.parse(journeyConfig.serverUrl)
    val configHost = configUri.host
    if ((configUri.scheme != "http" && configUri.scheme != "https") || configHost.isNullOrBlank()) {
        return FailureNode(
            IllegalArgumentException("JourneyConfig.serverUrl must be an absolute http(s) URL with a host")
        )
    }

    // Opaque URIs have no query string; getQueryParameter would throw UnsupportedOperationException.
    if (!backchannelUri.isHierarchical) {
        return FailureNode(IllegalArgumentException("Backchannel URI is not hierarchical"))
    }

    // Hostnames are case-insensitive, see RFC 3986 section 3.2.2.
    if (!configHost.equals(backchannelUri.host, ignoreCase = true)) {
        return FailureNode(IllegalArgumentException("Backchannel URI host does not match configured serverUrl"))
    }

    val authIndexType = backchannelUri.getQueryParameter(AUTH_INDEX_TYPE)
    val authIndexValue = backchannelUri.getQueryParameter(AUTH_INDEX_VALUE)
    if (authIndexType.isNullOrBlank() || authIndexValue.isNullOrBlank()) {
        return FailureNode(IllegalArgumentException("Missing authIndexType or authIndexValue"))
    }

    return start {
        START_REQUEST to fun Request.() {
            parameter(AUTH_INDEX_TYPE, authIndexType)
            parameter(AUTH_INDEX_VALUE, authIndexValue)
        }
        option(this, option)
    }
}

private fun option(context: SharedContext, block: Option.() -> Unit = {}) {
    option(context, Option().apply(block))
}

private fun option(context: SharedContext, option: Option) {
    context.apply {
        FORCE_AUTH to option.forceAuth
        NO_SESSION to option.noSession
        option.parameters.forEach { (key, value) ->
            this[key] = value
        }
    }
}

/**
 * Creates a new Journey instance with the provided configuration block.
 * @param block The configuration block for the Journey.
 * @return A new Journey instance.
 */
fun Journey(block: JourneyConfig.() -> Unit = {}): Journey {
    val config = JourneyConfig()

    // Apply default
    config.apply {
        module(CustomHeader) {
            header(ACCEPT_API_VERSION, RESOURCE_2_1_PROTOCOL_1_0)
            header(ACCEPT_LANGUAGE, LocaleList.getDefault().toAcceptLanguage())
        }
        module(RequestUrl)
        module(Session) // Persist the Session after success
        module(NodeTransform)
    }

    // Apply custom
    config.apply(block)

    /*
    config.apply {
        module(Cookie, mode = OverrideMode.IGNORE) {//Ignore if already exist
            //config.cookie is only available after config.apply(block)
            persist = mutableListOf(config.cookie)
        }
    }
     */

    return Journey(config)
}

/**
 * Creates a [Journey] instance from a JSON configuration.
 *
 * Journey-specific fields are nested under `journey`; OIDC fields under `oidc`. The `oidc` block
 * is optional: when it is absent, the Journey is created without the OIDC module (matching iOS),
 * and OIDC features such as token management and OIDC sign-off are unavailable. Example:
 * ```json
 * {
 *   "timeout": 30000,
 *   "log": "STANDARD",
 *   "journey": {
 *     "serverUrl": "https://openam.example.com/am",
 *     "realm": "alpha",
 *     "cookieName": "iPlanetDirectoryPro"
 *   },
 *   "oidc": {
 *     "clientId": "my-client-id",
 *     "discoveryEndpoint": "https://openam.example.com/am/oauth2/alpha/.well-known/openid-configuration",
 *     "scopes": ["openid", "profile"],
 *     "redirectUri": "myapp://oauth2redirect",
 *     "signOutRedirectUri": "myapp://logout",
 *     "refreshThreshold": 60,
 *     "loginHint": "user@example.com",
 *     "state": "custom-state",
 *     "nonce": "custom-nonce",
 *     "display": "page",
 *     "prompt": "login",
 *     "uiLocales": "en-US",
 *     "acrValues": "Level3",
 *     "par": true,
 *     "additionalParameters": { "max_age": "3600" },
 *     "openId": {
 *       "authorizationEndpoint": "https://openam.example.com/authorize",
 *       "tokenEndpoint": "https://openam.example.com/token",
 *       "userinfoEndpoint": "https://openam.example.com/userinfo",
 *       "endSessionEndpoint": "https://openam.example.com/logout",
 *       "revocationEndpoint": "https://openam.example.com/revoke"
 *     }
 *   }
 * }
 * ```
 *
 * @param json The JSON configuration object.
 * @return A [Result] containing the [Journey] instance or an exception if the configuration is invalid.
 */
fun Journey(json: JsonObject): Result<Journey> {
    return runCatching {
        val jsonConfigParser = JsonConfigParser(json)
        val journeyJsonConfig = JsonConfigParser(jsonConfigParser.required<JsonObject>(JsonConfigKey.JOURNEY))
        val oidcJsonConfig = jsonConfigParser.optional<JsonObject?>(JsonConfigKey.OIDC, null)
            ?.let { JsonConfigParser(it) }
        Journey {
            logger = jsonConfigParser.logLevel()
            timeout = jsonConfigParser.timeoutMillis()

            serverUrl = journeyJsonConfig.required<String>(JsonConfigKey.SERVER_URL)
            realm = journeyJsonConfig.optional<String>(JsonConfigKey.REALM, REALM)
            cookie = journeyJsonConfig.optional<String>(JsonConfigKey.COOKIE_NAME, COOKIE)

            oidcJsonConfig?.let {
                module(Oidc) {
                    clientId = it.required<String>(JsonConfigKey.CLIENT_ID)
                    discoveryEndpoint = it.required<String>(JsonConfigKey.DISCOVERY_ENDPOINT)
                    redirectUri = it.required<String>(JsonConfigKey.REDIRECT_URI)
                    scopes = it.scopeSet(JsonConfigKey.SCOPES)
                    update(it)
                }
            }
        }
    }
}

/**
 * Option class to configure additional options for the journey.
 *
 * @property forceAuth Whether to force authentication (default is false).
 * @property noSession Whether to return new session (default is false).
 * @property parameters Additional key-value parameters to include in the authorization request.
 */
data class Option(
    var forceAuth: Boolean = false,
    var noSession: Boolean = false,
    internal val parameters: MutableMap<String, Any> = mutableMapOf(),
) : MutableMap<String, Any> by parameters {

    infix fun String.to(value: Any) {
        this@Option[this] = value
    }
}