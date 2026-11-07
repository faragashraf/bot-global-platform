---
name: NQRB Mobile - Masar
description: Native iOS and Android presentation only; excludes ENPO and other platform products.
colors:
  light-background: "#F8F9FF"
  light-background-glow: "#EBEFFF"
  light-surface: "#FFFFFF"
  light-elevated-surface: "#F0F3FF"
  light-text-primary: "#19233E"
  light-text-secondary: "#5E687D"
  light-disabled-content: "#8C95A6"
  light-border: "#E1E5EF"
  light-control-outline: "#73809A"
  light-accent: "#234CD4"
  light-accent-soft: "#EBEFFF"
  light-compact-call-surface: "#DDE6FF"
  light-positive: "#0F8B7C"
  light-presence-online: "#137333"
  light-destructive: "#B23B48"
  light-call-action-surface: "#234CD4"
  dark-background: "#101625"
  dark-background-glow: "#1E294D"
  dark-surface: "#182033"
  dark-elevated-surface: "#222D46"
  dark-text-primary: "#F3F6FF"
  dark-text-secondary: "#C6D0E7"
  dark-disabled-content: "#717B92"
  dark-border: "#35405D"
  dark-control-outline: "#7582A3"
  dark-accent: "#AFC0FF"
  dark-accent-soft: "#2A355E"
  dark-compact-call-surface: "#26345E"
  dark-positive: "#62D6C8"
  dark-presence-online: "#75E39A"
  dark-destructive: "#FFA9AE"
  dark-call-action-surface: "#AFC0FF"
  dark-call-action-content: "#101625"
  white: "#FFFFFF"
typography:
  display:
    fontFamily: "sans-serif"
    fontSize: "34sp"
    fontWeight: 700
    lineHeight: "42sp"
  headline:
    fontFamily: "sans-serif"
    fontSize: "24sp"
    fontWeight: 600
    lineHeight: "31sp"
  title:
    fontFamily: "sans-serif"
    fontSize: "17sp"
    fontWeight: 600
    lineHeight: "24sp"
  body:
    fontFamily: "sans-serif"
    fontSize: "16sp"
    fontWeight: 400
    lineHeight: "25sp"
  body-small:
    fontFamily: "sans-serif"
    fontSize: "14sp"
    fontWeight: 400
    lineHeight: "21sp"
  label:
    fontFamily: "sans-serif"
    fontSize: "12sp"
    fontWeight: 600
    lineHeight: "16sp"
rounded:
  message-tail: "4dp"
  brand: "8dp"
  compact: "10dp"
  panel: "14dp"
  card: "16dp"
  composer: "24dp"
spacing:
  xs: "6dp"
  sm: "10dp"
  md: "16dp"
  lg: "24dp"
  xl: "32dp"
components:
  action-primary:
    backgroundColor: "{colors.light-accent}"
    textColor: "{colors.white}"
  action-primary-dark:
    backgroundColor: "{colors.dark-accent}"
    textColor: "{colors.dark-background}"
---

# Design System: NQRB Mobile

## Overview

**Creative North Star: "Masar"**

This document governs only the NQRB native iOS and Android applications in `mobile/NqrbMobile`. It does not define ENPO, Bot Global web, or another product's identity. The owner's selected direction is a clear, confident path through conversations and calls: a cobalt anchor, calm reading surfaces, navy text and consistent line icons. Operate is the primary mode; scanability and dependable controls take precedence over decoration.

The NQRB name and original logo remain product identity. The approved Home heading is the Arabic label in `NqrbStrings.homeTitle`, with the English equivalent "Close to you". Use the exact original raster through `NqrbBrandMark`; preserve lettering, dots, smile, proportions and colors. Do not recreate the wordmark with Canvas text. This replaces the earlier handmade logo, which the owner rejected.

**Key Characteristics:**
- Distinct cobalt Home anchor and restrained tonal grouping.
- Legible Arabic RTL and English LTR using platform sans-serif text.
- Five stable destinations with consistent reusable line glyphs.
- Delivery status communicates real state, never decoration.

## Colors

