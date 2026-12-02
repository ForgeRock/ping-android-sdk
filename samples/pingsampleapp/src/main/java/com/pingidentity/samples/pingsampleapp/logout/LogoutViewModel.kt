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
            )
        }
    }

    fun logoutJourney(onCompleted: () -> Unit) {
        viewModelScope.launch {
            // Compute fresh rather than trusting listLogoutOptions() to have run first —
            // a fast tap on a fresh screen would otherwise see the default (false).
            if (journeyNoOidc()) {
                // SSO-only session: no OIDC user; signOff ends the AM session directly.
                journey?.signOff()
            } else {
                runCatching { journey?.journeyUser()?.logout() }
            }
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
            // Logout from all active sessions
            try {
                if (journeyNoOidc()) {
                    // SSO-only Journey session: no OIDC user exists (see logoutJourney).
                    runCatching { journey?.signOff() }
                } else {
                    runCatching { journey?.journeyUser()?.logout() }
                }
                runCatching { daVinci?.davinciUser()?.logout() }
                runCatching { web?.user()?.logout() }
                runCatching { rarWeb?.user()?.logout() }
                runCatching { oidcDeviceClient?.user()?.logout() }
            } finally {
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