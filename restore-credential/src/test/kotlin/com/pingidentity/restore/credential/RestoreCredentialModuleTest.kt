/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.restore.credential

import com.pingidentity.logger.Logger
import com.pingidentity.network.ktor.KtorHttpClient
import com.pingidentity.orchestrate.EmptySession
import com.pingidentity.orchestrate.Module
import com.pingidentity.orchestrate.SuccessNode
import com.pingidentity.orchestrate.Workflow
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RestoreCredentialModuleTest {

    private lateinit var restoreClient: RestoreCredentialClient
    private lateinit var engine: MockEngine
    private var status = HttpStatusCode.OK
    private val events = mutableListOf<String>()
    private val logger = mockk<Logger>(relaxed = true)

    @Before
    fun setUp() {
        restoreClient = mockk()
        coEvery { restoreClient.clear() } returns Result.success(Unit)
        status = HttpStatusCode.OK
        events.clear()
        engine = MockEngine { request ->
            events += "http:${request.url.encodedPath}"
            respond("", status)
        }
    }

    @After
    fun tearDown() {
        engine.close()
    }

    /** Minimal module providing the mandatory transform so the workflow can run end to end. */
    private val transformModule = Module.of {
        transform { SuccessNode(session = EmptySession) }
    }

    private fun workflow(
        clearOnUnauthorized: Boolean? = null,
        extra: Module<Unit>? = null,
    ): Workflow = Workflow {
        httpClient = KtorHttpClient(HttpClient(engine))
        logger = this@RestoreCredentialModuleTest.logger
        module(transformModule)
        extra?.let { module(it) }
        module(RestoreCredentialModule) {
            client = restoreClient
            clearOnUnauthorized?.let { this.clearOnUnauthorized = it }
        }
    }

    @Test
    fun `default config does not clear on unauthorized`() {
        assertFalse(RestoreCredentialConfig().clearOnUnauthorized)
    }

    @Test
    fun `401 response clears restore credential once`() = runTest {
        status = HttpStatusCode.Unauthorized
        val node = workflow(clearOnUnauthorized = true).start()

        assertIs<SuccessNode>(node)
        coVerify(exactly = 1) { restoreClient.clear() }
    }

    @Test
    fun `non 401 responses do not clear restore credential`() = runTest {
        val workflow = workflow(clearOnUnauthorized = true)
        listOf(HttpStatusCode.OK, HttpStatusCode.Forbidden, HttpStatusCode.InternalServerError)
            .forEach {
                status = it
                workflow.start()
            }

        coVerify(exactly = 0) { restoreClient.clear() }
    }

    @Test
    fun `default workflow does not clear on 401`() = runTest {
        status = HttpStatusCode.Unauthorized
        workflow().start()

        coVerify(exactly = 0) { restoreClient.clear() }
    }

    @Test
    fun `clearOnUnauthorized false disables clearing on 401`() = runTest {
        status = HttpStatusCode.Unauthorized
        workflow(clearOnUnauthorized = false).start()

        coVerify(exactly = 0) { restoreClient.clear() }
    }

    @Test
    fun `clear failure on 401 does not fail the workflow`() = runTest {
        status = HttpStatusCode.Unauthorized
        coEvery { restoreClient.clear() } returns Result.failure(IllegalStateException("boom"))

        val node = workflow(clearOnUnauthorized = true).start()

        assertIs<SuccessNode>(node)
        coVerify(exactly = 1) { restoreClient.clear() }
    }

    @Test
    fun `signOff clears and preserves request and subsequent handlers`() = runTest {
        val before = Module.of { signOff { events += "before"; it } }
        val after = Module.of {
            signOff {
                events += "after"
                it
            }
        }
        coEvery { restoreClient.clear() } coAnswers {
            events += "clear"
            Result.success(Unit)
        }
        val workflow = Workflow {
            httpClient = KtorHttpClient(HttpClient(engine))
        logger = this@RestoreCredentialModuleTest.logger
            module(transformModule)
            module(before, priority = 1)
            module(RestoreCredentialModule, priority = 5) { client = restoreClient }
            module(after, priority = 20)
        }

        val result = workflow.signOff()

        assertTrue(result.isSuccess)
        // Clear runs in priority order, the other handlers still run, and the network call is made last
        assertEquals(listOf("before", "clear", "after", "http:"), events)
        coVerify(exactly = 1) { restoreClient.clear() }
    }

    @Test
    fun `signOff clears even when clearOnUnauthorized is false`() = runTest {
        val result = workflow(clearOnUnauthorized = false).signOff()

        assertTrue(result.isSuccess)
        coVerify(exactly = 1) { restoreClient.clear() }
    }

    @Test
    fun `signOff clear failure does not block sign off`() = runTest {
        val after = Module.of { signOff { events += "after"; it } }
        coEvery { restoreClient.clear() } returns Result.failure(IllegalStateException("boom"))

        val result = workflow(extra = after).signOff()

        assertTrue(result.isSuccess)
        assertEquals(listOf("after", "http:"), events)
    }

    @Test
    fun `signOff clear throwing non cancellation exception does not block sign off`() = runTest {
        coEvery { restoreClient.clear() } throws IllegalStateException("boom")

        val result = workflow().signOff()

        assertTrue(result.isSuccess)
        assertEquals(listOf("http:"), events)
    }

    @Test
    fun `cancellation propagates from signOff`() = runTest {
        // Workflow.signOff only rethrows when the calling coroutine is really cancelled
        coEvery { restoreClient.clear() } coAnswers {
            currentCoroutineContext().cancel()
            throw CancellationException("cancelled")
        }

        var completed = false
        val job = launch {
            workflow().signOff()
            completed = true
        }
        job.join()

        assertTrue(job.isCancelled)
        assertFalse(completed)
        assertTrue(events.none { it.startsWith("http") }, "events=$events")
        assertNotLoggedAsClearFailure()
    }

    @Test
    fun `cancelling a suspended clear propagates from signOff`() = runTest {
        coEvery { restoreClient.clear() } coAnswers { awaitCancellation() }

        var completed = false
        val job = launch {
            workflow().signOff()
            completed = true
        }
        runCurrent()
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertFalse(completed)
        assertTrue(events.none { it.startsWith("http") }, "events=$events")
        assertNotLoggedAsClearFailure()
    }

    @Test
    fun `cancelling a suspended clear propagates from response handler`() = runTest {
        status = HttpStatusCode.Unauthorized
        coEvery { restoreClient.clear() } coAnswers { awaitCancellation() }

        var node: Any? = null
        val job = launch { node = workflow().start() }
        runCurrent()
        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(null, node)
        assertNotLoggedAsClearFailure()
    }

    @Test
    fun `clear failure is logged without exposing the exception message`() = runTest {
        coEvery { restoreClient.clear() } returns
            Result.failure(IllegalStateException("secret-detail"))

        workflow().signOff()

        verify { logger.w("Failed to clear restore credential: IllegalStateException", any()) }
        verify(exactly = 0) { logger.w(match { it.contains("secret-detail") }, any()) }
    }

    private fun assertNotLoggedAsClearFailure() {
        verify(exactly = 0) {
            logger.w(match { it.startsWith("Failed to clear restore credential") }, any())
        }
    }
}
