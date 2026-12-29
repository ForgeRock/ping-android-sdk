/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.restore.credential.journey

import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import androidx.credentials.exceptions.domerrors.InvalidStateError
import androidx.credentials.exceptions.publickeycredential.GetPublicKeyCredentialDomException
import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class RestoreCredentialAuthenticationCallbackTest : RestoreCredentialCallbackTest() {
    @BeforeTest
    fun setUp() = setUpCallbackTest()

    @AfterTest
    fun tearDown() = tearDownCallbackTest()

    @Test
    fun `init transforms restore authentication options and preserves extensions and transports`() {
        val data = JsonObject(authenticationData() + mapOf(
            "userVerification" to JsonPrimitive("preferred"),
            "allowCredentials" to buildJsonArray {
                addJsonObject {
                    put("type", "public-key")
                    putJsonArray("id") { add(1); add(2); add(3); add(-1) }
                    putJsonArray("transports") { add("hybrid") }
                }
            },
            "extensions" to buildJsonObject { put("appid", "https://example.com") },
        ))

        val options = RestoreCredentialAuthenticationCallback().initialized(data)
            .publicKeyCredentialRequestOptions

        assertEquals("q-8_", options.string("challenge"))
        assertEquals(120000, options.int("timeout"))
        assertEquals("example.com", options.string("rpId"))
        assertEquals("preferred", options.string("userVerification"))
        val allowed = options["allowCredentials"]?.jsonArray?.get(0)?.jsonObject
        assertEquals("AQID_w", allowed.string("id"))
        assertEquals("hybrid", allowed?.get("transports")?.jsonArray?.get(0)!!.jsonPrimitive.content)
        assertEquals("https://example.com", options["extensions"]?.jsonObject.string("appid"))
    }

    @Test
    fun `init applies authentication defaults including empty allow credentials`() {
        val data = JsonObject(authenticationData() - "timeout")
        val options = RestoreCredentialAuthenticationCallback().initialized(data)
            .publicKeyCredentialRequestOptions

        assertEquals(60000, options.int("timeout"))
        assertEquals("discouraged", options.string("userVerification"))
        assertEquals(0, options["allowCredentials"]?.jsonArray?.size)
    }

    @Test
    fun `init rejects wrong action intent RP and timeout`() {
        val inputs = listOf(
            JsonObject(authenticationData() + ("_action" to JsonPrimitive("webauthn_authentication"))),
            JsonObject(authenticationData() + ("credentialIntent" to JsonPrimitive("PASSKEY"))),
            JsonObject(authenticationData() - "relyingPartyId"),
            JsonObject(authenticationData() + ("timeout" to JsonPrimitive("later"))),
        )
        inputs.forEach { data ->
            assertFailsWith<RestoreCredentialCallbackParseException> {
                RestoreCredentialAuthenticationCallback().initialized(data)
            }
        }
    }

    @Test
    fun `init transforms the server sign-in payload exactly`() {
        val data = Json.parseToJsonElement(SERVER_AUTHENTICATION_DATA).jsonObject

        val options = RestoreCredentialAuthenticationCallback().initialized(data)
            .publicKeyCredentialRequestOptions

        val expected = Json.parseToJsonElement(
            """
            {
              "challenge": "qfx4TT0-fBU-IzzFObOLaTEnO3LuHBmf1RPR3ty-uu0",
              "timeout": 60000,
              "rpId": "idc.petrov.ca",
              "allowCredentials": [],
              "userVerification": "discouraged",
              "extensions": {}
            }
            """,
        ).jsonObject
        assertEquals(expected, options)
    }

    @Test
    fun `init rejects missing or invalid relying party id with typed failure`() {
        listOf(
            JsonObject(authenticationData() - "relyingPartyId"),
            JsonObject(authenticationData() + ("relyingPartyId" to JsonPrimitive(""))),
            JsonObject(authenticationData() + ("relyingPartyId" to buildJsonObject { })),
        ).forEach { data ->
            val error = assertFailsWith<RestoreCredentialCallbackParseException> {
                RestoreCredentialAuthenticationCallback().initialized(data)
            }
            assertEquals("Missing or invalid field: relyingPartyId", error.message)
        }
    }

    @Test
    fun `init rejects allowCredentials that is not an array with typed failure`() {
        listOf(
            JsonPrimitive(""),
            JsonPrimitive("[]"),
            buildJsonObject { },
        ).forEach { value ->
            val data = JsonObject(authenticationData() + ("allowCredentials" to value))
            assertFailsWith<RestoreCredentialCallbackParseException> {
                RestoreCredentialAuthenticationCallback().initialized(data)
            }
        }
    }

    @Test
    fun `init treats absent allowCredentials as empty`() {
        val options = RestoreCredentialAuthenticationCallback()
            .initialized(JsonObject(authenticationData() - "allowCredentials"))
            .publicKeyCredentialRequestOptions

        assertEquals(0, options["allowCredentials"]?.jsonArray?.size)
    }

    @Test
    fun `init accepts allowed credential ids as strings and signed byte arrays`() {
        val data = JsonObject(authenticationData() + ("allowCredentials" to buildJsonArray {
            addJsonObject {
                put("type", "public-key")
                put("id", "q+8/")
            }
            addJsonObject {
                put("type", "public-key")
                putJsonArray("id") {
                    add(1)
                    add(2)
                    add(3)
                    add(-1)
                }
            }
        }))

        val allowed = RestoreCredentialAuthenticationCallback().initialized(data)
            .publicKeyCredentialRequestOptions["allowCredentials"]!!.jsonArray

        assertEquals(listOf("q-8_", "AQID_w"), allowed.map { it.jsonObject.string("id") })
    }

    @Test
    fun `init rejects invalid allowed credential descriptors with typed failure`() {
        listOf(
            buildJsonObject { put("type", "public-key"); put("id", "not base64!") },
            buildJsonObject { put("type", "public-key"); put("id", JsonNull) },
            buildJsonObject { put("id", "q-8_") },
        ).forEach { descriptor ->
            val data = JsonObject(
                authenticationData() + ("allowCredentials" to buildJsonArray { add(descriptor) }),
            )
            assertFailsWith<RestoreCredentialCallbackParseException> {
                RestoreCredentialAuthenticationCallback().initialized(data)
            }
        }
    }

    @Test
    fun `init no longer accepts the legacy underscore sign-in fields`() {
        val legacy = JsonObject(
            authenticationData() - "relyingPartyId" - "allowCredentials" + mapOf(
                "allowCredentials" to JsonPrimitive(""),
                "_allowCredentials" to buildJsonArray { },
                "_relyingPartyId" to JsonPrimitive("example.com"),
            ),
        )

        assertFailsWith<RestoreCredentialCallbackParseException> {
            RestoreCredentialAuthenticationCallback().initialized(legacy)
        }
    }

    @Test
    fun `authenticate submits the raw legacy string for the server payload without supportsJsonResponse`() =
        runTest {
            val data = Json.parseToJsonElement(SERVER_AUTHENTICATION_DATA).jsonObject
            assertNull(data["supportsJsonResponse"])
            val callback = RestoreCredentialAuthenticationCallback().initialized(data)
            coEvery { client.retrieve(any(), any()) } returns Result.success(assertionResponse())

            assertTrue(callback.authenticate().isSuccess)

            assertEquals(
                "{\"type\":\"webauthn.get\"}::-93,99,102,109,116,100,110,111,110,101::-93,99,102,109,116,100,110,111,110,101::raw-id::user-handle",
                outcome.value,
            )
        }

    @Test
    fun `authenticate wraps the outcome when the server payload sets supportsJsonResponse true`() =
        runTest {
            val data = JsonObject(
                Json.parseToJsonElement(SERVER_AUTHENTICATION_DATA).jsonObject +
                    ("supportsJsonResponse" to JsonPrimitive(true)),
            )
            val callback = RestoreCredentialAuthenticationCallback().initialized(data)
            coEvery { client.retrieve(any(), any()) } returns Result.success(assertionResponse())

            assertTrue(callback.authenticate().isSuccess)

            val wrapped = Json.parseToJsonElement(outcome.value).jsonObject
            assertEquals("platform", wrapped.string("authenticatorAttachment"))
            assertEquals(
                "{\"type\":\"webauthn.get\"}::-93,99,102,109,116,100,110,111,110,101::-93,99,102,109,116,100,110,111,110,101::raw-id::user-handle",
                wrapped.string("legacyData"),
            )
        }

    @Test
    fun `init ignores non data output`() {
        val callback = RestoreCredentialAuthenticationCallback()
        callback.journey = journey
        callback.continueNode = continueNode
        callback.init(buildJsonObject {
            putJsonArray("output") {
                addJsonObject {
                    put("name", "other")
                    put("value", authenticationData())
                }
            }
        })

        assertFailsWith<UninitializedPropertyAccessException> {
            callback.publicKeyCredentialRequestOptions
        }
    }

    @Test
    fun `authenticate submits exact legacy assertion and decodes user handle`() = runTest {
        val callback = RestoreCredentialAuthenticationCallback().initialized(authenticationData())
        coEvery { client.retrieve(any(), any()) } returns Result.success(assertionResponse())

        val result = callback.authenticate()

        assertTrue(result.isSuccess)
        assertEquals(
            "{\"type\":\"webauthn.get\"}::-93,99,102,109,116,100,110,111,110,101::-93,99,102,109,116,100,110,111,110,101::raw-id::user-handle",
            outcome.value,
        )
        coVerify { client.retrieve(callback.publicKeyCredentialRequestOptions, any()) }
        coVerify(exactly = 0) { client.create(any(), any()) }
    }

    @Test
    fun `authenticate submits JSON assertion with platform fallback and empty user handle`() = runTest {
        val data = JsonObject(authenticationData() + ("supportsJsonResponse" to JsonPrimitive(true)))
        val callback = RestoreCredentialAuthenticationCallback().initialized(data)
        val response = assertionResponse(includeUserHandle = false)
        coEvery { client.retrieve(any(), any()) } returns Result.success(response)

        val result = callback.authenticate()

        assertTrue(result.isSuccess)
        val wrapped = Json.parseToJsonElement(outcome.value).jsonObject
        assertEquals("platform", wrapped.string("authenticatorAttachment"))
        assertEquals(
            "{\"type\":\"webauthn.get\"}::-93,99,102,109,116,100,110,111,110,101::-93,99,102,109,116,100,110,111,110,101::raw-id::",
            wrapped.string("legacyData"),
        )
    }

    @Test
    fun `authenticate maps unsupported cancellation DOM and unknown failures`() = runTest {
        val callback = RestoreCredentialAuthenticationCallback().initialized(authenticationData())
        val cases = listOf(
            GetCredentialUnsupportedException("unsupported") to "unsupported",
            GetCredentialProviderConfigurationException("provider") to "unsupported",
            GetCredentialCancellationException("cancelled") to "ERROR::NotAllowedError:cancelled",
            NoCredentialException("none") to "ERROR::NotFoundError:none",
            GetPublicKeyCredentialDomException(InvalidStateError(), "invalid") to
                "ERROR::InvalidStateError:invalid",
            IllegalStateException("failed") to "ERROR::UnknownError:failed",
        )
        cases.forEach { (failure, expected) ->
            outcome.value = ""
            coEvery { client.retrieve(any(), any()) } returns Result.failure(failure)
            val result = callback.authenticate()
            assertTrue(result.isFailure)
            assertEquals(expected, outcome.value)
        }
    }

    @Test
    fun `authenticate maps malformed assertion to typed unknown failure`() = runTest {
        val callback = RestoreCredentialAuthenticationCallback().initialized(authenticationData())
        coEvery { client.retrieve(any(), any()) } returns Result.success(buildJsonObject { })

        val result = callback.authenticate()

        assertIs<RestoreCredentialCallbackParseException>(result.exceptionOrNull())
        assertTrue(outcome.value.startsWith("ERROR::UnknownError:"))
    }

    @Test
    fun `authenticate succeeds without an outcome callback`() = runTest {
        callbacks.clear()
        val callback = RestoreCredentialAuthenticationCallback().initialized(authenticationData())
        coEvery { client.retrieve(any(), any()) } returns Result.success(assertionResponse())

        assertTrue(callback.authenticate().isSuccess)
    }

    @Test
    fun `authenticate propagates coroutine cancellation without outcome`() = runTest {
        val callback = RestoreCredentialAuthenticationCallback().initialized(authenticationData())
        coEvery { client.retrieve(any(), any()) } coAnswers { awaitCancellation() }
        var result: Result<JsonObject>? = null

        val job = launch { result = callback.authenticate() }
        runCurrent()
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertNull(result)
        assertEquals("", outcome.value)
    }

    @Test
    fun `authenticate does not submit an outcome when cancelled after the client returns`() = runTest {
        val callback = RestoreCredentialAuthenticationCallback().initialized(authenticationData())
        coEvery { client.retrieve(any(), any()) } coAnswers {
            currentCoroutineContext().cancel()
            Result.success(assertionResponse())
        }
        var result: Result<JsonObject>? = null

        val job = launch { result = callback.authenticate() }
        job.join()

        assertTrue(job.isCancelled)
        assertNull(result)
        assertEquals("", outcome.value)
    }

    @Test
    fun `authenticate does not map a failure to an outcome when cancelled`() = runTest {
        val callback = RestoreCredentialAuthenticationCallback().initialized(authenticationData())
        coEvery { client.retrieve(any(), any()) } coAnswers {
            currentCoroutineContext().cancel()
            Result.failure(IllegalStateException("failed"))
        }
        var result: Result<JsonObject>? = null

        val job = launch { result = callback.authenticate() }
        job.join()

        assertTrue(job.isCancelled)
        assertNull(result)
        assertEquals("", outcome.value)
    }


    @Test
    fun `authenticate maps a client that throws to a typed unknown failure`() = runTest {
        val callback = RestoreCredentialAuthenticationCallback().initialized(authenticationData())
        coEvery { client.retrieve(any(), any()) } throws IllegalStateException("boom")

        val result = callback.authenticate()

        assertIs<IllegalStateException>(result.exceptionOrNull())
        assertEquals("ERROR::UnknownError:boom", outcome.value)
    }

    @Test
    fun `authenticate wraps an undecodable response in a typed parse failure`() = runTest {
        val callback = RestoreCredentialAuthenticationCallback().initialized(authenticationData())
        val response = buildJsonObject {
            put("rawId", "raw-id")
            putJsonObject("response") {
                put("clientDataJSON", "!!! not base64 !!!")
                put("authenticatorData", "o2NmbXRkbm9uZQ")
                put("signature", "o2NmbXRkbm9uZQ")
            }
        }
        coEvery { client.retrieve(any(), any()) } returns Result.success(response)

        val result = callback.authenticate()

        val failure = result.exceptionOrNull()
        assertIs<RestoreCredentialCallbackParseException>(failure)
        assertEquals("Invalid restore credential authentication response", failure.message)
        assertTrue(failure.cause != null)
        assertTrue(outcome.value.startsWith("ERROR::UnknownError:"))
    }

}

private fun assertionResponse(includeUserHandle: Boolean = true): JsonObject = buildJsonObject {
    put("rawId", "raw-id")
    putJsonObject("response") {
        put("clientDataJSON", "eyJ0eXBlIjoid2ViYXV0aG4uZ2V0In0")
        put("authenticatorData", "o2NmbXRkbm9uZQ")
        put("signature", "o2NmbXRkbm9uZQ")
        if (includeUserHandle) put("userHandle", "dXNlci1oYW5kbGU")
    }
}
