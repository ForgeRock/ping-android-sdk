/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.restore.credential.journey

import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialProviderConfigurationException
import androidx.credentials.exceptions.CreateCredentialUnsupportedException
import androidx.credentials.exceptions.domerrors.InvalidStateError
import androidx.credentials.exceptions.restorecredential.CreateRestoreCredentialDomException
import com.pingidentity.restore.credential.Constants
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
import kotlinx.serialization.json.int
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
internal class RestoreCredentialRegistrationCallbackTest : RestoreCredentialCallbackTest() {
    @BeforeTest
    fun setUp() = setUpCallbackTest()

    @AfterTest
    fun tearDown() = tearDownCallbackTest()

    @Test
    fun `init transforms all restore registration options and preserves optional fields`() {
        val data = JsonObject(registrationData() + mapOf(
            "excludeCredentials" to buildJsonArray {
                addJsonObject {
                    put("type", "public-key")
                    putJsonArray("id") {
                        add(1)
                        add(2)
                        add(3)
                        add(-1)
                    }
                    putJsonArray("transports") { add("internal") }
                }
            },
            "authenticatorSelection" to buildJsonObject {
                put("authenticatorAttachment", "platform")
                put("requireResidentKey", true)
                put("residentKey", "required")
            },
            "extensions" to buildJsonObject { put("credProps", true) },
        ))

        val options = RestoreCredentialRegistrationCallback().initialized(data)
            .publicKeyCredentialCreationOptions

        assertEquals("q-8_", options.string("challenge"))
        assertEquals(120000, options.int("timeout"))
        assertEquals("direct", options.string("attestation"))
        assertEquals("Example RP", options["rp"]?.jsonObject.string("name"))
        assertEquals("example.com", options["rp"]?.jsonObject.string("id"))
        assertEquals("ZFhObGNrbGs", options["user"]?.jsonObject.string("id"))
        assertEquals("user", options["user"]?.jsonObject.string("name"))
        assertEquals("User", options["user"]?.jsonObject.string("displayName"))
        assertEquals(-7, options["pubKeyCredParams"]?.jsonArray?.get(0)?.jsonObject.int("alg"))
        val excluded = options["excludeCredentials"]?.jsonArray?.get(0)?.jsonObject
        assertEquals("AQID_w", excluded.string("id"))
        assertEquals("internal", excluded?.get("transports")?.jsonArray?.get(0)?.jsonPrimitive?.content)
        val selection = options["authenticatorSelection"]?.jsonObject
        assertEquals("platform", selection.string("authenticatorAttachment"))
        assertEquals(JsonPrimitive(true), selection?.get("requireResidentKey"))
        assertEquals("required", selection.string("residentKey"))
        assertEquals("discouraged", selection.string("userVerification"))
        assertEquals(JsonPrimitive(true), options["extensions"]?.jsonObject?.get("credProps"))
    }

    @Test
    fun `init applies restore registration defaults`() {
        val data = JsonObject(registrationData() - "timeout" - "attestationPreference")
        val options = RestoreCredentialRegistrationCallback().initialized(data)
            .publicKeyCredentialCreationOptions

        assertEquals("none", options.string("attestation"))
        assertEquals(60000, options.int("timeout"))
        assertEquals("discouraged", options["authenticatorSelection"]?.jsonObject.string("userVerification"))
        assertEquals(0, options["excludeCredentials"]?.jsonArray?.size)
    }

    @Test
    fun `init rejects wrong action and credential intent with typed failure`() {
        listOf("_action" to JsonPrimitive("webauthn_registration"),
            "credentialIntent" to JsonPrimitive("PASSKEY")).forEach { change ->
            val data = JsonObject(registrationData() + change)
            assertFailsWith<RestoreCredentialCallbackParseException> {
                RestoreCredentialRegistrationCallback().initialized(data)
            }
        }
    }

