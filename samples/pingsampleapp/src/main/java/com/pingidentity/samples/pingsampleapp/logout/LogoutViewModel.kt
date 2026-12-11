/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.samples.pingsampleapp.logout

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.pingidentity.davinci.user as davinciUser
import com.pingidentity.journey.Journey
import com.pingidentity.journey.user as journeyUser
import com.pingidentity.samples.pingsampleapp.config.daVinci
import com.pingidentity.samples.pingsampleapp.config.journey
import com.pingidentity.samples.pingsampleapp.config.oidcDeviceClient
import com.pingidentity.samples.pingsampleapp.config.rarWeb
import com.pingidentity.samples.pingsampleapp.config.ssoOnlyJourney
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

class LogoutViewModel : ViewModel() {
    val state = MutableStateFlow(LogoutState())

    fun listLogoutOptions() {
        viewModelScope.launch {
            val journeyUser = runCatching { journey?.journeyUser() }.getOrNull()
            val journeyNoOidc = journeyUser == null && ssoOnlyJourney() != null
            state.value = LogoutState(
                daVinci = daVinci?.davinciUser() != null,
                // An SSO-only Journey session counts as an active session even though
                // there is no OIDC-backed user object to log out.
                journey = journeyUser != null || journeyNoOidc,
                journeyNoOidc = journeyNoOidc,
                oidc = web?.user() != null,
                oidcRar = rarWeb?.user() != null,
                oidcDeviceClient = oidcDeviceClient?.user() != null,
                // Refreshing the list must not hide a just-reported sign-off failure.
                error = state.value.error,
            )
        }
    }

    /**
     * Workflow.signOff() returns Result.failure for a failed server sign-off, while the
     * Session module deletes the local token regardless. Inspect the result to report it.
     */
    private suspend fun signOffJourneyNoOidc(journey: Journey): String? =
        journey.signOff().fold(
            onSuccess = { null },
            onFailure = { "Journey sign-off failed: ${it.message ?: "unexpected error"}" },
        )

    fun logoutJourney(onCompleted: () -> Unit) {
        viewModelScope.launch {
            state.value = state.value.copy(error = null)
            // Capture the applied Journey once so sign-off targets the session just detected.
            val ssoOnly = ssoOnlyJourney()
            val error = if (ssoOnly != null) {
                signOffJourneyNoOidc(ssoOnly)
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
            state.value = state.value.copy(error = null)
            daVinci?.davinciUser()?.logout()
            onCompleted()
        }
    }

    fun logoutOidcWeb(onCompleted: () -> Unit) {
        viewModelScope.launch {
            state.value = state.value.copy(error = null)
            web?.user()?.logout()
            onCompleted()
        }
    }

    fun logoutOidcRar(onCompleted: () -> Unit) {
        viewModelScope.launch {
            state.value = state.value.copy(error = null)
            rarWeb?.user()?.logout()
            onCompleted()
        }
    }

    fun logoutOidcDeviceClient(onCompleted: () -> Unit) {
        viewModelScope.launch {
            state.value = state.value.copy(error = null)
            oidcDeviceClient?.user()?.logout()
            onCompleted()
        }
    }

    fun logoutAll(onCompleted: () -> Unit) {
        viewModelScope.launch {
            state.value = state.value.copy(error = null)
            var error: String? = null
            try {
                val ssoOnly = ssoOnlyJourney()
                if (ssoOnly != null) {
                    error = signOffJourneyNoOidc(ssoOnly)
                } else {
                    runCatching { journey?.journeyUser()?.logout() }
                }
                runCatching { daVinci?.davinciUser()?.logout() }
                runCatching { web?.user()?.logout() }
                runCatching { rarWeb?.user()?.logout() }
                runCatching { oidcDeviceClient?.user()?.logout() }
            } finally {
                state.value = state.value.copy(error = error)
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
