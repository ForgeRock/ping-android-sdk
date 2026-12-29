# Restore Credential

The Restore Credential library integrates Android's
[Restore Credentials](https://developer.android.com/identity/sign-in/restore-credentials) (AndroidX Credential
Manager) with Ping Journey. After a user signs in, a restore key is stored on the device and in Google's
end-to-end encrypted backup. When the app is restored on a new device, the key can be used to sign the user
in silently, without the user typing credentials.

The module provides two Journey callbacks that are the entry points for the feature, and a workflow module
that removes the restore key when the session ends.

## Installation

Add the dependency in your app's `build.gradle.kts`:

```kotlin
implementation("com.pingidentity.sdks:restore-credential:<version>")
```
The callbacks are registered automatically with the Journey callback registry at application startup.

## How it works

The Journey server returns one of two dedicated callbacks:

| Callback                                  | Purpose                                                    |
|-------------------------------------------|------------------------------------------------------------|
| `RestoreCredentialRegistrationCallback`   | Creates a restore key for the signed-in user.              |
| `RestoreCredentialAuthenticationCallback` | Signs the user in with the restore key stored on the device. |

Each callback performs the Credential Manager operation, formats the WebAuthn result, and writes it to the
node's `webAuthnOutcome` value. Your app then submits the node with `next()`. If the operation fails, the
error is recorded as the `webAuthnOutcome` so the server can decide how to continue; the `Result` returned by
the callback lets the app react as well.

### Creating a restore key

```kotlin
val callback = node.callbacks
    .filterIsInstance<RestoreCredentialRegistrationCallback>()
    .single()

callback.createRestoreKey(deviceName = Build.MODEL)
    .onSuccess { node.next() }
    .onFailure { error ->
        // The error outcome is already recorded on the callback.
        // Log the exception type only; messages may carry credential data.
        node.next()
    }
```

`deviceName` is a label for the device that is sent to the server together with the attestation. It is
optional and defaults to `"RestoreCredential"`.

Cloud backup is requested first. If end-to-end encryption is unavailable on the device, the creation is
retried once with cloud backup disabled, so the key is stored locally only.

### Signing in with a restore key

```kotlin
val callback = node.callbacks
    .filterIsInstance<RestoreCredentialAuthenticationCallback>()
    .single()

callback.authenticate()
    .onSuccess { node.next() }
    .onFailure { error ->
        // The error outcome is already recorded on the callback; submit it so the server can
        // fall back to another authentication method.
        node.next()
    }
```

Both functions are `suspend` functions: call them from a coroutine (for example a `LaunchedEffect` or
`rememberCoroutineScope()` in Compose). Restore Credentials run silently and show no Credential Manager UI, so
they do not need an `Activity`; the SDK uses the application context. Coroutine cancellation is
propagated and never submits an outcome.

See the `RestoreCredentialRegistration` and `RestoreCredentialAuthentication` composables in the sample app
(`samples/pingsampleapp`) for complete examples.

### Customizing the Credential Manager request

Both callbacks accept an optional block to adjust the AndroidX request before it is sent:

```kotlin
callback.createRestoreKey(deviceName = Build.MODEL) {
    onCreateRestoreCredentialRequest { request ->
        // Return the (possibly modified) CreateRestoreCredentialRequest.
        request
    }
}

callback.authenticate {
    onGetRestoreCredentialOption { option ->
        // Return the (possibly modified) GetRestoreCredentialOption.
        option
    }
}
```

`onCreateRestoreCredentialRequest` is applied to every creation attempt, including the local-only retry.

## Clearing the restore key

A restore key must not outlive the user's session. Register `RestoreCredentialModule` with your Journey so
the key is cleared automatically:

```kotlin
val journey = Journey {
    serverUrl = "https://openam.example.com/am"
    realm = "alpha"
    module(RestoreCredentialModule) {
        clearOnUnauthorized = false // default; see below
    }
}
```

The module clears the restore key:

- **On sign-off.** `journey.signOff()` always clears the key before the sign-off request is sent. This does
  not depend on `clearOnUnauthorized`.
- **On HTTP 401 (opt-in).** When `clearOnUnauthorized` is `true`, any 401 response observed on
  orchestrated traffic clears the key. This includes a 401 returned for a failed login, such as a wrong
  password or a rejected restore assertion, not only an expired session. It is `false` by default so a
  mistyped password does not remove the restore key; enable it only if 401s on your traffic reliably mean
  the session has ended.

Clearing is best effort: a failure is logged without sensitive data and never blocks or replaces the result of
the sign-off or of the response being processed. Only traffic that flows through the Journey is observed;
requests made by other HTTP clients in your app are not.

### Manual clearing

If your app invalidates the server-side session by other means, clear the restore key yourself:

```kotlin
val result: Result<Unit> = RestoreCredentialClient().clear()
```

`clear()` is a `suspend` function that removes only the restore credential state from the device and cloud
backup. It returns the failure in the `Result` and propagates coroutine cancellation.

### What your sign-out should also do

Android's [restore key guidance](https://developer.android.com/identity/sign-in/restore-credentials-implementation#delete-restore)
recommends clearing more than the restore key when the user signs out or the session is invalidated. This
module only deletes the restore key, because that is the only credential state it creates. Your app's
sign-out flow remains responsible for the rest:

- **Local marker.** If your app records that a restore key was created (for example a
  `has_synced_restore_credential` flag), delete it. This module stores no such flag.
- **Server-side credential.** Deactivate the restore credential's `credId` on your server, so a stale cloud
  backup of the key can no longer authenticate.

## Server-side responsibilities

This module handles the Android Credential Manager operations and the formatting of their results only.
Server-side WebAuthn registration, assertion verification, and the lifecycle of the registered credentials
remain the host's responsibility, for example in your Journey tree configuration.

The callbacks run silently, without Credential Manager UI, and do not require an `Activity`. They are not a
`BackupAgent` implementation and do not back up or restore any other app data.