    @Test
    fun `init rejects missing relying party and malformed scalar fields`() {
        val invalidInputs = listOf(
            JsonObject(registrationData() - "relyingPartyId"),
            JsonObject(registrationData() + ("challenge" to JsonPrimitive("not base64"))),
            JsonObject(registrationData() + ("timeout" to JsonPrimitive("soon"))),
        )
        invalidInputs.forEach { data ->
            assertFailsWith<RestoreCredentialCallbackParseException> {
                RestoreCredentialRegistrationCallback().initialized(data)
            }
        }
    }

    @Test
    fun `init transforms the server registration payload exactly`() {
        val data = Json.parseToJsonElement(SERVER_REGISTRATION_DATA).jsonObject

        val options = RestoreCredentialRegistrationCallback().initialized(data)
            .publicKeyCredentialCreationOptions

        val expected = Json.parseToJsonElement(
            """
            {
              "challenge": "_1loXS3TC0e4H842ILJUo-nSdzOeGgdgMX4j2KAO7L0",
              "timeout": 60000,
              "attestation": "none",
              "rp": { "name": "ForgeRock", "id": "idc.petrov.ca" },
              "user": { "id": "WkdWdGJ3", "name": "demo", "displayName": "demo" },
              "pubKeyCredParams": [
                { "type": "public-key", "alg": -7 },
                { "type": "public-key", "alg": -257 }
              ],
              "excludeCredentials": [],
              "authenticatorSelection": {
                "authenticatorAttachment": "platform",
                "userVerification": "discouraged",
                "residentKey": "required",
                "requireResidentKey": true
              },
              "extensions": {}
            }
            """,
        )
        assertEquals(expected, options)
    }

    @Test
    fun `init rejects missing or non array pubKeyCredParams with typed failure`() {
        listOf(
            JsonObject(registrationData() - "pubKeyCredParams"),
            JsonObject(registrationData() + ("pubKeyCredParams" to JsonPrimitive("[]"))),
            JsonObject(registrationData() + ("pubKeyCredParams" to buildJsonObject { })),
        ).forEach { data ->
            val error = assertFailsWith<RestoreCredentialCallbackParseException> {
                RestoreCredentialRegistrationCallback().initialized(data)
            }
            assertEquals("Missing or invalid field: pubKeyCredParams", error.message)
        }
    }

    @Test
    fun `init rejects missing relying party id with typed failure`() {
        val error = assertFailsWith<RestoreCredentialCallbackParseException> {
            RestoreCredentialRegistrationCallback()
                .initialized(JsonObject(registrationData() - "relyingPartyId"))
        }
        assertEquals("Missing or invalid field: relyingPartyId", error.message)
    }

    @Test
    fun `init no longer accepts the legacy underscore registration fields`() {
        val legacy = JsonObject(
            registrationData() - "pubKeyCredParams" - "relyingPartyId" + mapOf(
                "_pubKeyCredParams" to buildJsonArray {
                    addJsonObject {
                        put("type", "public-key")
                        put("alg", -7)
                    }
                },
                "_relyingPartyId" to JsonPrimitive("example.com"),
            ),
        )

        assertFailsWith<RestoreCredentialCallbackParseException> {
            RestoreCredentialRegistrationCallback().initialized(legacy)
        }
    }

