# Nqrb iOS host

This host app runs the shared Nqrb Kotlin Multiplatform Compose application on iOS.

## What is wired

- SwiftUI/UIKit app shell for iPhone and iPad.
- Xcode run script that builds and embeds the `Nqrb` Kotlin framework through Gradle.
- Shared Nqrb app state with iOS HTTP client, UserDefaults-backed non-secret preferences, Nqrb-only Keychain session storage, identity restore/profile/update-policy APIs, contacts, calling directory, call history, account deletion, chat REST gateway, and notification inbox.
- Native Google Sign-In 9.0.0 through Swift Package Manager. The native result supplies only the Google ID token to the existing Nqrb identity endpoint; the Google SDK session is never treated as an authenticated Nqrb session.
- Foreground Nqrb voice calling with bounded continuity for an already Active, independently proved native owner, through the official .NET SignalR Swift client 1.0.0 and the WebRTC M155 binary package. The host reuses the shared call/session controller, server-provided ICE/TURN configuration, the existing Compose call UI, and refreshed Nqrb session authority. The default free build does not register for background incoming calls.
- Native microphone permission, `AVAudioSession` voice-chat routing, interruption handling, speaker/earpiece/headset selection, and background teardown whenever the existing Active call cannot prove retained ownership.
- Native iOS share sheet, notification settings link, and external URL opening from the shared Compose UI.
- Debug API base URL defaults to `http://127.0.0.1:5062`; Release defaults to `https://api.botglobalservice.com`.

## Known native gates

In the default build, only a call already fully Active when Home is pressed or the screen locks is eligible to continue. The bridge closes new admissions synchronously, then verifies the exact acknowledged call/audio owner, current media and socket generations, live Online credential epoch and native committed audio lease. Unknown or stale proof drains locally. A retained call uses the same peer, socket and activation; returning to the foreground reuses them. Idle, preparing, ringing, answering and reconnecting calls still shut down.

Remote call notifications remain unavailable and the Compose host continues to pass `notificationsEnabled = false`. A free Apple Personal Team cannot provision the production remote-notification/VoIP capabilities required for background incoming calls. In addition, the current backend mobile-device enrollment normalizer accepts Android registrations and the current FCM sender is Android-specific. This iOS unit declares only `UIBackgroundModes = [audio]` for ongoing call audio; it does not register APNs tokens, add APNs/VoIP entitlements, or mislabel an iPhone as Android.

### Opt-in incoming VoIP preparation

`NqrbVoip-Development` is a separate unsigned development scheme. Its
`VoipDevelopment` configuration uses `NqrbVoipEnabled.plist`, `audio` + `voip`
background modes and a development APNs entitlement. It has no Apple team,
profile or key. Default Debug/Release, bundle IDs, Google URL schemes and
ordinary notification settings remain unchanged. With the feature off there is
no PushKit registration, VoIP installation record, or VoIP registration request.

The opt-in delegate owns one lazy process graph before the view appears; Compose
attaches that same graph. A mandatory push is reported immediately with a generic
CallKit label. The original server expiry (normally 45 seconds) is preserved to
millisecond precision. The push alone cannot answer: exact registration readback,
authenticated `GetIncomingCall`, shared ownership and accepted CallKit presentation
must all agree before a presentation receipt. A pre-granted microphone permission
is required; there is no lock-screen permission prompt. Server answer acknowledgement
fulfills the action before media waits for CallKit audio activation. Only the OS
activates/deactivates the system audio session. Remote endings use the exact call
socket, not another VoIP push.

This is local preparation, not delivery or device acceptance. Activation requires
separate paid Apple membership/provisioning approval, the matching NQRB bundle/topic
and environment, approved provider credentials, deployment of the dedicated NQRB
registration/APNs services and reviewed database changes. Generic Android enrollment
and FCM are not reused. The server call registry is process-local: production routing
must preserve affinity to the process that owns the offer. Force-quit, before first
unlock, offline/device-off and Focus/DND states do not carry a delivery guarantee.
Protected storage unavailability fails closed without erasing credentials.

Unsigned SDK builds, host/JVM tests, actual Kotlin/Native tests and physical-device
proof are separate gates. A supplementary JVM run or stale framework typecheck is
not native integration proof. The development scheme's empty TestAction does not
claim a test run; the offline host runner and native Gradle suite are explicit checks.

