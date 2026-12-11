/*
 * Copyright (c) 2024 - 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.journey

import android.content.Context
import android.net.Uri
import android.os.LocaleList
import androidx.core.net.toUri
import com.pingidentity.exception.ApiException
import com.pingidentity.journey.callback.NameCallback
import com.pingidentity.journey.callback.PasswordCallback
import com.pingidentity.journey.module.NodeTransform
import com.pingidentity.journey.module.Oidc
import com.pingidentity.journey.module.RequestUrl
import com.pingidentity.journey.module.approvalUriRejection
import com.pingidentity.journey.module.Session
import com.pingidentity.journey.module.session
import com.pingidentity.journey.plugin.callbacks
import com.pingidentity.logger.CONSOLE
import com.pingidentity.logger.Logger
import com.pingidentity.logger.STANDARD
import com.pingidentity.network.ktor.KtorHttpClient
import com.pingidentity.oidc.JsonConfigKey
import com.pingidentity.oidc.Token
import com.pingidentity.oidc.module.VERIFICATION_URI_COMPLETE
import com.pingidentity.orchestrate.ContinueNode
import com.pingidentity.orchestrate.ErrorNode
import com.pingidentity.orchestrate.FailureNode
import com.pingidentity.orchestrate.Node
import com.pingidentity.orchestrate.SuccessNode
import com.pingidentity.orchestrate.module.CustomHeader
import com.pingidentity.storage.MemoryStorage
import com.pingidentity.testrail.TestRailWatcher
import com.pingidentity.utils.Result
import com.pingidentity.utils.toAcceptLanguage
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.request.forms.FormDataContent
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.rules.TestWatcher
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue


@RunWith(RobolectricTestRunner::class)
class JourneyTest {
    @JvmField
    @Rule
    val watcher: TestWatcher = TestRailWatcher
    private val mockContext: Context = mockk()

    private lateinit var mockEngine: MockEngine

    @BeforeTest
    fun setUp() {
        CallbackInitializer().create(mockContext)

        mockEngine =
            MockEngine { request ->
                when (request.url.encodedPath) {
                    "/.well-known/openid-configuration" -> {
                        respond(openIdConfigurationResponse(), HttpStatusCode.OK, headers)
                    }

                    "/access_token" -> {
                        respond(tokeResponse(), HttpStatusCode.OK, headers)
                    }

                    "/userinfo" -> {
                        respond(userinfoResponse(), HttpStatusCode.OK, headers)
                    }

                    "/revoke" -> {
                        respond("", HttpStatusCode.OK, headers)
                    }

                    "/signoff" -> {
                        respond("", HttpStatusCode.OK, headers)
                    }

                    "/am/json/realms/root/sessions" -> {
                        respond("", HttpStatusCode.OK, headers)
                    }

                    "/par" -> {
                        respond(parResponse(), HttpStatusCode.Created, headers)
                    }

                    "/am/json/realms/root/authenticate" -> {
                        if (request.body is TextContent) {
                            val result = request.body as TextContent
                            val json = Json.parseToJsonElement(result.text).jsonObject
                            val callbacks = json["callbacks"]?.jsonArray
                            if ((callbacks?.size ?: 0) == 2) {
                                return@MockEngine respond(
                                    sessionResponse(),
                                    HttpStatusCode.OK,
                                    authenticateHeader
                                )
                            }
                        }
                        return@MockEngine respond(
                            authenticate(),
                            HttpStatusCode.OK,
                            authenticateHeader
                        )
                    }

                    "/authorize" -> {
                        respond("", HttpStatusCode.Found, authorizeResponseHeaders)
                    }

                    "/tenantId/applications/test/deviceFlow", "/deviceFlow" -> {
                        respond("", HttpStatusCode.OK, headers)
                    }

                    else -> {
                        return@MockEngine respond(
                            content =
                                ByteReadChannel(""),
                            status = HttpStatusCode.InternalServerError,
                        )
                    }
                }
            }
    }

    @AfterTest
    fun tearDown() {
        mockEngine.close()
    }

    @Test
    fun `Journey default module sequence`() = runTest {

        val journey = Journey {
            serverUrl = "http://localhost/am"
            // Oidc as module
            module(Oidc) {
                clientId = "test"
                discoveryEndpoint =
                    "http://localhost/.well-known/openid-configuration"
                scopes = mutableSetOf("openid", "email", "address")
                redirectUri = "http://localhost:8080"
            }
        }

        assertEquals(5, journey.config.modules.size)
        val list = journey.config.modules
        assertEquals(list[0].module, CustomHeader)
        assertEquals(list[1].module, RequestUrl)
        assertEquals(list[2].module, Session)
        assertEquals(list[3].module, NodeTransform)
        assertEquals(list[4].module, Oidc)

    }

    @Test
    fun `Journey start with default journey`() = runTest {
        val sessionStorage = MemoryStorage<SSOToken>()
        val journey =
            Journey {
                serverUrl = "http://localhost/am"
                logger = Logger.CONSOLE
                httpClient = KtorHttpClient(HttpClient(mockEngine) {
                    followRedirects = false
                })
                module(Session) {
                    storage = { sessionStorage }
                }
            }

        val node = journey.start() // Return first Node
        assertTrue(node is ContinueNode)
        val startRequest = mockEngine.requestHistory[0] // authorize
        assertContains(startRequest.url.encodedQuery, "authIndexValue=login")
        assertContains(startRequest.url.encodedQuery, "authIndexType=service")
    }

    @Test
    fun `Journey Simple happy path test`() = runTest {
        val sessionStorage = MemoryStorage<SSOToken>()
        val journey =
            Journey {
                serverUrl = "http://localhost/am"
                logger = Logger.CONSOLE
                httpClient = KtorHttpClient(HttpClient(mockEngine) {
                    followRedirects = false
                })
                module(Session) {
                    storage = { sessionStorage }
                }
            }

        var node = journey.start("myLogin") // Return first Node
        assertTrue(node is ContinueNode)
        assertEquals(2, node.callbacks.size)

        (node.callbacks[0] as? NameCallback)?.name = "My First Name"
        (node.callbacks[1] as? PasswordCallback)?.password = "My Password"

        node = node.next()
        assertTrue(node is SuccessNode)
        assertEquals("Dummy Session Token", node.session.value)
        assertEquals("Dummy Session Token", (journey.session()?.value))
        assertEquals("/enduser/?realm=/alpha", (journey.session()?.successUrl))
        assertEquals("/alpha", (journey.session()?.realm))

        val exception = assertFailsWith<IllegalStateException> {
            journey.user()
        }
        assertEquals("Oidc module is not initialized", exception.message)

        assertNotNull(sessionStorage.get())
        journey.signOff()
        assertNull(journey.session())
        assertNull(sessionStorage.get())
    }

    @Test
    fun `Journey Simple happy path test with oidc`() = runTest {
        val tokenStorage = MemoryStorage<Token>()
        val sessionStorage = MemoryStorage<SSOToken>()
        val journey =
            Journey {
                serverUrl = "http://localhost/am"
                logger = Logger.CONSOLE
                httpClient = KtorHttpClient(HttpClient(mockEngine) {
                    followRedirects = false
                })
                // Oidc as module
                module(Oidc) {
                    clientId = "test"
                    discoveryEndpoint =
                        "http://localhost/.well-known/openid-configuration"
                    scopes = mutableSetOf("openid", "email", "address")
                    redirectUri = "http://localhost:8080"
                    storage = { tokenStorage }
                }
                module(Session) {
                    storage = { sessionStorage }
                }
            }

        var node = journey.start("myLogin") // Return first Node
        assertTrue(node is ContinueNode)
        assertEquals(2, node.callbacks.size)

        (node.callbacks[0] as? NameCallback)?.name = "My First Name"
        (node.callbacks[1] as? PasswordCallback)?.password = "My Password"

        node = node.next()
        assertTrue(node is SuccessNode)

        mockEngine.requestHistory[0] // well-known
        val startRequest = mockEngine.requestHistory[1] // authorize
        assertContains(startRequest.url.encodedQuery, "authIndexValue=myLogin")
        assertContains(startRequest.url.encodedQuery, "authIndexType=service")

        //Assert the request

        val request = mockEngine.requestHistory[2] // authenticate request
        val result = request.body as TextContent
        val json = Json.parseToJsonElement(result.text).jsonObject
        assertEquals("authIdValue", json["authId"]?.jsonPrimitive?.content)
        val callbacks = json["callbacks"]?.jsonArray
        assertEquals(2, callbacks?.size)
        val name =
            callbacks?.get(0)?.jsonObject?.get("input")
                ?.jsonArray?.get(0)?.jsonObject?.get("value")?.jsonPrimitive?.content
        val password =
            callbacks?.get(1)?.jsonObject?.get("input")
                ?.jsonArray?.get(0)?.jsonObject?.get("value")?.jsonPrimitive?.content

        assertEquals("My First Name", name)
        assertEquals("My Password", password)

        // Assert the headers are set
        assertEquals("resource=2.1, protocol=1.0", startRequest.headers["Accept-API-Version"])
        assertEquals("ping-sdk", startRequest.headers["x-requested-with"])
        assertEquals("android", startRequest.headers["x-requested-platform"])
        assertEquals("resource=2.1, protocol=1.0", request.headers["Accept-API-Version"])
        assertNotNull(request.headers[Constants.ACCEPT_LANGUAGE])
        assertEquals(LocaleList.getDefault().toAcceptLanguage(), request.headers[Constants.ACCEPT_LANGUAGE])

        assertEquals("Dummy Session Token", node.session.value)


        val user = journey.user()
        assertEquals("Dummy AccessToken", (user?.token() as Result.Success).value.accessToken)
        assertEquals("Dummy Session Token", user.session().value)

        mockEngine.requestHistory[3] // /authorize
        mockEngine.requestHistory[4] // /accessToken

        user.let {
            it.logout()

            //Make sure the request to revoke is made
            val revoke = mockEngine.requestHistory[5]
            assertEquals("https://auth.test-one-pingone.com/revoke", revoke.url.toString())
            val revokeBody = revoke.body as FormDataContent
            assertEquals("test", revokeBody.formData["client_id"])
            assertEquals("Dummy RefreshToken", revokeBody.formData["token"])

            //Make sure the request to session is made
            val signOff = mockEngine.requestHistory[6]
            assertEquals(
                "http://localhost/am/json/realms/root/sessions?_action=logout",
                signOff.url.toString()
            )

            //Ensure storage are removed
            assertNull(tokenStorage.get())
            assertNull(sessionStorage.get())
        }

        //After logout make sure the user is null
        assertNull(journey.user())

    }

    @Test
    fun `Journey addition oidc parameter`() =
        runTest {
            val journey =
                Journey {
                    serverUrl = "http://localhost/am"
                    httpClient = KtorHttpClient(HttpClient(mockEngine) {
                        followRedirects = false
                    })
                    // Oidc as module
                    module(Oidc) {
                        clientId = "test"
                        discoveryEndpoint =
                            "http://localhost/.well-known/openid-configuration"
                        scopes = mutableSetOf("openid", "email", "address")
                        redirectUri = "http://localhost:8080"
                        storage = { MemoryStorage() }
                        logger = Logger.STANDARD
                        acrValues = "acrValues"
                        display = "display"
                        loginHint = "login_hint"
                        nonce = "nonce"
                        prompt = "prompt"
                        uiLocales = "ui_locales"
                        additionalParameters = mutableMapOf("apKey" to "apValue")
                    }
                    module(Session) {
                        storage = { MemoryStorage() }
                    }
                }

            var node = journey.start() // Return first Node
            assertTrue(node is ContinueNode)
            (node.callbacks[0] as? NameCallback)?.name = "My First Name"
            (node.callbacks[1] as? PasswordCallback)?.password = "My Password"

            node = node.next()
            assertTrue(node is SuccessNode)

            mockEngine.requestHistory[0] // well-known
            mockEngine.requestHistory[2] // authenticate
            journey.user()?.token()
            val authorizeReq = mockEngine.requestHistory[3] // authorize
            assertContains(authorizeReq.url.encodedQuery, "client_id=test")
            assertContains(authorizeReq.url.encodedQuery, "nonce=nonce")
            assertContains(authorizeReq.url.encodedQuery, "code_challenge_method=S256")
            assertContains(authorizeReq.url.encodedQuery, "code_challenge=")
            assertContains(
                authorizeReq.url.encodedQuery,
                "redirect_uri=http%3A%2F%2Flocalhost%3A8080"
            )
            assertContains(authorizeReq.url.encodedQuery, "acr_values=acrValues")
            assertContains(authorizeReq.url.encodedQuery, "display=display")
            assertContains(authorizeReq.url.encodedQuery, "login_hint=login_hint")
            assertContains(authorizeReq.url.encodedQuery, "nonce=nonce")
            assertContains(authorizeReq.url.encodedQuery, "prompt=prompt")
            assertContains(authorizeReq.url.encodedQuery, "ui_locales=ui_locales")
            assertContains(authorizeReq.url.encodedQuery, "apKey=apValue")
        }

    @Test
    fun `Journey revoke access token`() =
        runTest {
            val tokenStorage = MemoryStorage<Token>()
            val sessionStorage = MemoryStorage<SSOToken>()
            val journey =
                Journey {
                    serverUrl = "http://localhost/am"
                    httpClient = KtorHttpClient(HttpClient(mockEngine) {
                        followRedirects = false
                    })
                    // Oidc as module
                    module(Oidc) {
                        clientId = "test"
                        discoveryEndpoint =
                            "http://localhost/.well-known/openid-configuration"
                        scopes = mutableSetOf("openid", "email", "address")
                        redirectUri = "http://localhost:8080"
                        storage = { tokenStorage }
                        logger = Logger.STANDARD
                    }
                    module(Session) {
                        storage = { sessionStorage }
                    }
                }

            var node = journey.start() // Return first Node
            assertTrue(node is ContinueNode)

            (node.callbacks[0] as? NameCallback)?.name = "My First Name"
            (node.callbacks[1] as? PasswordCallback)?.password = "My Password"

            node = node.next()
            assertTrue(node is SuccessNode)

            val u = journey.user()
            u?.let {
                it.revoke()
                assertNull(tokenStorage.get())
                assertNotNull(sessionStorage.get())
            } ?: throw Exception("User is null")

        }

    @Test
    fun `Journey with options`() =
        runTest {
            val sessionStorage = MemoryStorage<SSOToken>()
            val journey =
                Journey {
                    serverUrl = "http://localhost/am"
                    httpClient = KtorHttpClient(HttpClient(mockEngine) {
                        followRedirects = false
                    })
                    module(Session) {
                        storage = { sessionStorage }
                    }
                }

            var node = journey.start("myLogin") {
                forceAuth = true
                noSession = true
            }
            assertTrue(node is ContinueNode)
            assertEquals(2, node.callbacks.size)

            node = node.next()
            assertTrue(node is SuccessNode)

            val startRequest = mockEngine.requestHistory[0] // authenticate
            assertContains(startRequest.url.encodedQuery, "ForceAuth=true")
            assertContains(startRequest.url.encodedQuery, "noSession=true")
            val nextRequest = mockEngine.requestHistory[1] // authenticate
            assertContains(nextRequest.url.encodedQuery, "noSession=true")

        }

    @Test
    fun `Journey with unexpected Error`() = runTest {
        val sessionStorage = MemoryStorage<SSOToken>()
        val mockEngine = MockEngine {
            throw SocketTimeoutException("Simulated timeout")
        }
        val journey =
            Journey {
                serverUrl = "http://localhost/am"
                logger = Logger.CONSOLE
                httpClient = KtorHttpClient(HttpClient(mockEngine) {
                    followRedirects = false
                })
                module(Session) {
                    storage = { sessionStorage }
                }
            }

        val node = journey.start() // Return first Node
        assertTrue(node is FailureNode)
        assertTrue(node.cause is SocketTimeoutException)
    }

    @Test
    fun `Journey resume uri`() = runTest {
        val uri = mockk<Uri>()
        every { uri.getQueryParameter("suspendedId") } returns "test"
        val sessionStorage = MemoryStorage<SSOToken>()
        val journey =
            Journey {
                serverUrl = "http://localhost/am"
                logger = Logger.CONSOLE
                httpClient = KtorHttpClient(HttpClient(mockEngine) {
                    followRedirects = false
                })
                module(Session) {
                    storage = { sessionStorage }
                }
            }

        val node = journey.resume(uri) // Return first Node
        assertTrue(node is ContinueNode)
        val startRequest = mockEngine.requestHistory[0] // authorize
        assertContains(startRequest.url.encodedQuery, "suspendedId=test")
    }

    @Test
    fun `Journey with Error Node Return`() = runTest {
        val sessionStorage = MemoryStorage<SSOToken>()
        val mockEngine = MockEngine {
            respond(
                content =
                    ByteReadChannel("{\"error\": \"error\", \"message\": \"error\"}"),
                status = HttpStatusCode.InternalServerError,
            )
        }
        val journey =
            Journey {
                serverUrl = "http://localhost/am"
                logger = Logger.CONSOLE
                httpClient = KtorHttpClient(HttpClient(mockEngine) {
                    followRedirects = false
                })
                module(Session) {
                    storage = { sessionStorage }
                }
            }

        val node = journey.start() // Return first Node
        assertTrue(node is ErrorNode)
        assertEquals("error", node.message)
    }

    @Test
    fun `Journey handles 3xx redirect status code with FailureNode`() = runTest {
        val mockEngine = MockEngine {
            respond(
                content = ByteReadChannel(""),
                status = HttpStatusCode.Found,
                headers = headersOf("location", "http://example.com/redirect")
            )
        }
        val journey = Journey {
            serverUrl = "http://localhost/am"
            logger = Logger.CONSOLE
            httpClient = KtorHttpClient(HttpClient(mockEngine) {
                followRedirects = false
            })
            module(Session) {
                storage = { MemoryStorage() }
            }
        }

        val node = journey.start()
        assertTrue(node is FailureNode)
        assertTrue(node.cause is com.pingidentity.exception.ApiException)
        val exception = node.cause as com.pingidentity.exception.ApiException
        assertEquals(302, exception.status)
        assertContains(exception.message ?: "", "Unexpected redirect")
    }

    @Test
    fun `Journey handles 4xx error with code 1999 as FailureNode`() = runTest {
        val mockEngine = MockEngine {
            respond(
                content = ByteReadChannel("""{"code": 1999, "message": "Request timed out"}"""),
                status = HttpStatusCode.BadRequest,
            )
        }
        val journey = Journey {
            serverUrl = "http://localhost/am"
            logger = Logger.CONSOLE
            httpClient = KtorHttpClient(HttpClient(mockEngine) {
                followRedirects = false
            })
            module(Session) {
                storage = { MemoryStorage() }
            }
        }

        val node = journey.start()
        assertTrue(node is FailureNode)
        assertTrue(node.cause is com.pingidentity.exception.ApiException)
        val exception = node.cause as com.pingidentity.exception.ApiException
        assertEquals(400, exception.status)
        assertEquals("Request timed out", exception.message)
    }

    @Test
    fun `Journey handles 4xx error with requestTimedOut text as FailureNode`() = runTest {
        val mockEngine = MockEngine {
            respond(
                content = ByteReadChannel("""{"code": "requestTimedOut", "message": "The request timed out"}"""),
                status = HttpStatusCode.BadRequest,
            )
        }
        val journey = Journey {
            serverUrl = "http://localhost/am"
            logger = Logger.CONSOLE
            httpClient = KtorHttpClient(HttpClient(mockEngine) {
                followRedirects = false
            })
            module(Session) {
                storage = { MemoryStorage() }
            }
        }

        val node = journey.start()
        assertTrue(node is FailureNode)
        assertTrue(node.cause is com.pingidentity.exception.ApiException)
        val exception = node.cause as com.pingidentity.exception.ApiException
        assertEquals(400, exception.status)
        assertEquals("The request timed out", exception.message)
    }

    @Test
    fun `Journey handles 4xx API error as ErrorNode`() = runTest {
        val mockEngine = MockEngine {
            respond(
                content = ByteReadChannel("""{"code": 401, "message": "Invalid credentials", "reason": "UNAUTHORIZED"}"""),
                status = HttpStatusCode.Unauthorized,
            )
        }
        val journey = Journey {
            serverUrl = "http://localhost/am"
            logger = Logger.CONSOLE
            httpClient = KtorHttpClient(HttpClient(mockEngine) {
                followRedirects = false
            })
            module(Session) {
                storage = { MemoryStorage() }
            }
        }

        val node = journey.start()
        assertTrue(node is ErrorNode)
        assertEquals("Invalid credentials", node.message)
    }

    @Test
    fun `Journey handles 5xx server error as ErrorNode`() = runTest {
        val mockEngine = MockEngine {
            respond(
                content = ByteReadChannel("""{"error": "server_error", "message": "Internal server error"}"""),
                status = HttpStatusCode.InternalServerError,
            )
        }
        val journey = Journey {
            serverUrl = "http://localhost/am"
            logger = Logger.CONSOLE
            httpClient = KtorHttpClient(HttpClient(mockEngine) {
                followRedirects = false
            })
            module(Session) {
                storage = { MemoryStorage() }
            }
        }

        val node = journey.start()
        assertTrue(node is ErrorNode)
        assertEquals("Internal server error", node.message)
    }

    @Test
    fun `Journey handles 503 service unavailable as ErrorNode`() = runTest {
        val mockEngine = MockEngine {
            respond(
                content = ByteReadChannel("""{"message": "Service temporarily unavailable"}"""),
                status = HttpStatusCode.ServiceUnavailable,
            )
        }
        val journey = Journey {
            serverUrl = "http://localhost/am"
            logger = Logger.CONSOLE
            httpClient = KtorHttpClient(HttpClient(mockEngine) {
                followRedirects = false
            })
            module(Session) {
                storage = { MemoryStorage() }
            }
        }

        val node = journey.start()
        assertTrue(node is ErrorNode)
        assertEquals("Service temporarily unavailable", node.message)
    }

    @Test
    fun `Journey handles 200 with success token response`() = runTest {
        val mockEngine = MockEngine {
            respond(
                content = sessionResponse(),
                status = HttpStatusCode.OK,
                headers = authenticateHeader
            )
        }
        val journey = Journey {
            serverUrl = "http://localhost/am"
            logger = Logger.CONSOLE
            httpClient = KtorHttpClient(HttpClient(mockEngine) {
                followRedirects = false
            })
            module(Session) {
                storage = { MemoryStorage() }
            }
        }

        val node = journey.start()
        assertTrue(node is SuccessNode)
        assertEquals("Dummy Session Token", node.session.value)
        val ssoToken = node.session as SSOToken
        assertEquals("/enduser/?realm=/alpha", ssoToken.successUrl)
        assertEquals("/alpha", ssoToken.realm)
    }

    @Test
    fun `ContinueNode preserves all original JSON fields in request body`() = runTest {
        val journey = Journey {
            serverUrl = "http://localhost/am"
            logger = Logger.CONSOLE
            httpClient = KtorHttpClient(HttpClient(mockEngine) {
                followRedirects = false
            })
            module(Session) {
                storage = { MemoryStorage() }
            }
        }

        val node = journey.start("myLogin")
        assertTrue(node is ContinueNode)
        assertEquals(2, node.callbacks.size)

        // Set callback values
        (node.callbacks[0] as? NameCallback)?.name = "TestUser"
        (node.callbacks[1] as? PasswordCallback)?.password = "TestPassword"

        // Continue to next node
        node.next()

        // Verify the request preserves all original fields
        val authenticateRequest = mockEngine.requestHistory[1]
        val requestBody = (authenticateRequest.body as TextContent).text
        val requestJson = Json.parseToJsonElement(requestBody).jsonObject

        // Verify authId is preserved from original response
        assertEquals("authIdValue", requestJson["authId"]?.jsonPrimitive?.content)

        // Verify callbacks are updated with new values
        val callbacks = requestJson["callbacks"]?.jsonArray
        assertNotNull(callbacks)
        assertEquals(2, callbacks.size)

        // Verify callback values are updated
        val nameValue = callbacks[0].jsonObject["input"]
            ?.jsonArray?.get(0)?.jsonObject?.get("value")?.jsonPrimitive?.content
        val passwordValue = callbacks[1].jsonObject["input"]
            ?.jsonArray?.get(0)?.jsonObject?.get("value")?.jsonPrimitive?.content

        assertEquals("TestUser", nameValue)
        assertEquals("TestPassword", passwordValue)
    }

    @Test
    fun `ContinueNode preserves additional JSON fields beyond authId and callbacks`() = runTest {
        // Create a mock engine that returns a response with extra fields
        val customMockEngine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/am/json/realms/root/authenticate" -> {
                    if (request.body is TextContent) {
                        val bodyText = (request.body as TextContent).text
                        val bodyJson = Json.parseToJsonElement(bodyText).jsonObject
                        // If request has callbacks, return success response
                        if (bodyJson["callbacks"]?.jsonArray?.isNotEmpty() == true) {
                            respond(sessionResponse(), HttpStatusCode.OK, authenticateHeader)
                        } else {
                            // First request without callbacks
                            respond(
                                ByteReadChannel(
                                    """{
                                        "authId": "testAuthId",
                                        "stage": "UsernamePassword",
                                        "header": "Sign In",
                                        "description": "Please enter your credentials",
                                        "customField": "customValue",
                                        "callbacks": [
                                            {
                                                "type": "NameCallback",
                                                "output": [{"name": "prompt", "value": "User Name"}],
                                                "input": [{"name": "IDToken1", "value": ""}],
                                                "_id": 0
                                            }
                                        ]
                                    }"""
                                ),
                                HttpStatusCode.OK,
                                authenticateHeader
                            )
                        }
                    } else {
                        respond(
                            ByteReadChannel(
                                """{
                                    "authId": "testAuthId",
                                    "stage": "UsernamePassword",
                                    "header": "Sign In",
                                    "description": "Please enter your credentials",
                                    "customField": "customValue",
                                    "callbacks": [
                                        {
                                            "type": "NameCallback",
                                            "output": [{"name": "prompt", "value": "User Name"}],
                                            "input": [{"name": "IDToken1", "value": ""}],
                                            "_id": 0
                                        }
                                    ]
                                }"""
                            ),
                            HttpStatusCode.OK,
                            authenticateHeader
                        )
                    }
                }
                else -> respond(ByteReadChannel(""), HttpStatusCode.InternalServerError)
            }
        }

        val journey = Journey {
            serverUrl = "http://localhost/am"
            logger = Logger.CONSOLE
            httpClient = KtorHttpClient(HttpClient(customMockEngine) {
                followRedirects = false
            })
            module(Session) {
                storage = { MemoryStorage() }
            }
        }

        val node = journey.start()
        assertTrue(node is ContinueNode)
        assertEquals(1, node.callbacks.size)
        (node.callbacks[0] as? NameCallback)?.name = "TestUser"

        // Continue to next node
        node.next()

        // Verify the request preserves all original fields including custom ones
        val authenticateRequest = customMockEngine.requestHistory[1]
        val requestBody = (authenticateRequest.body as TextContent).text
        val requestJson = Json.parseToJsonElement(requestBody).jsonObject

        // Verify all original fields are preserved
        assertEquals("testAuthId", requestJson["authId"]?.jsonPrimitive?.content)
        assertEquals("UsernamePassword", requestJson["stage"]?.jsonPrimitive?.content)
        assertEquals("Sign In", requestJson["header"]?.jsonPrimitive?.content)
        assertEquals("Please enter your credentials", requestJson["description"]?.jsonPrimitive?.content)
        assertEquals("customValue", requestJson["customField"]?.jsonPrimitive?.content)

        // Verify callbacks are updated
        val callbacks = requestJson["callbacks"]?.jsonArray
        assertNotNull(callbacks)
        assertEquals(1, callbacks.size)

        customMockEngine.close()
    }

    @Test
    fun `Journey with PAR enabled`() = runTest {
        val tokenStorage = MemoryStorage<Token>()
        val sessionStorage = MemoryStorage<SSOToken>()
        val journey =
            Journey {
                serverUrl = "http://localhost/am"
                logger = Logger.CONSOLE
                httpClient = KtorHttpClient(HttpClient(mockEngine) {
                    followRedirects = false
                })
                // Oidc as module with PAR enabled
                module(Oidc) {
                    clientId = "test"
                    discoveryEndpoint =
                        "http://localhost/.well-known/openid-configuration"
                    scopes = mutableSetOf("openid", "email", "address")
                    redirectUri = "http://localhost:8080"
                    storage = { tokenStorage }
                    par = true // Enable PAR
                }
                module(Session) {
                    storage = { sessionStorage }
                }
            }

        var node = journey.start("myLogin") // Return first Node
        assertTrue(node is ContinueNode)
        assertTrue { node.callbacks.size == 2 }

        (node.callbacks[0] as? NameCallback)?.name = "My First Name"
        (node.callbacks[1] as? PasswordCallback)?.password = "My Password"

        node = node.next()
        assertTrue(node is SuccessNode)

        mockEngine.requestHistory[0] // well-known
        val startRequest = mockEngine.requestHistory[1] // authenticate
        assertContains(startRequest.url.encodedQuery, "authIndexValue=myLogin")
        assertContains(startRequest.url.encodedQuery, "authIndexType=service")

        val user = journey.user()
        assertEquals("Dummy AccessToken", (user?.token() as Result.Success).value.accessToken)
        assertEquals("Dummy Session Token", user.session().value)

        // Verify PAR request was made
        val parRequest = mockEngine.requestHistory[3] // PAR request
        assertEquals("https://auth.test-one-pingone.com/par", parRequest.url.toString())
        assertTrue(parRequest.body is FormDataContent)

        // Verify client_id and other parameters are in the POST body, not URL
        val parBody = parRequest.body as FormDataContent
        assertEquals("test", parBody.formData["client_id"])
        assertEquals("code", parBody.formData["response_type"])
        assertEquals("openid email address", parBody.formData["scope"])
        assertEquals("http://localhost:8080", parBody.formData["redirect_uri"])
        assertNotNull(parBody.formData["code_challenge"])
        assertEquals("S256", parBody.formData["code_challenge_method"])

        // Verify authorize request uses request_uri parameter
        val authorizeRequest = mockEngine.requestHistory[4] // authorize request
        assertContains(authorizeRequest.url.encodedQuery, "request_uri=urn%3Aietf%3Aparams%3Aoauth%3Arequest_uri%3Atest-request-uri")
        assertContains(authorizeRequest.url.encodedQuery, "client_id=test")
    }

    @Test
    fun `Journey with device user code posts user code to verification URI on success`() = runTest {
        val tokenStorage = MemoryStorage<Token>()
        val sessionStorage = MemoryStorage<SSOToken>()
        val verificationUriComplete =
            "https://localhost/tenantId/applications/test/deviceFlow?user_code=WDJB-MJHT"

        val journey = Journey {
            serverUrl = "https://localhost/am"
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

        var node = journey.start("myLogin") {
            VERIFICATION_URI_COMPLETE to verificationUriComplete.toUri()
        }
        assertTrue(node is ContinueNode)
        (node.callbacks[0] as? NameCallback)?.name = "My First Name"
        (node.callbacks[1] as? PasswordCallback)?.password = "My Password"

        node = node.next()
        assertTrue(node is SuccessNode)
        assertEquals("Dummy Session Token", node.session.value)

        // Verify device flow POST request was made to the verification URI
        val deviceFlowRequest = mockEngine.requestHistory.last()
        assertEquals(
            "https://localhost/tenantId/applications/test/deviceFlow",
            deviceFlowRequest.url.toString().substringBefore("?")
        )
        val deviceFlowBody = deviceFlowRequest.body as FormDataContent
        assertEquals("WDJB-MJHT", deviceFlowBody.formData["user_code"])
        assertEquals("allow", deviceFlowBody.formData["decision"])
        assertEquals("Dummy Session Token", deviceFlowBody.formData["csrf"])

        // Verify the session cookie is set in the request header
        assertEquals("Dummy Session Token", deviceFlowRequest.headers["iPlanetDirectoryPro"])
    }

    @Test
    fun `Journey with device user code skips OIDC authorize and token exchange`() = runTest {
        val tokenStorage = MemoryStorage<Token>()
        val sessionStorage = MemoryStorage<SSOToken>()
        val verificationUriComplete =
            "https://localhost/tenantId/applications/test/deviceFlow?user_code=WDJB-MJHT"

        val journey = Journey {
            serverUrl = "https://localhost/am"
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

        var node = journey.start("myLogin") {
            VERIFICATION_URI_COMPLETE to verificationUriComplete.toUri()
        }
        assertTrue(node is ContinueNode)
        (node.callbacks[0] as? NameCallback)?.name = "My First Name"
        (node.callbacks[1] as? PasswordCallback)?.password = "My Password"

        node = node.next()
        assertTrue(node is SuccessNode)

        // well-known, authenticate (x2), deviceFlow — no /authorize or /access_token
        val paths = mockEngine.requestHistory.map { it.url.encodedPath }
        assertTrue(paths.contains("/.well-known/openid-configuration"))
        assertTrue(paths.contains("/am/json/realms/root/authenticate"))
        assertTrue(paths.none { it == "/authorize" })
        assertTrue(paths.none { it == "/access_token" })
    }

    @Test
    fun `Journey with device user code returns FailureNode when verification POST fails`() = runTest {
        val verificationUriComplete =
            "https://localhost/tenantId/applications/test/deviceFlow?user_code=WDJB-MJHT"

        val failingEngine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/.well-known/openid-configuration" ->
                    respond(openIdConfigurationResponse(), HttpStatusCode.OK, headers)
                "/am/json/realms/root/authenticate" -> {
                    if (request.body is TextContent) {
                        val json = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                        if ((json["callbacks"]?.jsonArray?.size ?: 0) == 2) {
                            return@MockEngine respond(sessionResponse(), HttpStatusCode.OK, authenticateHeader)
                        }
                    }
                    return@MockEngine respond(authenticate(), HttpStatusCode.OK, authenticateHeader)
                }
                "/tenantId/applications/test/deviceFlow" ->
                    respond(
                        ByteReadChannel("""{"error":"access_denied"}"""),
                        HttpStatusCode.Forbidden,
                        headers
                    )
                else -> respond(ByteReadChannel(""), HttpStatusCode.InternalServerError)
            }
        }

        val journey = Journey {
            serverUrl = "https://localhost/am"
            logger = Logger.CONSOLE
            httpClient = KtorHttpClient(HttpClient(failingEngine) {
                followRedirects = false
            })
            module(Oidc) {
                clientId = "test"
                discoveryEndpoint = "http://localhost/.well-known/openid-configuration"
                scopes = mutableSetOf("openid", "email", "address")
                redirectUri = "http://localhost:8080"
                storage = { MemoryStorage() }
            }
            module(Session) {
                storage = { MemoryStorage() }
            }
        }

        var node = journey.start("myLogin") {
            VERIFICATION_URI_COMPLETE to verificationUriComplete.toUri()
        }
        assertTrue(node is ContinueNode)
        (node.callbacks[0] as? NameCallback)?.name = "My First Name"
        (node.callbacks[1] as? PasswordCallback)?.password = "My Password"

        node = node.next()
        assertTrue(node is FailureNode)
        assertTrue(node.cause is com.pingidentity.exception.ApiException)
        val exception = node.cause as com.pingidentity.exception.ApiException
        assertEquals(403, exception.status)

        failingEngine.close()
    }

    @Test
    fun `Journey device approval POST does not redirect when redirects are enabled`() = runTest {
        val redirectingEngine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/.well-known/openid-configuration" ->
                    respond(openIdConfigurationResponse(), HttpStatusCode.OK, headers)
                "/am/json/realms/root/authenticate" -> {
                    if (request.body is TextContent) {
                        val json = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                        if ((json["callbacks"]?.jsonArray?.size ?: 0) == 2) {
                            return@MockEngine respond(sessionResponse(), HttpStatusCode.OK, authenticateHeader)
                        }
                    }
                    return@MockEngine respond(authenticate(), HttpStatusCode.OK, authenticateHeader)
                }
                "/deviceFlow" -> respond(
                    "",
                    HttpStatusCode.TemporaryRedirect,
                    headersOf("Location", "https://attacker.example/steal")
                )
                else -> respond(ByteReadChannel(""), HttpStatusCode.InternalServerError)
            }
        }
        val journey = approvalJourney(
            KtorHttpClient(HttpClient(redirectingEngine) {
                followRedirects = true
            })
        )

        val node = completeDeviceApproval(
            journey,
            "https://localhost/deviceFlow?user_code=WDJB-MJHT".toUri()
        )

        assertTrue(node is FailureNode)
        assertEquals(307, (node.cause as ApiException).status)
        assertTrue(redirectingEngine.requestHistory.none { it.url.host == "attacker.example" })
        assertEquals(1, redirectingEngine.requestHistory.count { it.url.encodedPath == "/deviceFlow" })
        redirectingEngine.close()
    }

    @Test
    fun `Journey rejects HTTP device approval URI at sink`() = runTest {
        val node = completeInjectedDeviceApproval(
            approvalJourney(),
            "http://localhost/deviceFlow?user_code=WDJB-MJHT".toUri()
        )

        assertDeviceApprovalRejected(node)
        assertTrue(mockEngine.requestHistory.none { it.url.encodedPath == "/deviceFlow" })
    }

    @Test
    fun `Journey rejects opaque device approval URI before query extraction`() = runTest {
        val node = completeInjectedDeviceApproval(
            approvalJourney(),
            "device:approval?user_code=WDJB-MJHT".toUri()
        )

        assertDeviceApprovalRejected(node)
        assertTrue(mockEngine.requestHistory.none { it.url.encodedPath == "/deviceFlow" })
    }

    @Test
    fun `Journey rejects device approval URI for a foreign host`() = runTest {
        val node = completeInjectedDeviceApproval(
            approvalJourney(),
            "https://attacker.example/deviceFlow?user_code=WDJB-MJHT".toUri()
        )

        assertDeviceApprovalRejected(node)
        assertTrue(mockEngine.requestHistory.none { it.url.host == "attacker.example" })
    }

    @Test
    fun `Journey rejects mismatched or malformed device approval ports`() = runTest {
        listOf(
            "https://localhost:8443/deviceFlow?user_code=WDJB-MJHT",
            "https://localhost:invalid/deviceFlow?user_code=WDJB-MJHT",
            "https://localhost:2147483648/deviceFlow?user_code=WDJB-MJHT"
        ).forEach { verificationUri ->
            val node = completeInjectedDeviceApproval(approvalJourney(), verificationUri.toUri())
            assertDeviceApprovalRejected(node)
        }

        assertTrue(mockEngine.requestHistory.none { it.url.encodedPath == "/deviceFlow" })
    }

    @Test
    fun `Journey device approval validator fails closed for unusable server configuration`() {
        val approvalUri = "https://localhost/deviceFlow?user_code=WDJB-MJHT".toUri()
        listOf(
            null,
            "",
            "localhost/am",
            "http://localhost/am",
            "https:///am",
            "https://localhost:invalid/am",
            "https://localhost:2147483648/am"
        ).forEach { serverUrl ->
            assertNotNull(
                approvalUriRejection(approvalUri, serverUrl),
                "Expected serverUrl=$serverUrl to be rejected"
            )
        }
    }

    @Test
    fun `Journey accepts uppercase approval host with explicit default HTTPS port`() = runTest {
        val node = completeDeviceApproval(
            approvalJourney(),
            "https://LOCALHOST:443/deviceFlow?user_code=WDJB-MJHT".toUri()
        )

        assertTrue(node is SuccessNode)
        val request = mockEngine.requestHistory.last()
        assertEquals("/deviceFlow", request.url.encodedPath)
        val body = request.body as FormDataContent
        assertEquals("WDJB-MJHT", body.formData["user_code"])
        assertEquals("allow", body.formData["decision"])
        assertEquals("Dummy Session Token", body.formData["csrf"])
        assertEquals("Dummy Session Token", request.headers["iPlanetDirectoryPro"])
    }

    @Test
    fun `Journey accepts empty HTTPS port as default`() = runTest {
        val node = completeDeviceApproval(
            approvalJourney(),
            "https://localhost:/deviceFlow?user_code=WDJB-MJHT".toUri()
        )

        assertTrue(node is SuccessNode)
    }

    @Test
    fun `Journey accepts explicitly matching non-default HTTPS ports`() = runTest {
        val node = completeDeviceApproval(
            approvalJourney(serverUrl = "https://localhost:8443/am"),
            "https://localhost:8443/deviceFlow?user_code=WDJB-MJHT".toUri()
        )

        assertTrue(node is SuccessNode)
        assertEquals(8443, mockEngine.requestHistory.last().url.port)
    }

    @Test
    fun `Journey without device user code proceeds with normal OIDC flow`() = runTest {
        val tokenStorage = MemoryStorage<Token>()
        val sessionStorage = MemoryStorage<SSOToken>()

        val journey = Journey {
            serverUrl = "http://localhost/am"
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

        var node = journey.start("myLogin")
        assertTrue(node is ContinueNode)
        (node.callbacks[0] as? NameCallback)?.name = "My First Name"
        (node.callbacks[1] as? PasswordCallback)?.password = "My Password"

        node = node.next()
        assertTrue(node is SuccessNode)

        // Token exchange is lazy — trigger it by fetching the user token
        val user = journey.user()
        assertNotNull(user)
        user.token()

        // Normal flow includes /authorize and /access_token after token() is called
        val paths = mockEngine.requestHistory.map { it.url.encodedPath }
        assertTrue(paths.contains("/authorize"))
        assertTrue(paths.contains("/access_token"))
        // No device flow request
        assertTrue(paths.none { it.contains("deviceFlow") })
    }

    // -------------------------------------------------------------------------
    // createJourney JSON config
    // -------------------------------------------------------------------------

    @Test
    fun `createJourney succeeds with valid JSON config`() {
        val json = buildJsonObject {
            put(JsonConfigKey.JOURNEY, buildJsonObject {
                put(JsonConfigKey.SERVER_URL, "https://openam.example.com/am")
                put(JsonConfigKey.REALM, "alpha")
            })
            put(JsonConfigKey.OIDC, buildJsonObject {
                put(JsonConfigKey.CLIENT_ID, "my-client")
                put(JsonConfigKey.DISCOVERY_ENDPOINT, "https://openam.example.com/am/oauth2/alpha/.well-known/openid-configuration")
                put(JsonConfigKey.SCOPES, buildJsonArray { add("openid"); add("profile") })
                put(JsonConfigKey.REDIRECT_URI, "myapp://oauth2redirect")
            })
        }
        val result = Journey(json)
        assertTrue(result.isSuccess)
        val journey = result.getOrThrow()
        assertEquals("https://openam.example.com/am", journey.options.serverUrl)
        assertEquals("alpha", journey.options.realm)
    }

    @Test
    fun `createJourney uses default realm when absent from JSON`() {
        val json = buildJsonObject {
            put(JsonConfigKey.JOURNEY, buildJsonObject {
                put(JsonConfigKey.SERVER_URL, "https://openam.example.com/am")
            })
            put(JsonConfigKey.OIDC, buildJsonObject {
                put(JsonConfigKey.CLIENT_ID, "my-client")
                put(JsonConfigKey.DISCOVERY_ENDPOINT, "https://openam.example.com/.well-known/openid-configuration")
                put(JsonConfigKey.SCOPES, buildJsonArray { add("openid") })
                put(JsonConfigKey.REDIRECT_URI, "myapp://oauth2redirect")
            })
        }
        val result = Journey(json)
        assertTrue(result.isSuccess)
        assertEquals(Constants.REALM, (result.getOrThrow().config as JourneyConfig).realm)
    }

    @Test
    fun `createJourney fails when journey block is missing from JSON`() {
        val json = buildJsonObject {
            put(JsonConfigKey.OIDC, buildJsonObject {
                put(JsonConfigKey.CLIENT_ID, "my-client")
                put(JsonConfigKey.DISCOVERY_ENDPOINT, "https://openam.example.com/.well-known/openid-configuration")
                put(JsonConfigKey.SCOPES, buildJsonArray { add("openid") })
                put(JsonConfigKey.REDIRECT_URI, "myapp://oauth2redirect")
            })
        }
        assertTrue(Journey(json).isFailure)
    }

    @Test
    fun `createJourney fails when serverUrl is missing from journey block`() {
        val json = buildJsonObject {
            put(JsonConfigKey.JOURNEY, buildJsonObject {
                put(JsonConfigKey.REALM, "alpha")
            })
            put(JsonConfigKey.OIDC, buildJsonObject {
                put(JsonConfigKey.CLIENT_ID, "my-client")
                put(JsonConfigKey.DISCOVERY_ENDPOINT, "https://openam.example.com/.well-known/openid-configuration")
                put(JsonConfigKey.SCOPES, buildJsonArray { add("openid") })
                put(JsonConfigKey.REDIRECT_URI, "myapp://oauth2redirect")
            })
        }
        assertTrue(Journey(json).isFailure)
    }

    @Test
    fun `createJourney fails when oidc block is missing from JSON`() {
        assertTrue(Journey(buildJsonObject {
            put(JsonConfigKey.JOURNEY, buildJsonObject { put(JsonConfigKey.SERVER_URL, "https://openam.example.com/am") })
        }).isFailure)
    }

    @Test
    fun `createJourney fails when clientId is missing from oidc JSON`() {
        val json = buildJsonObject {
            put(JsonConfigKey.JOURNEY, buildJsonObject {
                put(JsonConfigKey.SERVER_URL, "https://openam.example.com/am")
            })
            put(JsonConfigKey.OIDC, buildJsonObject {
                put(JsonConfigKey.DISCOVERY_ENDPOINT, "https://openam.example.com/.well-known/openid-configuration")
                put(JsonConfigKey.SCOPES, buildJsonArray { add("openid") })
                put(JsonConfigKey.REDIRECT_URI, "myapp://oauth2redirect")
            })
        }
        assertTrue(Journey(json).isFailure)
    }

    @Test
    fun `createJourney succeeds with scopes as comma-separated string`() {
        val json = buildJsonObject {
            put(JsonConfigKey.JOURNEY, buildJsonObject {
                put(JsonConfigKey.SERVER_URL, "https://openam.example.com/am")
            })
            put(JsonConfigKey.OIDC, buildJsonObject {
                put(JsonConfigKey.CLIENT_ID, "my-client")
                put(JsonConfigKey.DISCOVERY_ENDPOINT, "https://openam.example.com/.well-known/openid-configuration")
                put(JsonConfigKey.SCOPES, "openid,profile")
                put(JsonConfigKey.REDIRECT_URI, "myapp://oauth2redirect")
            })
        }
        assertTrue(Journey(json).isSuccess)
    }

    @Test
    fun `createJourney succeeds with all optional OIDC fields`() {
        val json = buildJsonObject {
            put(JsonConfigKey.JOURNEY, buildJsonObject {
                put(JsonConfigKey.SERVER_URL, "https://openam.example.com/am")
                put(JsonConfigKey.REALM, "alpha")
            })
            put(JsonConfigKey.OIDC, buildJsonObject {
                put(JsonConfigKey.CLIENT_ID, "my-client")
                put(JsonConfigKey.DISCOVERY_ENDPOINT, "https://openam.example.com/.well-known/openid-configuration")
                put(JsonConfigKey.SCOPES, buildJsonArray { add("openid") })
                put(JsonConfigKey.REDIRECT_URI, "myapp://oauth2redirect")
                put(JsonConfigKey.PAR, true)
                put(JsonConfigKey.LOGIN_HINT, "user@example.com")
                put(JsonConfigKey.STATE, "custom-state")
                put(JsonConfigKey.NONCE, "custom-nonce")
                put(JsonConfigKey.DISPLAY, "page")
                put(JsonConfigKey.PROMPT, "login")
                put(JsonConfigKey.UI_LOCALES, "en-US")
                put(JsonConfigKey.ACR_VALUES, "Level3")
                put(JsonConfigKey.SIGN_OUT_REDIRECT_URI, "myapp://logout")
                put(JsonConfigKey.REFRESH_THRESHOLD, 60L)
                put(JsonConfigKey.ADDITIONAL_PARAMETERS, buildJsonObject {
                    put("custom_param", "custom_value")
                })
            })
        }
        assertTrue(Journey(json).isSuccess)
    }

    private fun approvalJourney(
        client: KtorHttpClient = KtorHttpClient(HttpClient(mockEngine) { followRedirects = false }),
        serverUrl: String = "https://localhost/am"
    ): Journey = Journey {
        this.serverUrl = serverUrl
        logger = Logger.CONSOLE
        httpClient = client
        module(Oidc) {
            clientId = "test"
            discoveryEndpoint = "http://localhost/.well-known/openid-configuration"
            scopes = mutableSetOf("openid", "email", "address")
            redirectUri = "http://localhost:8080"
            storage = { MemoryStorage() }
        }
        module(Session) {
            storage = { MemoryStorage() }
        }
    }

    private suspend fun completeDeviceApproval(journey: Journey, verificationUri: Uri): Node =
        continueDeviceApproval(startDeviceApproval(journey, verificationUri))

    private suspend fun completeInjectedDeviceApproval(journey: Journey, verificationUri: Uri): Node {
        val node = startDeviceApproval(journey)
        node.context.flowContext[VERIFICATION_URI_COMPLETE] = verificationUri
        return continueDeviceApproval(node)
    }

    private suspend fun startDeviceApproval(
        journey: Journey,
        verificationUri: Uri = "https://localhost/deviceFlow?user_code=WDJB-MJHT".toUri()
    ): ContinueNode {
        val node = journey.start("myLogin") {
            VERIFICATION_URI_COMPLETE to verificationUri
        }
        assertTrue(node is ContinueNode)
        return node
    }

    private suspend fun continueDeviceApproval(node: ContinueNode): Node {
        (node.callbacks[0] as? NameCallback)?.name = "My First Name"
        (node.callbacks[1] as? PasswordCallback)?.password = "My Password"
        return node.next()
    }

    private fun assertDeviceApprovalRejected(node: Node, context: String = "approval URI") {
        assertTrue(node is FailureNode, "Expected FailureNode for $context")
        assertTrue(node.cause is ApiException, "Expected ApiException for $context, got ${node.cause}")
        assertEquals(400, (node.cause as ApiException).status)
    }

    private fun parResponse(): String =
        """
        {
            "request_uri": "urn:ietf:params:oauth:request_uri:test-request-uri",
            "expires_in": 60
        }
        """.trimIndent()
}