    @Test
    fun `init accepts excluded credential ids as strings and signed byte arrays`() {
        val data = JsonObject(registrationData() + ("excludeCredentials" to buildJsonArray {
            addJsonObject {
                put("type", "public-key")
                put("id", "q+8/")
            }
            addJsonObject {
                put("type", "public-key")
                put("id", "q-8_")
            }
            addJsonObject {
                put("type", "public-key")
                put("id", "AQID_w")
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

        val excluded = RestoreCredentialRegistrationCallback().initialized(data)
            .publicKeyCredentialCreationOptions["excludeCredentials"]!!.jsonArray

        assertEquals(
            listOf("q-8_", "q-8_", "AQID_w", "AQID_w"),
            excluded.map { it.jsonObject.string("id") },
        )
    }

    @Test
    fun `init rejects invalid excluded credential ids with typed failure`() {
        listOf(
            JsonPrimitive("not base64!"),
            JsonPrimitive(""),
            JsonPrimitive(5),
            JsonNull,
            buildJsonObject { },
        ).forEach { id ->
            val data = JsonObject(registrationData() + ("excludeCredentials" to buildJsonArray {
                addJsonObject {
                    put("type", "public-key")
                    put("id", id)
                }
            }))
            assertFailsWith<RestoreCredentialCallbackParseException> {
                RestoreCredentialRegistrationCallback().initialized(data)
            }
        }
    }

    @Test
    fun `createRestoreKey submits the raw legacy string for the server payload without supportsJsonResponse`() =
        runTest {
            val data = Json.parseToJsonElement(SERVER_REGISTRATION_DATA).jsonObject
            assertNull(data["supportsJsonResponse"])
            val callback = RestoreCredentialRegistrationCallback().initialized(data)
            coEvery { client.create(any(), any()) } returns Result.success(attestationResponse())

            assertTrue(callback.createRestoreKey().isSuccess)

            assertEquals(
                "{\"type\":\"webauthn.create\"}::-93,99,102,109,116,100,110,111,110,101::raw-id::RestoreCredential",
                outcome.value,
            )
        }

    @Test
    fun `createRestoreKey wraps the outcome when the server payload sets supportsJsonResponse true`() =
        runTest {
            val data = JsonObject(
                Json.parseToJsonElement(SERVER_REGISTRATION_DATA).jsonObject +
                    ("supportsJsonResponse" to JsonPrimitive(true)),
            )
            val callback = RestoreCredentialRegistrationCallback().initialized(data)
            coEvery { client.create(any(), any()) } returns Result.success(attestationResponse())

            assertTrue(callback.createRestoreKey().isSuccess)

            val wrapped = Json.parseToJsonElement(outcome.value).jsonObject
            assertEquals("platform", wrapped.string("authenticatorAttachment"))
            assertEquals(
                "{\"type\":\"webauthn.create\"}::-93,99,102,109,116,100,110,111,110,101::raw-id::RestoreCredential",
                wrapped.string("legacyData"),
            )
        }

    @Test
    fun `init rejects non object data with typed failure`() {
        val callback = RestoreCredentialRegistrationCallback()
        callback.journey = journey
        val input = buildJsonObject {
            putJsonArray("output") {
                addJsonObject {
                    put("name", "data")
                    put("value", "malformed")
                }
            }
        }

        assertFailsWith<RestoreCredentialCallbackParseException> { callback.init(input) }
    }

    @Test
    fun `createRestoreKey submits exact legacy response and custom device name`() = runTest {
        val callback = RestoreCredentialRegistrationCallback().initialized(registrationData())
        coEvery { client.create(any(), any()) } returns Result.success(attestationResponse())

        val result = callback.createRestoreKey("My device")

        assertTrue(result.isSuccess)
        assertEquals(
            "{\"type\":\"webauthn.create\"}::-93,99,102,109,116,100,110,111,110,101::raw-id::My device",
            outcome.value,
        )
        coVerify { client.create(callback.publicKeyCredentialCreationOptions, any()) }
        coVerify(exactly = 0) { client.retrieve(any(), any()) }
    }

    @Test
    fun `createRestoreKey submits JSON response with returned attachment and default name`() = runTest {
        val data = JsonObject(registrationData() + ("supportsJsonResponse" to JsonPrimitive(true)))
        val callback = RestoreCredentialRegistrationCallback().initialized(data)
        val response = JsonObject(attestationResponse() + ("authenticatorAttachment" to JsonPrimitive("cross-platform")))
        coEvery { client.create(any(), any()) } returns Result.success(response)

        val result = callback.createRestoreKey()

        assertTrue(result.isSuccess)
        val wrapped = Json.parseToJsonElement(outcome.value).jsonObject
        assertEquals("cross-platform", wrapped.string("authenticatorAttachment"))
        assertEquals(
            "{\"type\":\"webauthn.create\"}::-93,99,102,109,116,100,110,111,110,101::raw-id::RestoreCredential",
            wrapped.string("legacyData"),
        )
    }

    @Test
    fun `createRestoreKey maps unsupported cancellation DOM and unknown failures`() = runTest {
        val callback = RestoreCredentialRegistrationCallback().initialized(registrationData())
        val cases = listOf(
            CreateCredentialUnsupportedException("unsupported") to "unsupported",
            CreateCredentialProviderConfigurationException("provider") to "unsupported",
            CreateCredentialCancellationException("cancelled") to "ERROR::NotAllowedError:cancelled",
            CreateRestoreCredentialDomException(InvalidStateError(), "invalid") to
                "ERROR::InvalidStateError:invalid",
            IllegalStateException("failed") to "ERROR::UnknownError:failed",
        )
        cases.forEach { (failure, expected) ->
            outcome.value = ""
            coEvery { client.create(any(), any()) } returns Result.failure(failure)
            val result = callback.createRestoreKey()
            assertTrue(result.isFailure)
            assertEquals(expected, outcome.value)
        }
    }

    @Test
    fun `createRestoreKey maps malformed attestation to typed unknown failure`() = runTest {
        val callback = RestoreCredentialRegistrationCallback().initialized(registrationData())
        coEvery { client.create(any(), any()) } returns Result.success(buildJsonObject { })

        val result = callback.createRestoreKey()

        assertIs<RestoreCredentialCallbackParseException>(result.exceptionOrNull())
        assertTrue(outcome.value.startsWith("ERROR::UnknownError:"))
    }

    @Test
    fun `createRestoreKey succeeds without an outcome callback`() = runTest {
        callbacks.clear()
        val callback = RestoreCredentialRegistrationCallback().initialized(registrationData())
        coEvery { client.create(any(), any()) } returns Result.success(attestationResponse())

        assertTrue(callback.createRestoreKey().isSuccess)
    }

    @Test
    fun `createRestoreKey propagates coroutine cancellation without outcome`() = runTest {
        val callback = RestoreCredentialRegistrationCallback().initialized(registrationData())
        coEvery { client.create(any(), any()) } coAnswers { awaitCancellation() }
        var result: Result<JsonObject>? = null

        val job = launch { result = callback.createRestoreKey() }
        runCurrent()
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertNull(result)
        assertEquals("", outcome.value)
    }

    @Test
    fun `createRestoreKey does not submit an outcome when cancelled after the client returns`() = runTest {
        val callback = RestoreCredentialRegistrationCallback().initialized(registrationData())
        coEvery { client.create(any(), any()) } coAnswers {
            currentCoroutineContext().cancel()
            Result.success(attestationResponse())
        }
        var result: Result<JsonObject>? = null

        val job = launch { result = callback.createRestoreKey() }
        job.join()

        assertTrue(job.isCancelled)
        assertNull(result)
        assertEquals("", outcome.value)
    }

    @Test
    fun `createRestoreKey does not map a failure to an outcome when cancelled`() = runTest {
        val callback = RestoreCredentialRegistrationCallback().initialized(registrationData())
        coEvery { client.create(any(), any()) } coAnswers {
            currentCoroutineContext().cancel()
            Result.failure(IllegalStateException("failed"))
        }
        var result: Result<JsonObject>? = null

        val job = launch { result = callback.createRestoreKey() }
        job.join()

        assertTrue(job.isCancelled)
        assertNull(result)
        assertEquals("", outcome.value)
    }


    @Test
    fun `createRestoreKey maps a client that throws to a typed unknown failure`() = runTest {
        val callback = RestoreCredentialRegistrationCallback().initialized(registrationData())
        coEvery { client.create(any(), any()) } throws IllegalStateException("boom")

        val result = callback.createRestoreKey()

        assertIs<IllegalStateException>(result.exceptionOrNull())
        assertEquals("ERROR::UnknownError:boom", outcome.value)
    }

    @Test
    fun `createRestoreKey wraps an undecodable response in a typed parse failure`() = runTest {
        val callback = RestoreCredentialRegistrationCallback().initialized(registrationData())
        val response = buildJsonObject {
            put("rawId", "raw-id")
            putJsonObject("response") {
                put("clientDataJSON", "!!! not base64 !!!")
                put("attestationObject", "o2NmbXRkbm9uZQ")
            }
        }
        coEvery { client.create(any(), any()) } returns Result.success(response)

        val result = callback.createRestoreKey()

        val failure = result.exceptionOrNull()
        assertIs<RestoreCredentialCallbackParseException>(failure)
        assertEquals("Invalid restore credential creation response", failure.message)
        assertTrue(failure.cause != null)
        assertTrue(outcome.value.startsWith("ERROR::UnknownError:"))
    }

    @Test
    fun `init rejects pubKeyCredParams entries that are not objects`() {
        val data = JsonObject(registrationData() + ("pubKeyCredParams" to buildJsonArray { add("public-key") }))

        val error = assertFailsWith<RestoreCredentialCallbackParseException> {
            RestoreCredentialRegistrationCallback().initialized(data)
        }

        assertEquals("Invalid public key credential parameter", error.message)
    }

    @Test
    fun `init rejects pubKeyCredParams entries without a numeric algorithm`() {
        listOf(
            buildJsonObject { put("type", "public-key") },
            buildJsonObject {
                put("type", "public-key")
                put("alg", "ES256")
            },
        ).forEach { parameter ->
            val data = JsonObject(registrationData() + ("pubKeyCredParams" to buildJsonArray { add(parameter) }))

            val error = assertFailsWith<RestoreCredentialCallbackParseException> {
                RestoreCredentialRegistrationCallback().initialized(data)
            }

            assertEquals("Missing or invalid credential algorithm", error.message)
        }
    }

    @Test
    fun `init rejects an authenticatorSelection that is not an object`() {
        val data = JsonObject(registrationData() + ("authenticatorSelection" to JsonPrimitive("platform")))

        val error = assertFailsWith<RestoreCredentialCallbackParseException> {
            RestoreCredentialRegistrationCallback().initialized(data)
        }

        assertEquals("Invalid authenticator selection", error.message)
    }

    @Test
    fun `init rejects excluded credential descriptors that are not objects`() {
        val data = JsonObject(registrationData() + ("excludeCredentials" to buildJsonArray { add("credential") }))

        val error = assertFailsWith<RestoreCredentialCallbackParseException> {
            RestoreCredentialRegistrationCallback().initialized(data)
        }

        assertEquals("Invalid credential descriptor", error.message)
    }

    @Test
    fun `init rejects excluded credential id bytes that are not numbers or out of range`() {
        listOf(JsonPrimitive("x"), JsonPrimitive(200), JsonPrimitive(-129)).forEach { invalidByte ->
            val data = JsonObject(registrationData() + ("excludeCredentials" to buildJsonArray {
                addJsonObject {
                    put("type", "public-key")
                    putJsonArray("id") {
                        add(1)
                        add(invalidByte)
                    }
                }
            }))

            val error = assertFailsWith<RestoreCredentialCallbackParseException> {
                RestoreCredentialRegistrationCallback().initialized(data)
            }

            assertEquals("Invalid credential descriptor byte", error.message)
        }
    }

}

private fun attestationResponse(): JsonObject = buildJsonObject {
    put("rawId", "raw-id")
    putJsonObject("response") {
        put("clientDataJSON", "eyJ0eXBlIjoid2ViYXV0aG4uY3JlYXRlIn0")
        put("attestationObject", "o2NmbXRkbm9uZQ")
    }
}

internal fun JsonObject?.string(field: String): String? =
    this?.get(field)?.jsonPrimitive?.content

internal fun JsonObject?.int(field: String): Int? = this?.get(field)?.jsonPrimitive?.int
