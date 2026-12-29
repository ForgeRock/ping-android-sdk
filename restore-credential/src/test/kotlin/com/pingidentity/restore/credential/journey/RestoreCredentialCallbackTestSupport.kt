/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.restore.credential.journey

import com.pingidentity.journey.plugin.Callback
import com.pingidentity.journey.plugin.Journey
import com.pingidentity.journey.plugin.ValueCallback
import com.pingidentity.journey.plugin.callbacks
import com.pingidentity.logger.Logger
import com.pingidentity.orchestrate.ContinueNode
import com.pingidentity.orchestrate.WorkflowConfig
import com.pingidentity.restore.credential.Constants
import com.pingidentity.restore.credential.RestoreCredentialClient
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

internal class TestValueCallback(
    override val id: String = Constants.WEB_AUTHN_OUTCOME,
    override var value: String = "",
) : ValueCallback {
    override fun init(jsonObject: JsonObject): Callback = this
    override fun payload(): JsonObject = buildJsonObject { }
}

internal abstract class RestoreCredentialCallbackTest {
    protected lateinit var client: RestoreCredentialClient
    protected lateinit var journey: Journey
    protected lateinit var continueNode: ContinueNode
    protected lateinit var outcome: TestValueCallback
    protected var callbacks: MutableList<Callback> = mutableListOf()
    private lateinit var originalFactory: (Logger) -> RestoreCredentialClient

    protected fun setUpCallbackTest() {
        originalFactory = RestoreCredentialClientProvider.factory
        client = mockk()
        RestoreCredentialClientProvider.factory = { client }
        outcome = TestValueCallback()
        callbacks = mutableListOf(outcome)
        continueNode = mockk()
        every { continueNode.actions } returns callbacks
        journey = mockk()
        val config = mockk<WorkflowConfig>()
        val logger = mockk<Logger>(relaxed = true)
        every { journey.config } returns config
        every { config.logger } returns logger
    }

    protected fun tearDownCallbackTest() {
        RestoreCredentialClientProvider.factory = originalFactory
    }

    protected fun <T : RestoreCredentialCallback> T.initialized(data: JsonObject): T = apply {
        this.journey = this@RestoreCredentialCallbackTest.journey
        this.continueNode = this@RestoreCredentialCallbackTest.continueNode
        init(callbackJson(data))
    }
}

internal fun callbackJson(data: JsonObject): JsonObject = buildJsonObject {
    put("type", "MetadataCallback")
    putJsonArray("output") {
        addJsonObject {
            put("name", "data")
            put("value", data)
        }
    }
}

internal fun registrationData(): JsonObject = buildJsonObject {
    put("_action", "android_restore_credentials_registration")
    put("credentialIntent", "RESTORE_CREDENTIAL")
    put("challenge", "q+8/")
    put("timeout", "120000")
    put("attestationPreference", "direct")
    put("relyingPartyName", "Example RP")
    put("relyingPartyId", "example.com")
    put("userId", "dXNlcklk")
    put("userName", "user")
    put("displayName", "User")
    putJsonArray("pubKeyCredParams") {
        addJsonObject {
            put("type", "public-key")
            put("alg", "-7")
        }
    }
}

internal fun authenticationData(): JsonObject = buildJsonObject {
    put("_action", "android_restore_credentials_sign_in")
    put("credentialIntent", "RESTORE_CREDENTIAL")
    put("challenge", "q+8/")
    put("timeout", "120000")
    put("relyingPartyId", "example.com")
    putJsonArray("allowCredentials") { }
}

/** The canonical registration payload sent by the server, used verbatim as a fixture. */
internal const val SERVER_REGISTRATION_DATA = """
{
  "_action": "android_restore_credentials_registration",
  "challenge": "/1loXS3TC0e4H842ILJUo+nSdzOeGgdgMX4j2KAO7L0=",
  "attestationPreference": "none",
  "userName": "demo",
  "userId": "ZGVtbw",
  "relyingPartyName": "ForgeRock",
  "authenticatorSelection": { "authenticatorAttachment": "platform", "userVerification": "discouraged", "residentKey": "required", "requireResidentKey": true },
  "pubKeyCredParams": [ { "type": "public-key", "alg": -7 }, { "type": "public-key", "alg": -257 } ],
  "timeout": "60000",
  "excludeCredentials": [],
  "displayName": "demo",
  "relyingPartyId": "idc.petrov.ca",
  "extensions": {},
  "credentialIntent": "RESTORE_CREDENTIAL"
}
"""

/** The canonical sign-in payload sent by the server, used verbatim as a fixture. */
internal const val SERVER_AUTHENTICATION_DATA = """
{
  "_action": "android_restore_credentials_sign_in",
  "challenge": "qfx4TT0+fBU+IzzFObOLaTEnO3LuHBmf1RPR3ty+uu0=",
  "allowCredentials": [],
  "timeout": "60000",
  "userVerification": "discouraged",
  "relyingPartyId": "idc.petrov.ca",
  "extensions": {},
  "credentialIntent": "RESTORE_CREDENTIAL"
}
"""
