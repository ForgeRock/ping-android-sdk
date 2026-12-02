/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.samples.pingsampleapp.userprofile

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.pingidentity.journey.module.session
import com.pingidentity.journey.user as journeyUser
import com.pingidentity.davinci.user as davinciUser
import com.pingidentity.oidc.OidcError
import com.pingidentity.samples.pingsampleapp.config.daVinci
import com.pingidentity.samples.pingsampleapp.config.journey
import com.pingidentity.samples.pingsampleapp.config.journeyHasOidc
import com.pingidentity.samples.pingsampleapp.config.oidcDeviceClient
import com.pingidentity.samples.pingsampleapp.config.rarWeb
import com.pingidentity.samples.pingsampleapp.config.web
import com.pingidentity.samples.pingsampleapp.userMessage
import com.pingidentity.utils.Result
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

enum class UserProfileType {
    JOURNEY,
    DAVINCI,
    OIDC,
    OIDC_RAR,
    AUTH_GRANT
}

data class UserProfileViewState(
    var selectedTab: UserProfileType = UserProfileType.JOURNEY,
    var journeyUser: JsonObject? = null,
    var journeyError: OidcError? = null,
    // Journey SSO session exists but the applied config has no `oidc` block.
    var journeyNoOidc: Boolean = false,
    var daVinciUser: JsonObject? = null,
    var daVinciError: OidcError? = null,
    var oidcUser: JsonObject? = null,
    var oidcError: OidcError? = null,
    var oidcRarUser: JsonObject? = null,
    var oidcRarError: OidcError? = null,
    var authGrantUser: JsonObject? = null,
    var authGrantError: OidcError? = null,
    var showRawJourneyUserInfo: Boolean = false,
    var showRawDaVinciUserInfo: Boolean = false,
    var showRawOidcUserInfo: Boolean = false,
    var showRawOidcRarUserInfo: Boolean = false,
    var showRawAuthGrantUserInfo: Boolean = false,
)

class UserProfileViewModel : ViewModel() {

    private val json: Json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    var state = MutableStateFlow(UserProfileViewState())
        private set

    val formattedJourneyUserInfo: String
        get() = state.value.journeyUser?.let {
            json.encodeToString(JsonObject.serializer(), it)
        } ?: state.value.journeyError?.userMessage() ?: "No user information available"

    val formattedDaVinciUserInfo: String
        get() = state.value.daVinciUser?.let {
            json.encodeToString(JsonObject.serializer(), it)
        } ?: state.value.daVinciError?.userMessage() ?: "No user information available"

    val formattedOidcUserInfo: String
        get() = state.value.oidcUser?.let {
            json.encodeToString(JsonObject.serializer(), it)
        } ?: state.value.oidcError?.userMessage() ?: "No user information available"

    val formattedOidcRarUserInfo: String
        get() = state.value.oidcRarUser?.let {
            json.encodeToString(JsonObject.serializer(), it)
        } ?: state.value.oidcRarError?.userMessage() ?: "No user information available"

    val formattedAuthGrantUserInfo: String
        get() = state.value.authGrantUser?.let {
            json.encodeToString(JsonObject.serializer(), it)
        } ?: state.value.authGrantError?.userMessage() ?: "No user information available"

    fun selectTab(tabType: UserProfileType) {
        state.update { it.copy(selectedTab = tabType) }
    }

    fun userinfo() {
        // Load user info for ALL authentication types to ensure all sessions are displayed
        journeyUserInfo()
        daVinciUserInfo()
        oidcUserInfo()
        oidcRarUserInfo()
        authGrantUserInfo()
    }

    fun toggleUserInfo() {
        when (state.value.selectedTab) {
            UserProfileType.JOURNEY -> toggleJourneyUserInfo()
            UserProfileType.DAVINCI -> toggleDaVinciUserInfo()
            UserProfileType.OIDC -> toggleOidcUserInfo()
            UserProfileType.OIDC_RAR -> toggleOidcRarUserInfo()
            UserProfileType.AUTH_GRANT -> toggleAuthGrantUserInfo()
        }
    }

    /**
     * True when the applied Journey config has no `oidc` block but an SSO session exists.
     * session() reads DataStore-backed storage and can itself throw, so it is guarded.
     */
    private suspend fun journeyNoOidc(): Boolean =
        journeyHasOidc.not() && runCatching { journey?.session() }.getOrNull() != null

