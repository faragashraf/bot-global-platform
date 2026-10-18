# Nqrb iOS local prototype

This host app runs the shared Nqrb Kotlin Multiplatform Compose application on iOS.

## What is wired

- SwiftUI/UIKit app shell for iPhone and iPad.
- Xcode run script that builds and embeds the `Nqrb` Kotlin framework through Gradle.
- Shared Nqrb app state with iOS HTTP client, UserDefaults-backed preferences, local session vault, identity restore/profile/update-policy APIs, contacts, calling directory, call history, account deletion, chat REST gateway, and notification inbox.
- Native iOS share sheet, notification settings link, and external URL opening from the shared Compose UI.
- Debug API base URL defaults to `http://127.0.0.1:5062`; Release defaults to `https://api.botglobalservice.com`.

## Known native gates

The Android app still has platform integrations that need dedicated iOS adapters before production or physical-device acceptance:

- Google Sign-In for iOS.
- Keychain storage instead of the current local prototype vault.
- APNs registration and notification presentation.
- CallKit/WebRTC audio transport, realtime signaling, and route control.
- Microphone recording/playback for voice notes.
- Firebase presence.
- App icon artwork generated from the approved Nqrb master asset.
- Real iPhone VoiceOver, Dynamic Type, audio-route, call, push, and lifecycle checks.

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
