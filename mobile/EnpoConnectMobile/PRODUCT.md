# Product

<!-- impeccable:product-schema 1 -->

## Platform

adaptive

## Users

- Egypt Post employees who pair one trusted phone with their Connect account and need to receive official organizational notifications clearly and safely.
- Support and test users who need pairing, notification, permission, and device-state failures to be understandable without exposing Firebase or server implementation details.

## Product Purpose

ENPO Connect is the trusted mobile companion for Connect. The phone pairs once through a short-lived QR challenge, stores its device credential securely, and then receives official notifications through Firebase. Success means an employee can immediately understand whether the phone is paired, recognize an authentic organizational message, and recover safely from network, permission, or pairing problems.

## Positioning

ENPO Connect is not a general employee portal or a mobile copy of Connect V2. It is a focused official inbox and device-trust companion: pairing establishes the device relationship, and Firebase delivers notifications from the organization to that paired device.

## Operating Context

- Arabic is the default and first-class experience; English is fully supported.
- The current release and physical-device acceptance path is Android and Google Play. Shared Compose Multiplatform UI must remain compatible with the existing iOS target.
- The app supports Light, Dark, and System appearance preferences.
- The app does not provide phone-to-phone communication.
- After pairing, the app does not connect directly to the Connect application server. The server communicates with Firebase and Firebase delivers to the mobile app.
- Pairing is the exceptional outbound flow: the app submits the scanned pairing challenge through the approved Firebase callable path and persists the resulting device credential locally.

## Capabilities and Constraints

- Preserve the existing pairing state machine, Firebase trust boundaries, notification contract, local read state, settings, language, appearance, and controlled unpair behavior.
- Production remains disabled until separately approved. Debug emulator support remains impossible in Release.
- Notification content, priority, timestamp, and read state must come from real application state. Mock device names, Android versions, timestamps, issuers, and counts must not be presented as runtime facts.
- Notifications are informational only. They must never contain internal transaction, document, employee, customer, credential, or operational details, and the mobile app must discard every internal destination and external action URL included in a push payload.
- An in-app notification preference is distinct from the Android operating-system notification permission.
- The Android scanner remains a native scanner activity. Any scanner frame shown before launch is explanatory artwork, never a fake live camera preview.
- No SMS or phone-number authentication is part of this product.

## Brand Commitments

- Product name: ENPO Connect.
- Egypt Post is the institutional trust authority; Connect is the supporting digital-platform brand.
- Preserve the supplied official Egypt Post and Connect artwork.
- Approved visual direction: a calm, modern, accessible government-service interface using Egypt Post green, Connect navy, and restrained amber for attention.
- The co-brand lockup keeps Connect physically on the left and Egypt Post physically on the right in both RTL and LTR layouts.
- Primary paired navigation is Home, Notifications, and Settings; visual order follows the reading direction while the conceptual order remains stable.

## Evidence on Hand

- Existing Compose Multiplatform application under `composeApp/src/commonMain/kotlin/com/enpo/connect/app`.
- Existing brand artwork under `composeApp/src/commonMain/composeResources/drawable`.
- User-approved concept boards generated in this task for pairing, home/inbox/detail, and security/settings.
- A connected Samsung A21s is available for Android runtime verification.
- There are no approved performance benchmarks, public claims, employee testimonials, or production-delivery claims. Future work must not invent them.

## Product Principles

1. Official messages lead; secondary platform information stays quiet.
2. Trust is explicit through issuer, state, language, and action—not color alone.
3. Pairing is short, understandable, recoverable, and never hides a security consequence.
4. Arabic and accessibility are design inputs, not final QA fixes.
5. Shared tokens and components preserve quality across every screen and future capability.
6. Notifications announce safely; detailed internal work remains exclusively in approved organizational systems and channels.

## Accessibility & Inclusion

Support TalkBack, meaningful traversal order, headings and live-region announcements, non-color state cues, 48 dp Android and 44 pt iOS touch targets, readable contrast, system font scaling, reduced motion, RTL/LTR directionality, safe areas, and mixed Arabic/Latin content without clipping or reordering.
