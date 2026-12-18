/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.journey.callback

import android.app.Activity
import android.content.Context
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.RestoreCredential
import com.pingidentity.android.ContextProvider
import com.pingidentity.journey.CallbackInitializer
import com.pingidentity.journey.Journey
import com.pingidentity.journey.SSOToken
import com.pingidentity.journey.authenticateHeader
import com.pingidentity.journey.authorizeResponseHeaders
import com.pingidentity.journey.headers
import com.pingidentity.journey.module.Oidc
import com.pingidentity.journey.module.Session
import com.pingidentity.journey.module.session
import com.pingidentity.journey.openIdConfigurationResponse
import com.pingidentity.journey.plugin.callbacks
import com.pingidentity.journey.session
import com.pingidentity.journey.sessionResponse
import com.pingidentity.journey.start
import com.pingidentity.journey.tokeResponse
import com.pingidentity.journey.user
import com.pingidentity.logger.CONSOLE
import com.pingidentity.logger.Logger
import com.pingidentity.network.ktor.KtorHttpClient
import com.pingidentity.oidc.Token
import com.pingidentity.orchestrate.ContinueNode
import com.pingidentity.orchestrate.ErrorNode
import com.pingidentity.orchestrate.SuccessNode
import com.pingidentity.restore.credential.RestoreCredentialModule
import com.pingidentity.restore.credential.journey.RestoreCredentialAuthenticationCallback
import com.pingidentity.storage.MemoryStorage
import com.pingidentity.storage.Storage
import com.pingidentity.utils.Result
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.utils.io.ByteReadChannel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Exercises the restore credential Journey flow end to end against a mocked AIC server.
 *
 * Only the platform Credential Manager and the context provider are mocked; the restore
 * credential client, callback routing, the wire format of `webAuthnOutcome`, the Journey pipeline, session persistence, the OIDC
 * token exchange and the lifecycle module run for real. Server-side assertion verification is
 * not covered: the mock server accepts any outcome that matches the expected legacy format.
 */
@RunWith(RobolectricTestRunner::class)
class RestoreCredentialJourneyIntegrationTest {

    private enum class Scenario { RESTORED, STEP_UP, UNAUTHORIZED, SERVER_ERROR }

    private val mockContext: Context = mockk()
    private val activity: Activity = mockk(relaxed = true)
    private val credentialManager: CredentialManager = mockk(relaxed = true)
    private var scenario = Scenario.RESTORED
    private lateinit var engine: MockEngine

