/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.samples.pingsampleapp.journey.callback

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.pingidentity.restore.credential.journey.RestoreCredentialAuthenticationCallback

/**
 * Sample composable for [RestoreCredentialAuthenticationCallback].
 *
 * Authentication starts once per callback instance (the effect is keyed to the callback, so
 * recomposition does not re-run it). On success the node is submitted automatically. On failure
 * the SDK has already recorded the error outcome on the callback, so a generic message is shown
 * and the user decides when to submit it. Credential data and the callback outcome are never
 * displayed or logged.
 */
@Composable
fun RestoreCredentialAuthentication(
    callback: RestoreCredentialAuthenticationCallback,
    onNext: () -> Unit
) {
    val currentOnCompleted by rememberUpdatedState(onNext)
    var failed by remember(callback) {
        mutableStateOf(false)
    }

    LaunchedEffect(callback) {
        callback.authenticate().onSuccess {
            currentOnCompleted()
        }.onFailure {
            // Log the exception type only; messages may carry credential data.
            Log.e(
                "RestoreCredentialAuth",
                "Failed to authenticate with restore credential: ${it::class.simpleName}"
            )
            failed = true
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .wrapContentSize(Alignment.Center)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (failed) {
                Text(
                    text = "Restore credential authentication failed.",
                    color = MaterialTheme.colorScheme.error
                )
                Spacer(modifier = Modifier.height(8.dp))
                Button(onClick = { currentOnCompleted() }) {
                    Text("Continue")
                }
            } else {
                CircularProgressIndicator()
            }
        }
    }
}
