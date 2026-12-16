/*
 * Copyright (c) 2025 - 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.journey.callback

import com.pingidentity.fido.journey.FidoAuthenticationCallback
import com.pingidentity.fido.journey.FidoRegistrationCallback
import com.pingidentity.journey.plugin.CallbackRegistry
import com.pingidentity.journey.plugin.Journey
import com.pingidentity.restore.credential.journey.RestoreCredentialAuthenticationCallback
import com.pingidentity.restore.credential.journey.RestoreCredentialRegistrationCallback
import com.pingidentity.logger.CONSOLE
import com.pingidentity.logger.Logger
import com.pingidentity.orchestrate.WorkflowConfig
import com.pingidentity.protect.journey.CallbackInitializer
import com.pingidentity.protect.journey.PingOneProtectEvaluationCallback
import com.pingidentity.protect.journey.PingOneProtectInitializeCallback
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MetadataCallbackTest {

    private lateinit var jsonObject: JsonObject

    private val journey: Journey = mockk()
    private val config: WorkflowConfig = mockk()
    private val logger: Logger = Logger.CONSOLE

    @BeforeTest
    fun setUp() {

        every { journey.config } returns config
        every { config.logger } returns logger

        jsonObject = Json.parseToJsonElement(
            """
            {
              "type": "MetadataCallback",
              "output": [
                {
                  "name": "data",
                  "value": {
                    "_action": "webauthn_authentication",
                    "challenge": "qnMsxgya8h6mUc6OyRu8jJ6Oq16tHV3cgE7juXGMDbg=",
                    "allowCredentials": "",
                    "_allowCredentials": [],
                    "timeout": "60000",
                    "userVerification": "preferred",
                    "relyingPartyId": "rpId: \"humorous-cuddly-carrot.glitch.me\",",
                    "_relyingPartyId": "humorous-cuddly-carrot.glitch.me",
                    "_type": "WebAuthn"
                  }
                }
              ]
            }
                    """
        ) as JsonObject
    }

    @Test
    fun initializesCorrectly() {
        val callback = MetadataCallback()
        callback.journey = journey
        callback.init(jsonObject)

        assertEquals("webauthn_authentication", callback.value["_action"]?.jsonPrimitive?.content)
        assertEquals("qnMsxgya8h6mUc6OyRu8jJ6Oq16tHV3cgE7juXGMDbg=", callback.value["challenge"]?.jsonPrimitive?.content)
        assertEquals("", callback.value["allowCredentials"]?.jsonPrimitive?.content)
        assertEquals(0, callback.value["_allowCredentials"]?.jsonArray?.size)
        assertEquals("60000", callback.value["timeout"]?.jsonPrimitive?.content)
        assertEquals("preferred", callback.value["userVerification"]?.jsonPrimitive?.content)
        assertEquals("rpId: \"humorous-cuddly-carrot.glitch.me\",", callback.value["relyingPartyId"]?.jsonPrimitive?.content)
        assertEquals("humorous-cuddly-carrot.glitch.me", callback.value["_relyingPartyId"]?.jsonPrimitive?.content)
        assertEquals("WebAuthn", callback.value["_type"]?.jsonPrimitive?.content)
    }

    @Test
    fun payloadReturnsCorrectly() {
        val callback = MetadataCallback()
        callback.journey = journey
        callback.init(jsonObject)

        val payload = callback.payload()
        assertEquals("webauthn_authentication", payload["output"]?.jsonArray?.get(0)?.jsonObject?.get("value")?.jsonObject?.get("_action")?.jsonPrimitive?.content)
        assertEquals("qnMsxgya8h6mUc6OyRu8jJ6Oq16tHV3cgE7juXGMDbg=", payload["output"]?.jsonArray?.get(0)?.jsonObject?.get("value")?.jsonObject?.get("challenge")?.jsonPrimitive?.content)
    }

    @Test
    fun `test init with fido registration`() {
        com.pingidentity.fido.journey.CallbackInitializer().create(mockk())
        jsonObject = Json.parseToJsonElement(
            """
            {
              "type": "MetadataCallback",
              "output": [
                {
                  "name": "data",
                  "value": {
                    "_action": "webauthn_registration",
                    "_type": "WebAuthn"
                  }
                }
              ]
            }
            """
        ) as JsonObject
        val callback = MetadataCallback()
        callback.journey = journey
        val actualCallback = callback.init(jsonObject)
        assertTrue(actualCallback is FidoRegistrationCallback)
    }

    @Test
    fun `test init with fido authentication`() {
        com.pingidentity.fido.journey.CallbackInitializer().create(mockk())
        jsonObject = Json.parseToJsonElement(
            """
            {
              "type": "MetadataCallback",
              "output": [
                {
                  "name": "data",
                  "value": {
                    "_action": "webauthn_authentication",
                    "_type": "WebAuthn"
                  }
                }
              ]
            }
            """
        ) as JsonObject
        val callback = MetadataCallback()
        callback.journey = journey
        val actualCallback = callback.init(jsonObject)
        assertTrue(actualCallback is FidoAuthenticationCallback)
    }

    @Test
    fun `test init with fido registration fallback`() {
        com.pingidentity.fido.journey.CallbackInitializer().create(mockk())
        jsonObject = Json.parseToJsonElement(
            """
            {
              "type": "MetadataCallback",
              "output": [
                {
                  "name": "data",
                  "value": {
                    "_type": "WebAuthn",
                    "pubKeyCredParams": []
                  }
                }
              ]
            }
            """
        ) as JsonObject
        val callback = MetadataCallback()
        callback.journey = journey
        val actualCallback = callback.init(jsonObject)
        assertTrue(actualCallback is FidoRegistrationCallback)
    }

    @Test
    fun `test init with fido authentication fallback`() {
        com.pingidentity.fido.journey.CallbackInitializer().create(mockk())
        jsonObject = Json.parseToJsonElement(
            """
            {
              "type": "MetadataCallback",
              "output": [
                {
                  "name": "data",
                  "value": {
                    "_type": "WebAuthn",
                    "allowCredentials": []
                  }
                }
              ]
            }
            """
        ) as JsonObject
        val callback = MetadataCallback()
        callback.journey = journey
        val actualCallback = callback.init(jsonObject)
        assertTrue(actualCallback is FidoAuthenticationCallback)
    }

    @Test
    fun `test init with protect initialize`() {
        CallbackInitializer().create(mockk())
        jsonObject = Json.parseToJsonElement(
            """
        {
            "type": "MetadataCallback",
            "output": [
                {
                    "name": "data",
                    "value": {
                        "_type": "PingOneProtect",  
                        "_action": "protect_initialize",
                        "envId" : "02fb4743-189a-4bc7-9d6c-a919edfe6447",
                        "consoleLogEnabled" : true,
                        "deviceAttributesToIgnore" : [],
                        "customHost" : "",
                        "lazyMetadata" : true,
                        "behavioralDataCollection" : true,
                        "disableHub" : true,
                        "deviceKeyRsyncIntervals" : 10,
                        "enableTrust" : true,
                        "disableTags" : true
                     }
                }
            ],
            "_id": 0
        }
                    """
        ) as JsonObject
        val callback = MetadataCallback()
        callback.journey = journey
        val actualCallback = callback.init(jsonObject)
        assertTrue(actualCallback is PingOneProtectInitializeCallback)
        assertTrue("02fb4743-189a-4bc7-9d6c-a919edfe6447" == actualCallback.envId)
        assertTrue(actualCallback.consoleLogEnabled)
        assertTrue(actualCallback.lazyMetadata)
        assertTrue(actualCallback.behavioralDataCollection)
        assertEquals("", actualCallback.customHost)
        assertTrue(actualCallback.deviceAttributesToIgnore.isEmpty())
    }

    @Test
    fun `test init with protect evaluation`() {
        CallbackInitializer().create(mockk())
        jsonObject = Json.parseToJsonElement(
            """
        {   
            "type": "MetadataCallback",
            "output": [
                {
                    "name": "data",
                    "value": {
                        "_type": "PingOneProtect",  
                        "_action": "protect_risk_evaluation",
                        "envId" : "some_id",
                        "pauseBehavioralData" : true
                     }
                }
            ],
            "_id": 0
        }
                    """
        ) as JsonObject
        val callback = MetadataCallback()
        callback.journey = journey
        val actualCallback = callback.init(jsonObject)
        assertTrue(actualCallback is PingOneProtectEvaluationCallback)
        assertTrue(actualCallback.pauseBehavioralData)

    }

    @Test
    fun `restore registration action routes to dedicated callback`() {
        com.pingidentity.restore.credential.journey.CallbackInitializer().create(mockk())

        val actual = MetadataCallback().apply { journey = this@MetadataCallbackTest.journey }
            .init(restoreCallbackJson("android_restore_credentials_registration"))

        assertTrue(actual is RestoreCredentialRegistrationCallback)
        assertEquals("q-8_", (actual as RestoreCredentialRegistrationCallback)
            .publicKeyCredentialCreationOptions["challenge"]?.jsonPrimitive?.content)
    }

    @Test
    fun `restore sign in action routes to dedicated callback`() {
        com.pingidentity.restore.credential.journey.CallbackInitializer().create(mockk())

        val actual = MetadataCallback().apply { journey = this@MetadataCallbackTest.journey }
            .init(restoreCallbackJson("android_restore_credentials_sign_in"))

        assertTrue(actual is RestoreCredentialAuthenticationCallback)
        assertEquals("discouraged", (actual as RestoreCredentialAuthenticationCallback)
            .publicKeyCredentialRequestOptions["userVerification"]?.jsonPrimitive?.content)
    }

    @Test
    fun `restore action with wrong intent remains metadata`() {
        com.pingidentity.restore.credential.journey.CallbackInitializer().create(mockk())

        val actual = MetadataCallback().apply { journey = this@MetadataCallbackTest.journey }
            .init(restoreCallbackJson(
                "android_restore_credentials_sign_in",
                intent = "PASSKEY",
                includeRequiredData = false,
            ))

        assertTrue(actual is MetadataCallback)
    }

    @Test
    fun `restore action without registered callback remains metadata`() {
        mockkObject(CallbackRegistry)
        every { CallbackRegistry.callbacks() } returns emptyMap()
        try {
            listOf(
                "android_restore_credentials_registration",
                "android_restore_credentials_sign_in",
            ).forEach { action ->
                val actual = MetadataCallback().apply { journey = this@MetadataCallbackTest.journey }
                    .init(restoreCallbackJson(action, includeRequiredData = false))
                assertTrue(actual is MetadataCallback)
            }
        } finally {
            unmockkObject(CallbackRegistry)
        }
    }

    @Test
    fun `ordinary webauthn action still routes to FIDO after restore registrations`() {
        com.pingidentity.restore.credential.journey.CallbackInitializer().create(mockk())
        com.pingidentity.fido.journey.CallbackInitializer().create(mockk())

        val actual = MetadataCallback().apply { journey = this@MetadataCallbackTest.journey }
            .init(jsonObject)

        assertTrue(actual is FidoAuthenticationCallback)
    }

    private fun restoreCallbackJson(
        action: String,
        intent: String = "RESTORE_CREDENTIAL",
        includeRequiredData: Boolean = true,
    ): JsonObject {
        val data = buildJsonObject {
            put("_action", action)
            put("credentialIntent", intent)
            if (includeRequiredData) {
                put("challenge", "q+8/")
                if (action == "android_restore_credentials_registration") {
                    put("relyingPartyId", "example.com")
                    put("relyingPartyName", "Example RP")
                    put("userId", "dXNlcklk")
                    put("userName", "user")
                    put("displayName", "User")
                    putJsonArray("pubKeyCredParams") {
                        addJsonObject {
                            put("type", "public-key")
                            put("alg", -7)
                        }
                    }
                } else {
                    put("relyingPartyId", "example.com")
                    putJsonArray("allowCredentials") { }
                }
            }
        }
        return buildJsonObject {
            put("type", "MetadataCallback")
            putJsonArray("output") {
                addJsonObject {
                    put("name", "data")
                    put("value", data)
                }
            }
        }
    }
}