    @BeforeTest
    fun setUp() {
        CallbackInitializer().create(mockContext)
        com.pingidentity.restore.credential.journey.CallbackInitializer().create(mockContext)

        // The real restore credential client runs; only its platform boundary is mocked.
        mockkObject(ContextProvider)
        every { ContextProvider.context } returns mockContext
        every { ContextProvider.currentActivity } returns activity
        mockkObject(CredentialManager.Companion)
        every { CredentialManager.create(any()) } returns credentialManager
        coEvery {
            credentialManager.getCredential(activity, any<GetCredentialRequest>())
        } returns restoreResponse(assertion().toString())
        coEvery { credentialManager.clearCredentialState(any()) } returns Unit

        scenario = Scenario.RESTORED
        engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/.well-known/openid-configuration" ->
                    respond(openIdConfigurationResponse(), HttpStatusCode.OK, headers)

                "/access_token" -> respond(tokeResponse(), HttpStatusCode.OK, headers)
                "/authorize" -> respond("", HttpStatusCode.Found, authorizeResponseHeaders)
                "/am/json/realms/root/sessions" -> respond("", HttpStatusCode.OK, headers)
                "/am/json/realms/root/authenticate" -> authenticate(request.body)
                else -> respond(ByteReadChannel(""), HttpStatusCode.InternalServerError)
            }
        }
    }

    @AfterTest
    fun tearDown() {
        unmockkAll()
        engine.close()
    }

    @Test
    fun `restored assertion yields SuccessNode with session and usable OIDC token`() = runTest {
        val journey = journey()

        val first = journey.start("restore")
        assertTrue(first is ContinueNode)
        val callback = first.callbacks.filterIsInstance<RestoreCredentialAuthenticationCallback>()
            .single()
        assertEquals(
            "q-8_",
            callback.publicKeyCredentialRequestOptions["challenge"]?.jsonPrimitive?.content,
        )

        // The Credential Manager retrieval is mocked; formatting and submission run for real.
        assertTrue(callback.authenticate().isSuccess)
        val outcome = first.callbacks.filterIsInstance<HiddenValueCallback>().single()
        assertEquals(EXPECTED_OUTCOME, outcome.value)

        val node = first.next()

        assertTrue(node is SuccessNode)
        assertEquals("Dummy Session Token", node.session.value)
        assertEquals("Dummy Session Token", journey.session()?.value)

        // The authenticate submission carried the restore assertion outcome, nothing else
        val body = Json.parseToJsonElement(
            (engine.requestHistory.last { it.url.encodedPath.endsWith("/authenticate") }.body
                as TextContent).text,
        ).jsonObject
        assertEquals("authIdValue", body["authId"]?.jsonPrimitive?.content)
        val submitted = body["callbacks"]!!.jsonArray.mapNotNull {
            it.jsonObject["input"]?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("value")?.jsonPrimitive?.content
        }
        assertTrue(EXPECTED_OUTCOME in submitted)

        // The existing OIDC exchange runs against the established session
        val user = journey.user()
        assertNotNull(user)
        val token = user.token()
        assertTrue(token is Result.Success)
        assertEquals("Dummy AccessToken", token.value.accessToken)
        assertEquals("Dummy Session Token", user.session().value)
        assertTrue(engine.requestHistory.any { it.url.encodedPath == "/access_token" })

        // A successful restore is not a reason to clear the credential
        verifyClears(0)
    }

    @Test
    fun `step up callback response yields ContinueNode and no session or token`() = runTest {
        scenario = Scenario.STEP_UP
        val tokenStorage = MemoryStorage<Token>()
        val sessionStorage = MemoryStorage<SSOToken>()
        val journey = journey(tokenStorage, sessionStorage)

        val first = journey.start("restore")
        assertTrue(first is ContinueNode)
        first.callbacks.filterIsInstance<RestoreCredentialAuthenticationCallback>().single()
            .authenticate()

        val node = first.next()

        // MFA is requested interactively: still a ContinueNode, never a silent success
        assertTrue(node is ContinueNode)
        assertTrue(node.callbacks.single() is PasswordCallback)
        assertNull(journey.session())
        assertNull(journey.user())
        assertNull(sessionStorage.get())
        assertNull(tokenStorage.get())
        assertFalse(engine.requestHistory.any { it.url.encodedPath == "/access_token" })
        verifyClears(0)
    }

    @Test
    fun `server rejection yields ErrorNode without session or token and clears on 401 when enabled`() = runTest {
        scenario = Scenario.UNAUTHORIZED
        val journey = journey(clearOnUnauthorized = true)

        val first = journey.start("restore")
        assertTrue(first is ContinueNode)
        first.callbacks.filterIsInstance<RestoreCredentialAuthenticationCallback>().single()
            .authenticate()

        val node = first.next()

        assertTrue(node is ErrorNode)
        assertEquals("Login failure", node.message)
        assertNull(journey.session())
        assertNull(journey.user())
        assertFalse(engine.requestHistory.any { it.url.encodedPath == "/access_token" })
        // RestoreCredentialModule observed the orchestrated 401
        verifyClears(1)
    }

    @Test
    fun `server rejection does not clear on 401 by default`() = runTest {
        scenario = Scenario.UNAUTHORIZED
        val journey = journey()

        val first = journey.start("restore")
        assertTrue(first is ContinueNode)
        first.callbacks.filterIsInstance<RestoreCredentialAuthenticationCallback>().single()
            .authenticate()

        val node = first.next()

        // A failed login step returns 401, which must not delete a valid restore key
        assertTrue(node is ErrorNode)
        verifyClears(0)
    }

    @Test
    fun `server failure yields ErrorNode without session or token and does not clear`() = runTest {
        scenario = Scenario.SERVER_ERROR
        val journey = journey()

        val first = journey.start("restore")
        assertTrue(first is ContinueNode)
        first.callbacks.filterIsInstance<RestoreCredentialAuthenticationCallback>().single()
            .authenticate()

        val node = first.next()

        assertTrue(node is ErrorNode)
        assertEquals("Server error", node.message)
        assertNull(journey.session())
        assertNull(journey.user())
        verifyClears(0)
    }

    @Test
    fun `signOff clears the restore credential and still revokes the session`() = runTest {
        val journey = journey()
        val first = journey.start("restore")
        assertTrue(first is ContinueNode)
        first.callbacks.filterIsInstance<RestoreCredentialAuthenticationCallback>().single()
            .authenticate()
        assertTrue(first.next() is SuccessNode)

        journey.signOff()

        verifyClears(1)
        assertNull(journey.session())
        // The sign-off request to the server still happened after the clear
        assertTrue(engine.requestHistory.last().url.encodedPath.endsWith("/sessions"))
    }

    // RestoreCredential has no public constructor, so the platform result is mocked.
    private fun restoreResponse(authenticationResponseJson: String): GetCredentialResponse {
        val restoreCredential = mockk<RestoreCredential> {
            every { this@mockk.authenticationResponseJson } returns authenticationResponseJson
        }
        return mockk { every { credential } returns restoreCredential }
    }

    private fun verifyClears(count: Int) {
        coVerify(exactly = count) {
            credentialManager.clearCredentialState(
                match<ClearCredentialStateRequest> {
                    it.requestType == ClearCredentialStateRequest.TYPE_CLEAR_RESTORE_CREDENTIAL
                },
            )
        }
        coVerify(exactly = count) { credentialManager.clearCredentialState(any()) }
    }

    private fun journey(
        tokenStorage: Storage<Token> = MemoryStorage(),
        sessionStorage: Storage<SSOToken> = MemoryStorage(),
        clearOnUnauthorized: Boolean = false,
    ) = Journey {
        serverUrl = "http://localhost/am"
        logger = Logger.CONSOLE
        httpClient = KtorHttpClient(HttpClient(engine) { followRedirects = false })
        module(Oidc) {
            clientId = "test"
            discoveryEndpoint = "http://localhost/.well-known/openid-configuration"
            scopes = mutableSetOf("openid", "email", "address")
            redirectUri = "http://localhost:8080"
            storage = { tokenStorage }
        }
        module(Session) {
            storage = { sessionStorage }
        }
        module(RestoreCredentialModule) {
            this.clearOnUnauthorized = clearOnUnauthorized
        }
    }

    private fun io.ktor.client.engine.mock.MockRequestHandleScope.authenticate(
        body: Any,
    ): io.ktor.client.request.HttpResponseData {
        val submitted = (body as? TextContent)?.text?.let {
            Json.parseToJsonElement(it).jsonObject["callbacks"]?.jsonArray
        }
        // No submitted callbacks means this is the start of the journey
        if (submitted == null) {
            return respond(restoreChallenge(), HttpStatusCode.OK, authenticateHeader)
        }
        return when (scenario) {
            Scenario.RESTORED -> {
                val outcomeMatches = submitted.any {
                    it.jsonObject["input"]?.jsonArray?.firstOrNull()?.jsonObject
                        ?.get("value")?.jsonPrimitive?.content == EXPECTED_OUTCOME
                }
                if (outcomeMatches) {
                    respond(sessionResponse(), HttpStatusCode.OK, authenticateHeader)
                } else {
                    respond(unauthorizedBody(), HttpStatusCode.Unauthorized, authenticateHeader)
                }
            }

            Scenario.STEP_UP -> respond(stepUpChallenge(), HttpStatusCode.OK, authenticateHeader)
            Scenario.UNAUTHORIZED ->
                respond(unauthorizedBody(), HttpStatusCode.Unauthorized, authenticateHeader)

            Scenario.SERVER_ERROR ->
                respond(
                    ByteReadChannel("""{"code":500,"message":"Server error"}"""),
                    HttpStatusCode.InternalServerError,
                    authenticateHeader,
                )
        }
    }

    private companion object {
        // clientDataJSON::authenticatorData(signed bytes)::signature(signed bytes)::rawId::userHandle
        const val EXPECTED_OUTCOME =
            "{\"type\":\"webauthn.get\"}::-93,99,102,109,116,100,110,111,110,101" +
                "::-93,99,102,109,116,100,110,111,110,101::raw-id::user-handle"

        fun unauthorizedBody() =
            ByteReadChannel("""{"code":401,"reason":"Unauthorized","message":"Login failure"}""")

        fun assertion(): JsonObject = buildJsonObject {
            put("rawId", "raw-id")
            putJsonObject("response") {
                put("clientDataJSON", "eyJ0eXBlIjoid2ViYXV0aG4uZ2V0In0")
                put("authenticatorData", "o2NmbXRkbm9uZQ")
                put("signature", "o2NmbXRkbm9uZQ")
                put("userHandle", "dXNlci1oYW5kbGU")
            }
        }

        fun restoreChallenge() = ByteReadChannel(
            """
            {
              "authId": "authIdValue",
              "callbacks": [
                {
                  "type": "MetadataCallback",
                  "output": [
                    {
                      "name": "data",
                      "value": {
                        "_action": "android_restore_credentials_sign_in",
                        "credentialIntent": "RESTORE_CREDENTIAL",
                        "challenge": "q+8/",
                        "timeout": "120000",
                        "relyingPartyId": "example.com",
                        "allowCredentials": []
                      }
                    }
                  ],
                  "_id": 0
                },
                {
                  "type": "HiddenValueCallback",
                  "output": [
                    { "name": "value", "value": "false" },
                    { "name": "id", "value": "webAuthnOutcome" }
                  ],
                  "input": [ { "name": "IDToken2", "value": "webAuthnOutcome" } ],
                  "_id": 1
                }
              ]
            }
            """,
        )

        fun stepUpChallenge() = ByteReadChannel(
            """
            {
              "authId": "stepUpAuthId",
              "callbacks": [
                {
                  "type": "PasswordCallback",
                  "output": [ { "name": "prompt", "value": "One Time Password" } ],
                  "input": [ { "name": "IDToken1", "value": "" } ],
                  "_id": 0
                }
              ]
            }
            """,
        )
    }
}
