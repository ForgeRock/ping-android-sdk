/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.restore.credential

import android.app.Activity
import android.content.Context
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CreateCredentialResponse
import androidx.credentials.CreateRestoreCredentialRequest
import androidx.credentials.CreateRestoreCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.GetRestoreCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.RestoreCredential
import androidx.credentials.exceptions.NoCredentialException
import androidx.credentials.exceptions.restorecredential.E2eeUnavailableException
import com.pingidentity.android.ContextProvider
import com.pingidentity.logger.Logger
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RestoreCredentialClientTest {

    private lateinit var context: Context
    private lateinit var activity: Activity
    private lateinit var credentialManager: CredentialManager
    private lateinit var client: RestoreCredentialClient

    @Before
    fun setUp() {
        context = mockk(relaxed = true)
        activity = mockk(relaxed = true)
        credentialManager = mockk(relaxed = true)

        mockkObject(ContextProvider)
        every { ContextProvider.context } returns context
        every { ContextProvider.currentActivity } returns activity

        mockkObject(CredentialManager.Companion)
        every { CredentialManager.create(any()) } returns credentialManager

        client = RestoreCredentialClient()
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `create returns JSON and requests cloud backup first`() = runTest {
        val input = creationInput()
        val request = slot<CreateRestoreCredentialRequest>()
        coEvery {
            credentialManager.createCredential(activity, capture(request))
        } returns createResponse("""{"id":"restore-id","response":{"attestationObject":"value"}}""")

        val result = client.create(input)

        assertEquals("restore-id", result.getOrThrow()["id"]?.jsonPrimitive?.content)
        assertEquals(input.toString(), request.captured.requestJson)
        assertTrue(request.captured.isCloudBackupEnabled)
        coVerify(exactly = 1) { credentialManager.createCredential(activity, any()) }
    }

    @Test
    fun `create retries exactly once without cloud backup after E2EE is unavailable`() = runTest {
        val requests = mutableListOf<CreateRestoreCredentialRequest>()
        coEvery {
            credentialManager.createCredential(activity, any())
        } answers {
            val request = secondArg<CreateRestoreCredentialRequest>()
            requests += request
            if (request.isCloudBackupEnabled) {
                throw E2eeUnavailableException("E2EE unavailable")
            }
            createResponse("""{"id":"local-restore-id"}""")
        }

        val result = client.create(creationInput())

        assertEquals("local-restore-id", result.getOrThrow()["id"]?.jsonPrimitive?.content)
        assertEquals(listOf(true, false), requests.map { it.isCloudBackupEnabled })
        coVerify(exactly = 2) { credentialManager.createCredential(activity, any()) }
    }

    @Test
    fun `create returns final E2EE failure after fallback fails`() = runTest {
        coEvery {
            credentialManager.createCredential(activity, any())
        } throws E2eeUnavailableException("E2EE unavailable")

        val result = client.create(creationInput())

        assertIs<E2eeUnavailableException>(result.exceptionOrNull())
        coVerify(exactly = 2) { credentialManager.createCredential(activity, any()) }
    }

    @Test
    fun `create logs the fallback failure rather than the original E2EE failure`() = runTest {
        val logger = mockk<Logger>(relaxed = true)
        val fallbackFailure = IllegalStateException("fallback failed")
        coEvery {
            credentialManager.createCredential(activity, any())
        } throwsMany listOf(E2eeUnavailableException("E2EE unavailable"), fallbackFailure)

        val result = RestoreCredentialClient { this.logger = logger }.create(creationInput())

        assertSame(fallbackFailure, result.exceptionOrNull())
        verify { logger.e("Create restore credential: local fallback failure", fallbackFailure) }
    }

    @Test
    fun `create does not fall back for unrelated failure`() = runTest {
        val failure = IllegalArgumentException("Invalid request")
        coEvery { credentialManager.createCredential(activity, any()) } throws failure

        val result = client.create(creationInput())

        assertSame(failure, result.exceptionOrNull())
        coVerify(exactly = 1) { credentialManager.createCredential(activity, any()) }
    }

    @Test
    fun `create applies request customizer`() = runTest {
        val customizedJson = buildJsonObject {
            put("challenge", "customized")
            put("user", buildJsonObject { put("id", "user-id") })
        }.toString()
        val request = slot<CreateRestoreCredentialRequest>()
        coEvery {
            credentialManager.createCredential(activity, capture(request))
        } returns createResponse("""{"id":"customized-id"}""")

        val result = client.create(creationInput()) {
            onCreateRestoreCredentialRequest { original ->
                assertEquals(creationInput().toString(), original.requestJson)
                CreateRestoreCredentialRequest(customizedJson, original.isCloudBackupEnabled)
            }
        }

        assertTrue(result.isSuccess)
        assertEquals(customizedJson, request.captured.requestJson)
    }

    @Test
    fun `create returns scoped failure for unexpected response type`() = runTest {
        coEvery {
            credentialManager.createCredential(activity, any())
        } returns mockk<CreateCredentialResponse>()

        val result = client.create(creationInput())

        assertIs<RestoreCredentialException>(result.exceptionOrNull())
    }

    @Test
    fun `create returns scoped failure for malformed response JSON`() = runTest {
        coEvery {
            credentialManager.createCredential(activity, any())
        } returns createResponse("not-json")

        val result = client.create(creationInput())

        assertIs<RestoreCredentialException>(result.exceptionOrNull())
    }

    @Test
    fun `create returns scoped failure when response JSON is not an object`() = runTest {
        coEvery {
            credentialManager.createCredential(activity, any())
        } returns createResponse("[]")

        val result = client.create(creationInput())

        assertIs<RestoreCredentialException>(result.exceptionOrNull())
    }

    @Test
    fun `create propagates cancellation without fallback`() = runTest {
        coEvery { credentialManager.createCredential(activity, any()) } coAnswers {
            awaitCancellation()
        }
        var result: Result<*>? = null

        val job = launch { result = client.create(creationInput()) }
        runCurrent()
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertNull(result)
        coVerify(exactly = 1) { credentialManager.createCredential(activity, any()) }
    }

    @Test
    fun `create does not fall back when cancelled before E2EE failure surfaces`() = runTest {
        coEvery { credentialManager.createCredential(activity, any()) } coAnswers {
            currentCoroutineContext().cancel()
            throw E2eeUnavailableException("E2EE unavailable")
        }
        var result: Result<*>? = null

        val job = launch { result = client.create(creationInput()) }
        job.join()

        assertTrue(job.isCancelled)
        assertNull(result)
        coVerify(exactly = 1) { credentialManager.createCredential(activity, any()) }
    }

    @Test
    fun `create propagates cancellation from fallback`() = runTest {
        var calls = 0
        coEvery { credentialManager.createCredential(activity, any()) } coAnswers {
            if (calls++ == 0) throw E2eeUnavailableException("E2EE unavailable")
            awaitCancellation()
        }
        var result: Result<*>? = null

        val job = launch { result = client.create(creationInput()) }
        runCurrent()
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertNull(result)
        coVerify(exactly = 2) { credentialManager.createCredential(activity, any()) }
    }

    @Test
    fun `create does not return fallback failure when cancelled during fallback`() = runTest {
        var calls = 0
        coEvery { credentialManager.createCredential(activity, any()) } coAnswers {
            if (calls++ == 0) throw E2eeUnavailableException("E2EE unavailable")
            currentCoroutineContext().cancel()
            throw IllegalStateException("fallback failed")
        }
        var result: Result<*>? = null

        val job = launch { result = client.create(creationInput()) }
        job.join()

        assertTrue(job.isCancelled)
        assertNull(result)
        coVerify(exactly = 2) { credentialManager.createCredential(activity, any()) }
    }

    @Test
    fun `retrieve uses exactly one restore option and returns restore credential JSON`() = runTest {
        val input = retrievalInput()
        val request = slot<GetCredentialRequest>()
        coEvery {
            credentialManager.getCredential(activity, capture(request))
        } returns getResponse(
            restoreCredential("""{"id":"restore-id","response":{"signature":"value"}}"""),
        )

        val result = client.retrieve(input)

        assertEquals("restore-id", result.getOrThrow()["id"]?.jsonPrimitive?.content)
        assertEquals(1, request.captured.credentialOptions.size)
        val option = assertIs<GetRestoreCredentialOption>(
            request.captured.credentialOptions.single(),
        )
        assertEquals(input.toString(), option.requestJson)
    }

    @Test
    fun `retrieve applies option customizer`() = runTest {
        val customizedJson = """{"challenge":"customized"}"""
        val request = slot<GetCredentialRequest>()
        coEvery {
            credentialManager.getCredential(activity, capture(request))
        } returns getResponse(restoreCredential("""{"id":"customized-id"}"""))

        val result = client.retrieve(retrievalInput()) {
            onGetRestoreCredentialOption { original ->
                assertEquals(retrievalInput().toString(), original.requestJson)
                GetRestoreCredentialOption(customizedJson)
            }
        }

        assertTrue(result.isSuccess)
        val option = assertIs<GetRestoreCredentialOption>(
            request.captured.credentialOptions.single(),
        )
        assertEquals(customizedJson, option.requestJson)
    }

    @Test
    fun `retrieve rejects public key credential instead of extracting it`() = runTest {
        coEvery {
            credentialManager.getCredential(activity, any<GetCredentialRequest>())
        } returns getResponse(mockk<PublicKeyCredential>())

        val result = client.retrieve(retrievalInput())

        assertIs<RestoreCredentialException>(result.exceptionOrNull())
    }

    @Test
    fun `retrieve returns scoped failure for malformed response JSON`() = runTest {
        coEvery {
            credentialManager.getCredential(activity, any<GetCredentialRequest>())
        } returns getResponse(restoreCredential("not-json"))

        val result = client.retrieve(retrievalInput())

        assertIs<RestoreCredentialException>(result.exceptionOrNull())
    }

    @Test
    fun `retrieve returns scoped failure when response JSON is not an object`() = runTest {
        coEvery {
            credentialManager.getCredential(activity, any<GetCredentialRequest>())
        } returns getResponse(restoreCredential("null"))

        val result = client.retrieve(retrievalInput())

        assertIs<RestoreCredentialException>(result.exceptionOrNull())
    }

    @Test
    fun `retrieve propagates no credential exception`() = runTest {
        val failure = mockk<NoCredentialException>()
        coEvery { credentialManager.getCredential(activity, any<GetCredentialRequest>()) } throws failure

        val result = client.retrieve(retrievalInput())

        assertSame(failure, result.exceptionOrNull())
    }

    @Test
    fun `retrieve propagates cancellation`() = runTest {
        coEvery { credentialManager.getCredential(activity, any<GetCredentialRequest>()) } coAnswers {
            awaitCancellation()
        }
        var result: Result<*>? = null

        val job = launch { result = client.retrieve(retrievalInput()) }
        runCurrent()
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertNull(result)
    }

    @Test
    fun `retrieve does not return failure when cancelled before it surfaces`() = runTest {
        coEvery { credentialManager.getCredential(activity, any<GetCredentialRequest>()) } coAnswers {
            currentCoroutineContext().cancel()
            throw IllegalStateException("provider failure")
        }
        var result: Result<*>? = null

        val job = launch { result = client.retrieve(retrievalInput()) }
        job.join()

        assertTrue(job.isCancelled)
        assertNull(result)
    }

    @Test
    fun `clear clears only restore credential state`() = runTest {
        val request = slot<ClearCredentialStateRequest>()
        coEvery { credentialManager.clearCredentialState(capture(request)) } returns Unit

        val result = client.clear()

        assertTrue(result.isSuccess)
        assertEquals(
            ClearCredentialStateRequest.TYPE_CLEAR_RESTORE_CREDENTIAL,
            request.captured.requestType,
        )
    }

    @Test
    fun `clear returns platform failure`() = runTest {
        val failure = IllegalStateException("Provider failure")
        coEvery { credentialManager.clearCredentialState(any()) } throws failure

        val result = client.clear()

        assertSame(failure, result.exceptionOrNull())
    }

    @Test
    fun `clear propagates cancellation`() = runTest {
        coEvery { credentialManager.clearCredentialState(any()) } coAnswers { awaitCancellation() }
        var result: Result<*>? = null

        val job = launch { result = client.clear() }
        runCurrent()
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertNull(result)
    }

    @Test
    fun `clear does not return failure when cancelled before it surfaces`() = runTest {
        coEvery { credentialManager.clearCredentialState(any()) } coAnswers {
            currentCoroutineContext().cancel()
            throw IllegalStateException("provider failure")
        }
        var result: Result<*>? = null

        val job = launch { result = client.clear() }
        job.join()

        assertTrue(job.isCancelled)
        assertNull(result)
    }

    private fun creationInput() = buildJsonObject {
        put("challenge", "test-challenge")
        put("user", buildJsonObject { put("id", "user-id") })
    }

    private fun retrievalInput() = buildJsonObject {
        put("challenge", "test-challenge")
    }

    private fun createResponse(json: String): CreateRestoreCredentialResponse = mockk {
        every { responseJson } returns json
    }

    private fun restoreCredential(json: String): RestoreCredential = mockk {
        every { authenticationResponseJson } returns json
    }

    private fun getResponse(credential: androidx.credentials.Credential): GetCredentialResponse =
        mockk {
            every { this@mockk.credential } returns credential
        }
}