The frontmatter records the actual NQRB light and dark roles from `NqrbTheme.kt`. These are separate semantic schemes rather than automatic inversions. Use `LocalNqrbColors` and the corresponding Material roles when composing screens. The light accent is cobalt; the dark accent is pale blue against navy. Presence, error and call-action roles remain distinct.

**The Receipt Truth Rule.** Preserve the existing delivery engine semantics: delivered messages use muted DoubleCheck, read messages use the existing blue `#5B7CFF` DoubleCheck, pending/retry/failure uses the existing clock treatment, and incoming messages do not acquire outgoing receipts. Do not recolor or fabricate status to make a screenshot look complete.

## Typography

The actual family is Compose `FontFamily.SansSerif`, backed by the platform. Use the six extracted typography roles. Sizes are native `sp`, with `dp` for layout; they are not CSS pixels. Arabic shaping, RTL order and English LTR follow the current locale. Keep names bounded with the existing overflow rules while allowing explanatory and error copy to wrap.

## Layout

Compose is the sole content-inset owner. The SwiftUI host supplies full window bounds; it does not independently shrink the content for safe area or keyboard. The bottom bar background reaches the edge while its controls clear system gesture areas. Chat content uses its existing IME padding, with a fixed usable composer above the Android keyboard.

The actual spacing scale is 6/10/16/24/32dp. `NqrbLayout.ControlMin` is48dp, expanded navigation starts at840dp, normal content caps at880dp, and the thread caps at720dp. These are implementation constraints, not a claim that tablet, landscape, large-font or screen-reader runtime checks have passed. Growing Home, History and chat content uses lazy lists with stable identities.

Home projects current saved, unblocked contacts by their newest known message or call time, with contacts lacking known activity last. Home's bounded call snapshot is independent of History's filter, page, selected detail and missed badge. Preserve current-account generation and cancellation safeguards. Do not replace real users, timestamps or activity with preview content.

## Elevation & Depth

Most grouping comes from surface tones, spacing and borders. Retain the existing local6dp elevation only where already used by direct-chat entry feedback. This is not a general shadow scale. Do not introduce decorative glows or heavy elevation across ordinary conversation rows.

## Shapes

Circles identify people and call controls. The original square logo uses a small8dp corner treatment without redrawing or cropping its content. Existing panel/card radii, the24dp composer and asymmetric16/4dp message corners are local native component shapes; reuse their implementations rather than making new per-screen variants. Frontmatter lists observed values, not a substitute for shared component code.

## Components

`NqrbTheme`, `NqrbComponents`, shared business rows and `NqrbChatUi` carry presentation. Pages compose these components. Keep glyph drawing centralized in `NqrbGlyph`/`NqrbIcon` and avoid mixing icon vocabularies. Interactive glyphs retain localized labels and native control semantics.

- **Navigation:** Home, History, People, Alerts and Profile keep their order and localized labels. Expanded layouts use the existing rail. Do not add a second safe-area spacer.
- **Home:** distinguish activity filters from the separate "All chats" destination. Use "Search people or chats" in English and the existing localized Arabic copy. Preserve wrapping filter layout and selection roles.
- **Chat:** keep send, record, playback, retry, reply, edit and delete actions bound to existing controllers. Empty text disables send. Messages retain their real delivery indicators. Voice recording and calls are not decorative mock states.
- **Calls:** reuse semantic mute, speaker, answer and destructive end-call controls. Preserve the existing calling and audio engines. Never infer two-way sound from a connected label.
- **Settings:** Arabic/English and System/Light/Dark retain current preferences. On iOS, hide unsupported ringtone selection and preview rather than persisting choices that cannot apply. Android retains supported ringtone controls. Unknown notification permission is reported honestly.

## Do's and Don'ts

### Do:
- **Do** keep NQRB-only branding local to `mobile/NqrbMobile`.
- **Do** reuse semantic color roles, localized labels and shared native components.
- **Do** preserve actual activity, delivery, call and permission truth.
- **Do** inspect actual compact iOS and Android renders after presentation changes.

### Don't:
- **Don't** apply this document to ENPO or change shared platform engines for styling.
- **Don't** redraw, stretch, tint or replace the original NQRB logo.
- **Don't** add another independent safe-area or keyboard-inset owner.
- **Don't** present a source/build review as full device, audio or Google Play acceptance.