While hidden, only exact-call voice maintenance and matching terminal/delivery events are admitted. New offers, answers, receipts, permissions, peers, joins, ordinary connections and credential refresh are closed. Interruption, transport/media loss, session expiry (including the existing one-minute margin), logout or credential/account change revoke retention and release the original peer/audio without background recovery. One cancellable expiry deadline is used; no polling is added. Chat remains hidden: unsubmitted recording is cancelled and playback stops. Diagnostic sampling still retires at the background edge. iOS termination or suspension is not a continuity guarantee.

Account teardown fences the account generation independently of scene visibility and reserves acquired audio even before peer creation. A completed logout followed by a successful Online sign-in through the iOS identity composition can resume ordinary calling in the same visible scene once the old call has drained. Each new Home edge invalidates the prior retained proof. An authenticated terminal carries one immutable, credential-free receipt for its exact call owner and event; local completion may survive revocation, but it never admits another payload from the revoked socket. A replacement signaling connection is retired separately from the original audio owner.

Native peer close keeps its completion receipt until the actual SDK close returns. The seven-second Kotlin wait bounds the caller only; a pending close blocks successor media and joins repeated cleanup requests. Successful historical cleanup records are bounded, while unresolved cleanup debt remains admission-blocking. Offline regressions include actual app logout/deletion and identity API Online transitions with synthetic HTTP, delayed terminal checks, repeated proof failures, replacement sockets, and an extracted production Swift close held past seven seconds at the SDK boundary.

Acceptance requires independent source review, the normal native integration/build checks, and owner testing on the signed iPhone build. For each call origin, first prove intelligible two-way foreground speech, then exchange unpredictable prompts both ways for at least 60 seconds under Home and separately under lock before unlocking. Verify the same uninterrupted call on return. Repeat remote hangup while hidden, mic release and a fresh foreground call; regress voice-note record/send/play both ways, recording cancellation and playback stop on Home/lock. Keep Device Hub, Mirroring and the debugger closed. Host tests cannot certify physical audio, signing, or background incoming wake.

Remaining production and physical-device gates:

- Paid Apple Developer enrollment, independently accepted local VoIP source/build evidence, and separately approved provisioning and deployment of the NQRB registration and APNs services.
- Physical-device acceptance of native microphone recording/playback for voice notes.
- Firebase presence.
- App icon artwork generated from the approved Nqrb master asset.
- Real iPhone 12 end-to-end validation for Bero, including outgoing/incoming foreground calls, mute, speaker/earpiece/headset routes, proved Active continuity on Home/lock, other-state background teardown, interruption, reconnect, logout, and account switching. Source/build completion is not physical-device acceptance.

## Local validation

Install full Xcode, then select it:

```sh
sudo xcode-select -s /Applications/Xcode.app/Contents/Developer
```

If Xcode is installed only for this user, the validation script also detects:

```text
~/Applications/Xcode.app/Contents/Developer
~/Applications/Xcode-27.0.app/Contents/Developer
```

The command-line installer path is:

```sh
brew install homebrew/core/xcodes
xcodes install 27.0 --directory ~/Applications --experimental-unxip --no-superuser --empty-trash
```

`xcodes install` requires Apple Developer/App Store authentication. Do not place Apple ID passwords, sessions, or other credentials in this repository.

Build from the repository root:

```sh
cd mobile/NqrbMobile/iosApp
./scripts/validate-local.sh
```

Open `NqrbIOS.xcodeproj` in Xcode to run on a simulator. For a physical iPhone, set your Apple development team on the `NqrbIOS` target and keep the bundle identifier unique for local signing.

## Local Google OAuth configuration

The tracked project deliberately contains no iOS OAuth client identifier and no production Google configuration. Debug keeps the existing public Nqrb server client identifier, while Release remains unconfigured. Supply Nqrb-only values as local Xcode build settings or command-line overrides:

```sh
cd mobile/NqrbMobile/iosApp
DEVELOPER_DIR=/Applications/Xcode-27.0.0.app/Contents/Developer \
  xcodebuild \
  -project NqrbIOS.xcodeproj \
  -scheme NqrbIOS \
  -configuration Debug \
  -destination 'generic/platform=iOS Simulator' \
  NQRB_GOOGLE_IOS_CLIENT_ID='your-nqrb-ios-client.apps.googleusercontent.com' \
  NQRB_GOOGLE_REVERSED_CLIENT_ID='com.googleusercontent.apps.your-nqrb-ios-client' \
  CODE_SIGNING_ALLOWED=NO \
  build
```

