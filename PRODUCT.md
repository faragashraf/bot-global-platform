# Product

<!-- impeccable:product-schema 1 -->

## Platform

adaptive

## Users

Nqrb serves Arabic- and English-speaking mobile users who need a private contact, calling, and chat experience on personal phones. The current proven runtime is Android; this capability adds a local-testable iOS target for the same mobile product.

## Product Purpose

Nqrb lets registered users sign in, manage trusted contacts, place and receive calls, exchange chats and local voice notes, view notifications and history, manage profile/settings, and respect server-owned update policy.

## Operating Context

The shared mobile code lives under `mobile/NqrbMobile/composeApp` and targets Android, iOS device, iOS simulator, and desktop tests. Android has the full native host and production integrations. iOS must run the shared Compose application in a SwiftUI/UIKit shell and preserve Arabic RTL, English LTR, Dark Mode, Dynamic Type expectations, safe areas, and local simulator/device validation.

## Capabilities and Constraints

Confirmed capabilities from the existing Android/shared implementation include identity restoration, account profile/deletion, contacts and invitations, calling directory and call activity, chat text/voice state, ringtone settings, notification inbox, app appearance, localization, and update policy. The iOS local prototype uses the shared business/UI layer and wires network-backed Nqrb APIs where platform-independent adapters already exist. Native iOS Google Sign-In, APNs push registration, CallKit/WebRTC audio transport, realtime Firebase presence, microphone recording/playback adapters, and real iPhone acceptance remain explicit follow-up gates because they need Apple/Firebase credentials, Xcode, and device validation.

## Brand Commitments

Preserve the product name `Nqrb` / `نقرب`, Arabic-first localization, bilingual UX, private-contact framing, and the existing application scope `nqrb`.

## Evidence on Hand

Repository evidence includes `mobile/NqrbMobile/androidApp`, `mobile/NqrbMobile/composeApp`, `docs/architecture/12-application-scoped-chat-and-local-voice.md`, Google Play screenshots and listing assets under `mobile/NqrbMobile/store-assets/google-play`, and Android release/version policy defaults in `mobile/NqrbMobile/androidApp/build.gradle.kts`.

## Product Principles

- Preserve feature parity by sharing engines/state first, then adding native adapters only where the platform demands them.
- Keep application/provider boundaries strict: Nqrb integrations must not fall back to another product's provider or credentials.
- Treat local simulator readiness, physical-device behavior, store release readiness, and production acceptance as separate gates.
- Make Arabic RTL and English LTR first-class rather than post-build fixes.
- Prefer native iOS affordances in the host while preserving the existing shared Compose experience until a dedicated native surface is intentionally designed.

## Accessibility & Inclusion

The iOS shell must preserve safe areas, Dynamic Type compatibility where the shared UI allows it, Dark Mode, VoiceOver-readable controls, and touch targets suitable for iPhone. Actual VoiceOver, large-font, audio route, and physical iPhone checks require a later connected-device pass.
