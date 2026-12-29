## [Unreleased]

#### Added
- Added the `restore-credential` module, which supports Android Restore Credentials in Journey flows. It adds the `RestoreCredentialRegistrationCallback` and `RestoreCredentialAuthenticationCallback` callbacks and `RestoreCredentialModule`, which clears the restore key on sign-off and, when `clearOnUnauthorized` is enabled, on HTTP 401 [SDKS-5456]

#### Changed
- Changed DaVinci collector regex validation to unanchored (partial) matching, aligning Android with PingOne Forms, iOS, and JavaScript. **Upgrade note:** validation is loosened: values rejected by earlier versions under unanchored patterns now pass, and a validation object without a `regex` key now passes any value where it previously rejected every non-empty value [SDKS-5602]
- Changed the Journey JSON configuration to make the `oidc` block optional, aligning Android with iOS. **Upgrade note:** a JSON config without `oidc` now creates a Journey without the OIDC module (token management and OIDC sign-off unavailable) where it previously failed construction [SDKS-5588]

#### Fixed
- Fixed Journey device approval sending SSO tokens to an untrusted `verificationUriComplete` [SDKS-5639]


## [2.3.0]

#### Added
- Added conditional UI (autofill with passkeys) support to FIDO authentication on Android 15+ [SDKS-4574]
- Added RFC 9396 Rich Authorization Requests (RAR) support [SDKS-5424] [SDKS-5426]

#### Fixed
- Fixed OIDC web and browser flows to validate the OAuth 2.0 `state` parameter, generate PKCE verifiers with a cryptographically secure random source, read authorization callbacks from the query string or fragment, and surface server OAuth errors in the exception. **Upgrade note:** invalid or missing `state` now fails authorization with `AuthorizeException` instead of `IllegalStateException` [SDKS-5479]
- Fixed `PushNotification.expired` to use the server send time (`sentAt`) instead of the local creation time, falling back to creation time when `sentAt` is invalid [SDKS-5490]
- Fixed `PhoneNumberCollector.extensionLabel` being reset to an empty string on DaVinci form prefill [SDKS-5073]
- Fixed commons-codec security vulnerability (CVE-2026-119078) by forcing a secure version on the lint classpath [SDKS-5578]
- Fixed Bouncy Castle security vulnerability (CVE-2026-103605) by upgrading the Bouncy Castle libraries to 1.87 [SDKS-5603]
- Fixed `ErrorNode.details()` throwing `MissingFieldException` when the error payload lacks expected fields [SDKS-5536]

#### Changed
- Standardized Recognize error reporting across SDKs using shared error codes and names. Upgrade note: RecognizeException and Journey error values now use shared codes instead of native Keyless codes, and the exception constructor has changed. [P1RECMOB-3848]
- Upgraded the Ping Signals dependency used by the `protect` module to 5.4.1 and raised `compileSdk` to 37

## [2.2.0]

#### Added
- Added device public signing key submission during Recognize enrollment [P1RECMOB-3808]
- Added AM/AIC transactional backchannel authentication support to the Journey module [SDKS-5157]
- Added new `pingonemfa` module for PingOne MFA integration [P14C-86660]
- Added DaVinci `MOBILE_PAIRING` collector support for pairing PingOne MFA accounts directly within a DaVinci flow [P14C-82522]
- Added new `recognize` module for biometric face recognition (enrollment/authentication), with Journey and DaVinci integration [P1RECMOB-3476]
- Added `MetadataCollector` for DaVinci flows to support exchanging custom SDK metadata [SDKS-5168]
- Added `ImageCollector` for DaVinci forms to display images [SDKS-5169]
- Added an optional HTTP status code to `ErrorNode` [SDKS-5202]

#### Fixed
- Fixed the browser redirect URI scheme manifest placeholder to apply only to debug builds, allowing release consumers to provide their own value [SDKS-5296]
- Fixed Journey `submitButtonText`/`pageFooter` to resolve against the device's ordered preferred-locale list [SDKS-5310]
- Fixed OIDC `refresh()` to no longer delete the cached token from storage or revoke a non-expired access token before refreshing [SDKS-5414]
- Fixed OAuth 2.0 Device Authorization Grant polling to retry on transient network/transport failures instead of terminating the flow [SDKS-5124]
- Fixed `AbstractValidatedCallback` throwing when AM returns an empty `policies` array instead of an object [SDKS-5260]
- Fixed `QRCodeCollector.id()` to return a stable key from the collector configuration instead of a random value [SDKS-5293]
- Fixed FIDO2 collectors to report WebAuthn/credential errors as actionable events instead of generic submit failures [SDKS-4477]
- Fixed FIDO2 authentication to support per-request API selection via `useFido2ApiClient` [SDKS-5411]
- Fixed Jackson dependency versions to address security vulnerabilities (CVE-2026-54512, CVE-2026-54513, CVE-2026-54514, CVE-2026-54515) [SDKS-5199]
- Fixed missing blank-secret validation on `OathCredential` and `OathType` serialized as lowercase [SDKS-5075]