The host validates the iOS client ID, server client ID, and exact reversed URL scheme before opening Google Sign-In. Missing, blank, unexpanded, or mismatched values return a configuration error without invoking the SDK. Do not add an OAuth client secret: installed iOS applications do not embed one.

The previous prototype value at `nqrb_session.mobile_session` is deleted from `UserDefaults` and is not migrated. Users with that prototype session must sign in again. Session tokens are stored as a generic-password Keychain item using `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`, without a shared access group or plaintext fallback.

## iOS chat and calling reliability

The Swift host now supplies Nqrb-only durable chat/voice storage, AAC recording and
playback, and `/hubs/chat` hints/presence. The shared `ChatController` and
`KtorChatGateway` continue to own transfers, idempotency, outbox ordering, cursors
and receipts. Realtime message hints trigger REST sync; they do not insert messages.
The native calling event registry includes `CallAnswered`, which must be typed even
when delivery state is consumed through `CallDeliveryChanged`.

Chat files live under Application Support/NqrbChat, excluded from backup. Account
and conversation paths are hashes; filenames are opaque keys. iOS file protection,
atomic publication, length/hash checks and native AAC decoding guard stored media.
Recording and playback share audio ownership with calling. Calls preempt voice
media; account/background changes stop it; stale owners cannot deactivate call audio.
Temporary scene inactivity during permission prompts does not stop recording.

Calling connection recovery is bounded to the current account/foreground epoch and
does not replay outgoing call requests. Diagnostics contain only fixed phases
(`connect/start/receipt/ice/join/audio/end`), allowlisted error domains and numeric
codes. They contain no SDP, ICE payloads, recipients, tokens or provider text.

Offline supplemental validation from this worktree:

```sh
cd /Users/ashraffarag/Repo/bot-global-platform-nqrb-ios
sh mobile/NqrbMobile/iosApp/HostTests/run-host-tests.sh
python3 mobile/NqrbMobile/iosApp/HostTests/run-kotlin-tests.py
```

The Swift harness compiles unchanged parser files from the existing pinned SignalR
1.0.0 checkout; set `NQRB_SIGNALR_SOURCE` if its location differs. It reproduces the
missing-handler failure, then parses a coalesced answered/delivery/completion batch
using the production registry. Disk failure tests use an explicit fixture decoder;
a separate test requires the actual AVFoundation decoder and fails on any decoder
error. It exercises finalized draft, inspection, protected publication and verified
local-file reads; its PASS must be obtained on the parent host before acceptance.
The Kotlin harness compiles iOS adapters and synthetic shared calling/voice/chat tests
against the existing shared JVM artifact using cached compiler/dependencies only.
It does not replace native Gradle tests, framework generation, signing, or a device build.

Required parent validation remains: regenerate the Kotlin framework; run iOS auth,
vault, calling and chat tests plus shared regressions through Gradle; signed Xcode
build/install preserving app data; then own-device calls in both directions and voice
send/download/playback/cancel/retry in both directions. Recorder timing, automatic
stop and AVFoundation delegate/interruption behavior require device verification.
Local parser/lease/disk tests and Swift typechecking do not prove a working call.

`installationId` deliberately remains null: iOS enrollment is not currently accepted
by the backend. Verified download and local playback can work, but no durable-download
receipt is sent with a fabricated installation identity. The existing Personal Team
does not provide remote push/VoIP capability. Default new call admission remains foreground-only;
the separate opt-in incoming-call path requires the Apple/backend prerequisites above.

The correction keeps draft inspection typed across the native boundary: missing or
corrupt bytes fail permanently, while protected/unreadable storage remains retryable
with the same outbox client ID. Failed-draft removal uses only the scoped opaque
locator; reads and promotion still require the digest. Native decoding reads only
the remaining PCM frames and requires positive progress and exact completion.

Media account ownership is separate from realtime credential epochs. A same-account
token renewal or temporary null chat binding does not invalidate native recording;
authoritative logout, account switch, background and calling preemption still stop
media. The existing common `NqrbAppState.applyChatAvailability` separately calls
`stopChatPlayback()` on every availability rebind. Continuous playback across token
renewal therefore remains a common-state limitation outside this iOS-only scope.
