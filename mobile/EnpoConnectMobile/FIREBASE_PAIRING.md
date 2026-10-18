# ENPO Android Firebase pairing V1

## Runtime boundary

Android now wires `EnpoFirebasePairing` through the scanner, application bootstrap,
push registration and incoming notification gate. Legacy pairing, push registration
and unpair HTTP adapters remain in the compatibility source/test surface but are not
constructed by Android. The legacy encrypted Device vault is retained untouched for
future legacy profile compatibility. A Firebase association is never converted into
a Device credential.

The normative contract is Connect V2's
`docs/architecture/enpo-firebase-contract-v1.md` and
`firebase/enpo-connect/functions/src/index.ts`, read without modification.

- QR parsing requires the entire canonical `enc2p1` string, lowercase UUID, deployment
  environment and a canonical 32-byte unpadded base64url secret. No URL, project or
  endpoint is selected from a scan. Surrounding whitespace is rejected.
- Anonymous Firebase Auth supplies the installation principal. A separate random
  stable app/device UUID and installation UUID are saved atomically in no-backup
  storage. They persist across process restarts and updates; a reinstall/data clear
  establishes a new identity. Creating that identity signs out any restored Firebase
  principal before committing the new identity.
- Authentication is single-flight in `EnpoApplication`'s process scope. Cancelling an
  Activity/Compose waiter propagates cancellation without cancelling the pending
  sign-in or permitting a second sign-in. Re-entering callers await that same operation;
  completed failures permit a later retry. Caller cancellation never signs out.
- Claim uses `claimConnectPairingV1` in `europe-west1`, including the exact QR,
  stable device ID, installation ID, Android platform and bounded device/version data.
  It validates completion, echoed device ID, canonical association ID and numeric
  owner subject. Only one `unavailable` retry is allowed with the same payload and
  principal. Expiry, authentication and server rejection are not retried.
- Association storage uses its own Android Keystore AES-GCM key and atomic no-backup
  file, with the package name authenticated as additional data. Both write and
  decrypted readback must match before pairing succeeds. Unreadable state fails
  closed. Android 7-10 atomic `.bak` recovery is retained.
- Bootstrap validates persisted environment/project/app, local identity and current
  anonymous Firebase UID without signing in or calling a provider. Legacy credentials
  alone do not make this Android runtime paired.
- Push registration calls only `updateConnectPushTokenV1`. It validates and durably
  persists generation responses, serializes local operations and allows at most three
  CAS attempts per registration. Permission failures do not mint new principals.
- V1 has no association-revoke callable. Unpair reports unavailable, preserves local
  association/profile state and never calls the legacy revoke endpoint. It must not
  be described as successful server revocation. No invalidation or revocation API was
  invented for this migration.

## Build configuration and provisioning

Debug is the explicit TEST build: `com.enpo.connect.test`, project
`enpo-connect-ac95e`, sender `1050239113874`, app
`1:1050239113874:android:9c956c25b2ee6368ee644b`.

Only the ignored `androidApp/src/debug/google-services.json` is accepted. Verification
requires exactly one client matching that package/app/project. The old root config
cannot be used as a fallback. The parent has built the Test APK successfully
with its provisioned configuration. This correction preserves the ignored SDK config.
No cloud registration or secret change is part of this implementation.

Production/release builds fail closed because no separate Production project/app is
approved. A newly supplied release JSON alone does not enable Production. Debug is
a distinct Android package and does not upgrade the existing `com.enpo.connect` app.

Play Integrity App Check is installed before hosted Auth/callable use. There is no App
Check debug provider or debug token. The actual Functions source requires App Check for
hosted Test as well as Production. Test needs working anonymous Auth and approved Play
Integrity provisioning for the Test app/signing/install path. The parent's
read-only Firebase console check showed Auth at **Get started** and Functions requiring
Blaze; a callable GET returned HTTP 404. These observations do not establish successful
callable execution. No cloud configuration, deployment or billing changes were made.

### Debug-only local emulator opt-in

Hosted Test remains the Debug default. Local Auth and Functions emulators are selected
only when a Debug build explicitly supplies both settings:

```sh
cd /Users/ashraffarag/Repo/bot-global-platform/mobile
./gradlew :EnpoConnectMobile:androidApp:assembleDebug \
  -PenpoFirebaseEmulatorEnabled=true \
  -PenpoFirebaseEmulatorHost=127.0.0.1 \
  --console=plain --no-configuration-cache
```

The equivalent environment variables are `ENPO_FIREBASE_EMULATOR_ENABLED=true` and
`ENPO_FIREBASE_EMULATOR_HOST=127.0.0.1`. The host is bounded to 253 characters and DNS/
IPv4-style labels; schemes, paths, credentials, whitespace and ports are rejected. Auth
always uses port `9099`. Functions always uses region `europe-west1` and port `5001`.

