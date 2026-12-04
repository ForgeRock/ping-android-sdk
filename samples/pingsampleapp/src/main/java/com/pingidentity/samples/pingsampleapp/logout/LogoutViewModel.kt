/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.samples.pingsampleapp.logout

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.pingidentity.journey.module.session
import com.pingidentity.journey.user as journeyUser
import com.pingidentity.davinci.user as davinciUser
import com.pingidentity.samples.pingsampleapp.config.daVinci
import com.pingidentity.samples.pingsampleapp.config.journey
import com.pingidentity.samples.pingsampleapp.config.journeyHasOidc
import com.pingidentity.samples.pingsampleapp.config.oidcDeviceClient
import com.pingidentity.samples.pingsampleapp.config.rarWeb
import com.pingidentity.samples.pingsampleapp.config.web
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

data class LogoutState(
    val daVinci: Boolean = false,
    val journey: Boolean = false,
    // SSO-only Journey session: logout must go through Workflow.signOff, not user().logout().
    val journeyNoOidc: Boolean = false,
    val oidc: Boolean = false,
    val oidcRar: Boolean = false,
    val oidcDeviceClient: Boolean = false,
    // Last logout/sign-off failure, shown until the next logout attempt clears it.
    val error: String? = null,
)
class LogoutViewModel: ViewModel() {
    val state = MutableStateFlow(LogoutState())

    /**
     * True when the applied Journey config has no `oidc` block but an SSO session exists.
     * session() reads DataStore-backed storage and can itself throw, so it is guarded.
     */
    private suspend fun journeyNoOidc(): Boolean =
        journeyHasOidc.not() && runCatching { journey?.session() }.getOrNull() != null

    fun listLogoutOptions() {
        viewModelScope.launch {
            val journeyUser = runCatching { journey?.journeyUser() }.getOrNull()
            val journeyNoOidc = journeyUser == null && journeyNoOidc()
            state.value = LogoutState(
                daVinci = daVinci?.davinciUser() != null,
                // An SSO-only Journey session counts as an active session even though
                // there is no OIDC-backed user object to log out.
                journey = journeyUser != null || journeyNoOidc,
                journeyNoOidc = journeyNoOidc,
                oidc = web?.user() != null,
                oidcRar = rarWeb?.user() != null,
                oidcDeviceClient = oidcDeviceClient?.user() != null,
                // listLogoutOptions() is a refresh, not a user action: keep any error from
                // the last logout visible so a failed server sign-off stays reportable.
                error = state.value.error,
            )
        }
    }

    /**
     * Signs off the SSO-only Journey session. Workflow.signOff() never throws — it returns
     * Result.failure for a failed server sign-off (the local token is deleted regardless, by
     * design in the Session module) — so the failure must be inspected, not caught.
     * @return An error message when remote sign-off failed, null on success.
     */
    private suspend fun signOffJourneyNoOidc(): String? =
        journey?.signOff()?.fold(
            onSuccess = { null },
            onFailure = { "Journey sign-off failed: ${it.message ?: "unexpected error"}" },
        )

    fun logoutJourney(onCompleted: () -> Unit) {
        viewModelScope.launch {
            // Compute fresh rather than trusting listLogoutOptions() to have run first —
            // a fast tap on a fresh screen would otherwise see the default (false).
            val error = if (journeyNoOidc()) {
                // SSO-only session: no OIDC user; signOff ends the AM session directly.
                signOffJourneyNoOidc()
            } else {
                runCatching { journey?.journeyUser()?.logout() }
                    .exceptionOrNull()?.let { "Journey logout failed: ${it.message ?: "unexpected error"}" }
            }
            state.value = state.value.copy(error = error)
            onCompleted()
        }
    }

    fun logoutDaVinci(onCompleted: () -> Unit) {
        viewModelScope.launch {
            daVinci?.davinciUser()?.logout()
            onCompleted()
        }
    }

    fun logoutOidcWeb(onCompleted: () -> Unit) {
        viewModelScope.launch {
            web?.user()?.logout()
            onCompleted()
        }
    }

    fun logoutOidcRar(onCompleted: () -> Unit) {
        viewModelScope.launch {
            rarWeb?.user()?.logout()
            onCompleted()
        }
    }

    fun logoutOidcDeviceClient(onCompleted: () -> Unit) {
        viewModelScope.launch {
            oidcDeviceClient?.user()?.logout()
            onCompleted()
        }
    }

    fun logoutAll(onCompleted: () -> Unit) {
        viewModelScope.launch {
            // Logout from all active sessions. Each attempt is independent — a failure is
            // collected and reported, but does not stop the remaining sign-outs.
            val errors = mutableListOf<String>()
            try {
                if (journeyNoOidc()) {
                    // SSO-only Journey session: no OIDC user exists (see logoutJourney).
                    // signOff() returns Result.failure instead of throwing — inspect it.
                    signOffJourneyNoOidc()?.let { errors.add(it) }
                } else {
                    runCatching { journey?.journeyUser()?.logout() }
                        .onFailure { errors.add("Journey logout failed: ${it.message ?: "unexpected error"}") }
                }
                runCatching { daVinci?.davinciUser()?.logout() }
                    .onFailure { errors.add("DaVinci logout failed: ${it.message ?: "unexpected error"}") }
                runCatching { web?.user()?.logout() }
                    .onFailure { errors.add("OIDC Web logout failed: ${it.message ?: "unexpected error"}") }
                runCatching { rarWeb?.user()?.logout() }
                    .onFailure { errors.add("OIDC RAR logout failed: ${it.message ?: "unexpected error"}") }
                runCatching { oidcDeviceClient?.user()?.logout() }
                    .onFailure { errors.add("Device Auth Grant logout failed: ${it.message ?: "unexpected error"}") }
            } finally {
                state.value = state.value.copy(error = errors.takeIf { it.isNotEmpty() }?.joinToString("; "))
                onCompleted()
            }
        }
    }

    companion object {
        fun factory() = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return LogoutViewModel() as T
            }
        }
    }
}