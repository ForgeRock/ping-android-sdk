/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.journey

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import com.pingidentity.exception.ApiException
import com.pingidentity.journey.callback.NameCallback
import com.pingidentity.journey.callback.PasswordCallback
import com.pingidentity.journey.module.Oidc
import com.pingidentity.journey.module.Session
import com.pingidentity.journey.plugin.callbacks
import com.pingidentity.logger.CONSOLE
import com.pingidentity.logger.Logger
import com.pingidentity.network.ktor.KtorHttpClient
import com.pingidentity.oidc.Token
import com.pingidentity.oidc.module.VERIFICATION_URI_COMPLETE
import com.pingidentity.orchestrate.ContinueNode
import com.pingidentity.orchestrate.FailureNode
import com.pingidentity.orchestrate.Node
import com.pingidentity.orchestrate.SuccessNode
import com.pingidentity.storage.MemoryStorage
import com.pingidentity.storage.Storage
import com.pingidentity.testrail.TestRailWatcher
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.forms.FormDataContent
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.utils.io.ByteReadChannel
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Rule
import org.junit.rules.TestWatcher
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class JourneyDeviceApprovalGuardTest {
    @JvmField
    @Rule
    val watcher: TestWatcher = TestRailWatcher

    private lateinit var mockEngine: MockEngine

    @BeforeTest
    fun setUp() {
        CallbackInitializer().create(mockk<Context>())
        mockEngine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/.well-known/openid-configuration" ->
                    respond(openIdConfigurationResponse(), HttpStatusCode.OK, headers)

                "/am/json/realms/root/authenticate" -> {
                    if (request.body is TextContent) {
                        val json = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                        if ((json["callbacks"]?.jsonArray?.size ?: 0) == 2) {
                            return@MockEngine respond(
                                sessionResponse(),
                                HttpStatusCode.OK,
                                authenticateHeader
                            )
                        }
                    }
                    respond(authenticate(), HttpStatusCode.OK, authenticateHeader)
                }

                "/deviceFlow" -> respond("", HttpStatusCode.OK, headers)
                else -> respond(ByteReadChannel(""), HttpStatusCode.InternalServerError)
            }
        }
    }

    @AfterTest
    fun tearDown() {
        mockEngine.close()
    }

    @Test
    fun `named start rejects attacker approval host before initialization or side effects`() = runTest {
        val sessionStorage = MemoryStorage<SSOToken>()
        val tokenStorage = MemoryStorage<Token>()
        val journey = approvalJourney(
            sessionStorage = sessionStorage,
            tokenStorage = tokenStorage
        )

        val node = journey.start("myLogin") {
            VERIFICATION_URI_COMPLETE to
                "https://attacker.example/deviceFlow?user_code=WDJB-MJHT".toUri()
        }

        assertApprovalRejected(node)
        assertTrue(mockEngine.requestHistory.isEmpty())
        assertNull(sessionStorage.get())
        assertNull(tokenStorage.get())
        assertTrue(journey.sharedContext.map.isEmpty())
    }

    @Test
    fun `named start rejects HTTP and mismatched approval ports before any request`() = runTest {
        listOf(
            "http://localhost/deviceFlow?user_code=WDJB-MJHT",
            "https://localhost:8443/deviceFlow?user_code=WDJB-MJHT",
            "https://localhost:2147483648/deviceFlow?user_code=WDJB-MJHT"
        ).forEach { approvalUri ->
            val sessionStorage = MemoryStorage<SSOToken>()
            val journey = approvalJourney(sessionStorage = sessionStorage)

            val node = journey.start("myLogin") {
                VERIFICATION_URI_COMPLETE to approvalUri.toUri()
            }

            assertApprovalRejected(node)
            assertNull(sessionStorage.get())
            assertTrue(journey.sharedContext.map.isEmpty())
        }

        assertTrue(mockEngine.requestHistory.isEmpty())
    }

    @Test
    fun `named start fails closed for unusable or uninitialized server configuration`() = runTest {
        listOf(
            null,
            "localhost/am",
            "http://localhost/am",
            "https:///am",
            "https://localhost:invalid/am",
            "https://localhost:2147483648/am"
        ).forEach { serverUrl ->
            val sessionStorage = MemoryStorage<SSOToken>()
            val journey = approvalJourney(serverUrl = serverUrl, sessionStorage = sessionStorage)

            val node = journey.start("myLogin") {
                VERIFICATION_URI_COMPLETE to "https://localhost/deviceFlow?user_code=WDJB-MJHT".toUri()
            }

            assertApprovalRejected(node)
            assertNull(sessionStorage.get())
            assertTrue(journey.sharedContext.map.isEmpty())
        }

        assertTrue(mockEngine.requestHistory.isEmpty())
    }

    @Test
    fun `named start accepts uppercase approval host with explicit default HTTPS port`() = runTest {
        val journey = approvalJourney()

        val node = journey.start("myLogin") {
            VERIFICATION_URI_COMPLETE to "https://LOCALHOST:443/deviceFlow?user_code=WDJB-MJHT".toUri()
        }

        val continueNode = assertIs<ContinueNode>(node)
        assertContains(mockEngine.requestHistory.map { it.url.encodedPath }, "/am/json/realms/root/authenticate")

        val success = continueNode.complete()
        assertIs<SuccessNode>(success)
        val approvalRequest = mockEngine.requestHistory.last()
        assertEquals("/deviceFlow", approvalRequest.url.encodedPath)
        val body = approvalRequest.body as FormDataContent
        assertEquals("WDJB-MJHT", body.formData["user_code"])
        assertEquals("allow", body.formData["decision"])
        assertEquals("Dummy Session Token", body.formData["csrf"])
        assertEquals("Dummy Session Token", approvalRequest.headers["iPlanetDirectoryPro"])
    }

    @Test
    fun `rejected options preserve existing session and do not affect later valid start`() = runTest {
        val existingSession = SSOTokenImpl(
            value = "Existing Session Token",
            successUrl = "/existing",
            realm = "root"
        )
        val sessionStorage = MemoryStorage<SSOToken>().apply { save(existingSession) }
        val tokenStorage = MemoryStorage<Token>()
        val journey = approvalJourney(
            sessionStorage = sessionStorage,
            tokenStorage = tokenStorage
        )

        val rejected = journey.start("myLogin") {
            forceAuth = true
            noSession = true
            VERIFICATION_URI_COMPLETE to "https://attacker.example/deviceFlow".toUri()
        }

        assertApprovalRejected(rejected)
        assertSame(existingSession, sessionStorage.get())
        assertNull(tokenStorage.get())
        assertTrue(mockEngine.requestHistory.isEmpty())

        val valid = journey.start("myLogin")
        val continueNode = assertIs<ContinueNode>(valid)
        val startRequest = mockEngine.requestHistory.last()
        assertContains(startRequest.url.encodedQuery, "authIndexValue=myLogin")
        assertContains(startRequest.url.encodedQuery, "ForceAuth=false")
        assertContains(startRequest.url.encodedQuery, "noSession=false")
        assertSame(existingSession, sessionStorage.get())

        assertIs<SuccessNode>(continueNode.complete())
    }

    @Test
    fun `resume uses sink rejection and later resume and backchannel starts have fresh approval state`() = runTest {
        val sessionStorage = MemoryStorage<SSOToken>()
        val journey = approvalJourney(sessionStorage = sessionStorage)
        val resumeUri = "https://localhost/am/json/authenticate?suspendedId=test".toUri()

        val rejectedResume = journey.resume(resumeUri) {
            VERIFICATION_URI_COMPLETE to "https://attacker.example/deviceFlow?user_code=WDJB-MJHT".toUri()
        }
        val rejectedContinue = assertIs<ContinueNode>(rejectedResume)
        val rejectedResult = rejectedContinue.complete()

        assertApprovalRejected(rejectedResult)
        assertTrue(mockEngine.requestHistory.any {
            it.url.encodedPath == "/am/json/realms/root/authenticate"
        })
        assertEquals("Dummy Session Token", sessionStorage.get()?.value)
        assertTrue(mockEngine.requestHistory.none { it.url.host == "attacker.example" })

        val nextResume = assertIs<ContinueNode>(journey.resume(resumeUri))
        assertNull(nextResume.context.flowContext.getValue<Uri>(VERIFICATION_URI_COMPLETE))
        assertIs<SuccessNode>(nextResume.complete())

        val backchannel = assertIs<ContinueNode>(
            journey.start(
                "https://localhost/am/json/authenticate?authIndexType=service&authIndexValue=myLogin".toUri()
            )
        )
        assertNull(backchannel.context.flowContext.getValue<Uri>(VERIFICATION_URI_COMPLETE))
        assertIs<SuccessNode>(backchannel.complete())

        assertTrue(mockEngine.requestHistory.none { it.url.host == "attacker.example" })
        assertTrue(mockEngine.requestHistory.none { it.url.encodedPath == "/deviceFlow" })
    }

    private fun approvalJourney(
        serverUrl: String? = "https://localhost/am",
        sessionStorage: Storage<SSOToken> = MemoryStorage(),
        tokenStorage: Storage<Token> = MemoryStorage()
    ): Journey = Journey {
        serverUrl?.let { this.serverUrl = it }
        logger = Logger.CONSOLE
        httpClient = KtorHttpClient(HttpClient(mockEngine) {
            followRedirects = false
        })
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
    }

    private suspend fun ContinueNode.complete(): Node {
        (callbacks[0] as? NameCallback)?.name = "My First Name"
        (callbacks[1] as? PasswordCallback)?.password = "My Password"
        return next()
    }

    private fun assertApprovalRejected(node: Node) {
        val failure = assertIs<FailureNode>(node)
        val exception = assertIs<ApiException>(failure.cause)
        assertEquals(400, exception.status)
    }
}