The local runtime is a named secondary Firebase app, `enpo-connect-local-emulator`, with
project `demo-enpo-connect-test` and app id `demo-android-app`. It does not replace the
hosted default app and does not connect pairing to the Bot Global application server. The
Android SDK app uses isolated, non-cloud placeholder metadata with valid Firebase formatting
because the Functions client validates SDK metadata before contacting its local emulator.
Those placeholders are not accepted as the pairing trust identity and do not replace the
persisted `demo-enpo-connect-test` / `demo-android-app` logical identity.
The Functions emulator has App Check enforcement disabled, so local mode skips App Check;
it never installs an App Check debug provider or accepts a debug token. Release builds
compile `FIREBASE_EMULATOR_ENABLED=false` and a blank host, and runtime selection also
requires `BuildConfig.DEBUG`.

For a USB-connected physical device, reverse both fixed ports before starting the app:

```sh
adb reverse tcp:9099 tcp:9099
adb reverse tcp:5001 tcp:5001
```

Then use `127.0.0.1` as the bounded host. Start the Auth and Functions emulators under
the `demo-enpo-connect-test` project in the Connect Firebase workspace; this repository
does not start, deploy or mutate them. The app atomically persists the active Firebase
project/app identity in no-backup storage. Changing between hosted Test and local emulator
on the same installation fails closed before anonymous Auth or callable traffic. An
intentional mode change therefore requires clearing the Debug app's data or reinstalling
it; never repair the binding by editing files or a database. When upgrading an installation
created before the runtime-identity file existed, any existing Firebase installation identity
or association is treated as hosted Test state and cannot be claimed by the emulator.

Firebase dependency versions are product-local; shared/NQRB dependencies were not
edited. References: [Android SDK release notes](https://firebase.google.com/support/release-notes/android)
and [Play Integrity setup](https://firebase.google.com/docs/app-check/android/play-integrity-provider).

## Validation and handoff

The parent ran these actual provider-independent Gradle commands successfully on
the corrected source:

```sh
cd /Users/ashraffarag/Repo/bot-global-platform/mobile
./gradlew :EnpoConnectMobile:composeApp:desktopTest --console=plain --no-configuration-cache
```

```sh
cd /Users/ashraffarag/Repo/bot-global-platform/mobile
./gradlew :EnpoConnectMobile:androidApp:assembleDebug --console=plain --no-configuration-cache
```

`--no-configuration-cache` is required because existing verification tasks are
incompatible with configuration caching. Final local Gradle validation passed
**113 tests, 0 failed, 0 errors, 0 skipped**, including the runtime-identity migration
regression; `assembleDebug` passed. Six deterministic coroutine regressions cover authentication waiter
cancellation/re-entry, concurrent waiters, late completion, failure cleanup/retry and
propagated cancellation. Existing Kotlin/deprecation warnings remain outside this
change.

The parent installed `com.enpo.connect.test` **1.0.3 (build 5)** on a Samsung A21s;
startup had no crash. The user manually scanned an actual fresh Postal Test QR: the
app accepted its format, then displayed **service rejected request**. No association
file was saved and the server was not paired. That hosted Test attempt is startup/scan
evidence only; it does not establish hosted pairing, Play Integrity/App Check or cloud
push delivery.

The subsequent debug-only local-emulator E2E completed on the same Samsung A21s with
USB port reversal for Auth `9099` and Functions `5001`. The user scanned a fresh QR and
the app displayed **device paired successfully**. The Functions emulator completed both
`claimConnectPairingV1` and `updateConnectPushTokenV1`; callable verification reported
Auth and App Check as valid, the Firestore challenge was consumed, and the active
association retained the Firebase UID, stable device ID and installation ID. This accepts
the physical-device local pairing and push-token registration path. It does not establish
cloud FCM delivery or hosted Play Integrity/App Check. V1 unpair remains unavailable.

Independent Critiques of the pre-correction delta returned FAIL with one P1:
caller cancellation could release the pairing lock while SDK sign-in continued.
The application-owned authentication wrapper addresses that finding in source and
regression tests. Final independent V4 Critiques returned PASS for the exact 13-file
committed diff with zero P0/P1/P2 findings (evidence `80ff76fe-0c16-4eef-8a3f-762c959e16d2`,
reviewer session `01a14f72-2cbd-7f92-8f70-5d44bfdd20a0`). No production enablement follows from build,
startup, source validation or that review.

## Local integration checkpoint

The accepted mobile delta was integrated locally into `main` at
`92363141f5fba26ac441a7c7e7df6c221c9395de` through commits `e236d7b` and `9236314`.
The exact 13-path committed binary diff from its local base has SHA-256
`81ea2077af536607d7521e0da9534144b785f0e497a917c3cf91b5b08780022a`.
This checkpoint was not pushed or deployed and made no Firebase billing, provider,
backend, NQRB or shared-source change.

The physical-device local-emulator E2E checkpoint is complete. Hosted Test pairing still
needs working anonymous Auth, deployed callable Functions and approved Play Integrity/
App Check provisioning. Cloud FCM delivery also remains unproven. Source tests, desktop
tests, APK assembly and local emulator evidence do not substitute for those hosted-cloud
checks.
