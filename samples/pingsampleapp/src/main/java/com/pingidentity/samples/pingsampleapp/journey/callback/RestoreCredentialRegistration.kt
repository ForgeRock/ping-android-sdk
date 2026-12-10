/*
 * Copyright (c) 2026 Ping Identity Corporation. All rights reserved.
 *
 * This software may be modified and distributed under the terms
 * of the MIT license. See the LICENSE file for details.
 */

package com.pingidentity.samples.pingsampleapp.journey.callback

import android.os.Build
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.pingidentity.restore.credential.journey.RestoreCredentialRegistrationCallback
import kotlinx.coroutines.launch

/**
 * Sample composable for [RestoreCredentialRegistrationCallback].
 *
 * On success the node is submitted automatically. On failure the SDK has already recorded the
 * error outcome on the callback, so a generic message is shown and the user decides when to
 * submit it. Credential data and the callback outcome are never displayed or logged.
 */
@Composable
fun RestoreCredentialRegistration(
    callback: RestoreCredentialRegistrationCallback,
    onNext: () -> Unit
) {
    val coroutineScope = rememberCoroutineScope()
    val currentOnCompleted by rememberUpdatedState(onNext)
    var deviceName by remember {
        mutableStateOf(Build.MODEL)
    }
    var showProgress by remember {
        mutableStateOf(false)
    }
    var failed by remember {
        mutableStateOf(false)
    }
    Box(
        modifier = Modifier
            .padding(4.dp)
            .fillMaxSize()
            .wrapContentSize(Alignment.TopStart)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (showProgress) {
                CircularProgressIndicator()
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
        ) {
            OutlinedTextField(
                modifier = Modifier,
                value = deviceName,
                enabled = !showProgress && !failed,
                onValueChange = { value ->
                    deviceName = value
                },
                label = { Text("Device Name") },
            )
            Spacer(modifier = Modifier.height(8.dp))
            if (failed) {
                Text(
                    text = "Restore credential registration failed.",
                    color = MaterialTheme.colorScheme.error
                )
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    modifier = Modifier.align(Alignment.End),
                    onClick = { currentOnCompleted() }
                ) {
                    Text("Continue")
                }
            } else {
                Button(
                    modifier = Modifier.align(Alignment.End),
                    enabled = !showProgress,
                    onClick = {
                        showProgress = true
                        coroutineScope.launch {
                            callback.createRestoreKey(deviceName).onSuccess {
                                currentOnCompleted()
                            }.onFailure {
                                // Log the exception type only; messages may carry credential data.
                                Log.e(
                                    "RestoreCredentialRegistration",
                                    "Failed to create restore credential: ${it::class.simpleName}"
                                )
                                showProgress = false
                                failed = true
                            }
                        }
                    }) {
                    Text("Continue")
                }
            }
        }
    }
}