    // Journey Operations
    private fun journeyUserInfo() {
        viewModelScope.launch {
            try {
                val user = journey?.journeyUser()
                if (user == null) {
                    // Distinguish "no session at all" from "session exists but the applied
                    // Journey config has no oidc block" — user() throws in the latter case.
                    val noOidc = journeyNoOidc()
                    state.update { s -> s.copy(journeyUser = null, journeyError = null, journeyNoOidc = noOidc) }
                    return@launch
                }
                when (val result = user.userinfo(false)) {
                    is Result.Failure -> state.update { s -> s.copy(journeyUser = null, journeyError = result.value, journeyNoOidc = false) }
                    is Result.Success -> state.update { s -> s.copy(journeyUser = result.value, journeyError = null, journeyNoOidc = false) }
                }
            } catch (e: Exception) {
                state.update { s -> s.copy(journeyUser = null, journeyError = null, journeyNoOidc = journeyNoOidc()) }
            }
        }
    }

    private fun toggleJourneyUserInfo() {
        state.update { s ->
            s.copy(showRawJourneyUserInfo = !s.showRawJourneyUserInfo)
        }
    }

    // DaVinci Operations
    private fun daVinciUserInfo() {
        viewModelScope.launch {
            try {
                val user = daVinci?.davinciUser()
                if (user == null) {
                    state.update { s -> s.copy(daVinciUser = null, daVinciError = null) }
                    return@launch
                }
                when (val result = user.userinfo(false)) {
                    is Result.Failure -> state.update { s -> s.copy(daVinciUser = null, daVinciError = result.value) }
                    is Result.Success -> state.update { s -> s.copy(daVinciUser = result.value, daVinciError = null) }
                }
            } catch (e: Exception) {
                state.update { s -> s.copy(daVinciUser = null, daVinciError = null) }
            }
        }
    }

    private fun toggleDaVinciUserInfo() {
        state.update { s ->
            s.copy(showRawDaVinciUserInfo = !s.showRawDaVinciUserInfo)
        }
    }

    // OIDC Operations
    private fun oidcUserInfo() {
        viewModelScope.launch {
            try {
                val user = web?.user()
                if (user == null) {
                    state.update { s -> s.copy(oidcUser = null, oidcError = null) }
                    return@launch
                }
                when (val result = user.userinfo(false)) {
                    is Result.Failure -> state.update { s -> s.copy(oidcUser = null, oidcError = result.value) }
                    is Result.Success -> state.update { s -> s.copy(oidcUser = result.value, oidcError = null) }
                }
            } catch (e: Exception) {
                state.update { s -> s.copy(oidcUser = null, oidcError = null) }
            }
        }
    }

    private fun toggleOidcUserInfo() {
        state.update { s ->
            s.copy(showRawOidcUserInfo = !s.showRawOidcUserInfo)
        }
    }

    // OIDC RAR Operations (dedicated RAR client, own storage)
    private fun oidcRarUserInfo() {
        viewModelScope.launch {
            try {
                val user = rarWeb?.user()
                if (user == null) {
                    state.update { s -> s.copy(oidcRarUser = null, oidcRarError = null) }
                    return@launch
                }
                when (val result = user.userinfo(false)) {
                    is Result.Failure -> state.update { s -> s.copy(oidcRarUser = null, oidcRarError = result.value) }
                    is Result.Success -> state.update { s -> s.copy(oidcRarUser = result.value, oidcRarError = null) }
                }
            } catch (e: Exception) {
                state.update { s -> s.copy(oidcRarUser = null, oidcRarError = null) }
            }
        }
    }

    private fun toggleOidcRarUserInfo() {
        state.update { s ->
            s.copy(showRawOidcRarUserInfo = !s.showRawOidcRarUserInfo)
        }
    }

    // Auth Grant Operations
    fun authGrantUserInfo() {
        viewModelScope.launch {
            try {
                val user = oidcDeviceClient?.user()
                if (user == null) {
                    state.update { s -> s.copy(authGrantUser = null, authGrantError = null) }
                    return@launch
                }
                when (val result = user.userinfo(false)) {
                    is Result.Failure -> state.update { s -> s.copy(authGrantUser = null, authGrantError = result.value) }
                    is Result.Success -> state.update { s -> s.copy(authGrantUser = result.value, authGrantError = null) }
                }
            } catch (e: Exception) {
                state.update { s -> s.copy(authGrantUser = null, authGrantError = null) }
            }
        }
    }

    private fun toggleAuthGrantUserInfo() {
        state.update { s ->
            s.copy(showRawAuthGrantUserInfo = !s.showRawAuthGrantUserInfo)
        }
    }

    companion object {
        fun factory(): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return UserProfileViewModel() as T
            }
        }
    }
}