## [2.1.0]

#### Added
- Added OAuth 2.0 Device Authorization Grant (RFC 8628) support [SDKS-4784]
- Added Pushed Authorization Request (PAR) support for OIDC [SDKS-4231]
- Added standardized JSON configuration support [SDKS-5065] 
- Added `PollingCollector` for DaVinci flows [SDKS-4681]
- Added `QrCodeCollector` for DaVinci flows [SDKS-4679]
- Added `BooleanCollector` to support Checkbox and Switch input types in DaVinci forms [SDKS-4919]
- Added `ReadOnlyTextCollector` for DaVinci forms to support Terms of Service and agreement displays [SDKS-4927]
- Added support for links in Translatable Rich Text (Forms) [SDKS-4246]
- Added support for phone number extensions in `PhoneNumberCollector` [SDKS-4669]
- Support for Android 17 (the SDK has been verified to build and run correctly on Android 17) [SDKS-5191]

#### Fixed
- Fixed OATH and Push URI parsers to propagate typed `InvalidUriException` for structural URI parse errors [SDKS-5074]
- Fixed Ktor CIO engine dropping repeated `Set-Cookie` headers with mixed casing (KTOR-8614 workaround) [SDKS-4742]
- Fixed Push Number Challenge not surfacing a distinct failure for wrong-number responses [SDKS-5116]
- Fixed `PasswordCollector` not handling nested Password policies [SDKS-4694]

## [2.0.1]

#### Fixed
- Upgraded `bcpkix-jdk18on` from `1.81` to `1.84` to address a security vulnerability (CVE-2026-5588). [SDKS-5037]

## [2.0.0]
#### Added
- Added new `network` module [SDKS-4505]
- Added new `journey` module [SDKS-3917]
- Added new `mfa-commons` module [SDKS-4106]
- Added new `mfa-oath` module [SDKS-4021]
- Added new `mfa-push` module [SDKS-4023]
- Added new `auth-migration` module [SDKS-4716]
- Added new `fido` module [SDKS-4134]
- Added new `device-binding`, `device-binding-ui` and `device-binding-migration` modules [SDKS-4115]
- Added new `device-id` module [SDKS-4120]
- Added new `device-client` module [SDKS-4190]
- Added new `device-profile` module [SDKS-4300]
- Added new `device-root` module [SDKS-4365]
- Added new `recaptcha-enterprise` module [SDKS-4422]

## [1.3.0]
#### Added
- Added new `protect` module [SDKS-4069]
- Added new `oidc` login module with integrated browser support [SDKS-4150]
- Added support for Android 16 and updated `compileSdk` to version 36 and `minSdk` to 29 [SDKS-4278]
- Added Auth Tab support to the `BrowserLauncher` component [SDKS-3932]

#### Fixed
- Enhanced form handling in the DaVinci SDK to automatically reset form values after submission [SDKS-4511]
- Improved SDK storage configuration to simplify overrides [SDKS-4109]
- Enhanced Storage module with cache strategy support [SDKS-4112]
- Refactored logger initialization for session and cookie configurations [SDKS-4358]
- Updated `PhoneNumberCollector` to support new JSON format [SDKS-4198]
- Upgraded datastore library to version 1.1.7 [SDKS-4207]

## [1.2.0]
#### Added
- Support for native social login with Google and Facebook [SDKS-3449]
- Support for PingOne Forms MFA OTP components `DEVICE_REGISTRATION`, `DEVICE_AUTHENTICATION`, and `PHONE_NUMBER` [SDKS-3562]
- Support for accessing the previous `ContinueNode` node from `ErrorNode` [SDKS-3890]
- Support for accessing the `key` attribute of `LabelCollector` [SDKS-3957]
- Support for using StrongBox during key generation [SDKS-4098]

## [1.1.0]
#### Added
- Support for PingOne Forms field types `LABEL`, `CHECKBOX`, `DROPDOWN`, `COMBOBOX`, `RADIO`, `PASSWORD`, `PASSWORD_VERIFY`, `FLOWLINK` [SDKS-3649]
- Support for validation of PingOne Forms fields [SDKS-3649]
- Handling default values for PingOne Forms fields [SDKS-3649]
- Interface for access of ErrorNode with validation error [SDKS-3649]
- Support for Social Login with Browser Redirect [SDKS-3662]
- Support for `Accept-Language` header [SDKS-3622]
- New `browser` module [SDKS-3662]
- New `external-idp` module [SDKS-3662]
- Dynamic Environment Switching in Test Sample App [SDKS-3642]

#### Fixed
- A side effect on the Global Logger when configuring the DaVinci Logger [SDKS-3616]

## [1.0.0]
- General Availability release of the Ping SDK for Android

#### Added
- Initial release of the DaVinci module [SDKS-3186]