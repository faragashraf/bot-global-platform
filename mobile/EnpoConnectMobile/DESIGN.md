---
name: ENPO Connect
description: A calm official dispatch inbox and trusted-device companion for Egypt Post employees.
colors:
  brand-green: "#008B52"
  brand-green-strong: "#006D40"
  brand-green-soft: "#E3F4EA"
  institutional-navy: "#0B213D"
  institutional-navy-soft: "#E8EEF5"
  attention-amber: "#E99A00"
  attention-amber-soft: "#FFF1D2"
  page-light: "#F7F9F8"
  surface-light: "#FFFFFF"
  border-light: "#DDE5E1"
  text-light: "#16231D"
  muted-light: "#5F6F67"
  page-dark: "#071812"
  surface-dark: "#10251C"
  border-dark: "#2A4437"
  text-dark: "#E7F0EB"
  muted-dark: "#A7B9B0"
rounded:
  control: "12dp"
  card: "16dp"
  hero: "24dp"
spacing:
  xs: "4dp"
  sm: "8dp"
  md: "12dp"
  base: "16dp"
  lg: "20dp"
  xl: "24dp"
  2xl: "32dp"
---

# Design System: ENPO Connect

## North Star

**Official Dispatch, Quietly Verified.** ENPO Connect should feel like opening a trusted official dispatch prepared specifically for this device: institutional, calm, legible, and unmistakably actionable. The interface is in Operate mode. The user must understand pairing state, message authority, urgency, and the next safe action before noticing visual expression.

The approved concept boards are the quality and hierarchy reference. They are not literal runtime data, Android chrome, or camera behavior. Their strongest commitments are retained: disciplined Egypt Post green, Connect navy, restrained amber, generous Arabic typography, crisp Material iconography, and one clear focal action per screen.

## Signature Move: The Trust Rail

A thin leading-edge rail ties issuer, state, and action together:

- solid green means verified and available;
- doubled green confirms completed pairing;
- amber with explicit text means high attention;
- dashed or muted treatment means pending or unavailable;
- red is reserved for destructive or failed states.

The rail is a state cue, never decoration and never the only carrier of meaning. It may appear on a paired-status banner, urgent notification, or pairing progress surface, but it does not become a border around every card.

## Brand Hierarchy

- Egypt Post is the institutional trust authority.
- Connect is the supporting platform identity.
- The co-brand lockup keeps Connect physically left and Egypt Post physically right in Arabic and English.
- Use the supplied raster logos without redrawing or regenerating them.
- Logos appear in primary entry, Home, About, and verified issuer moments only; they do not repeat on every row.

## Color

- **Egypt Post Green** identifies verified state, primary action, selected navigation, and success.
- **Institutional Navy** carries headings, structure, and the Connect relationship.
- **Attention Amber** is reserved for high-priority notices and permission recovery.
- **Error Red** is reserved for destructive actions and failures.
- Surfaces remain warm-neutral and mostly flat. Tonal separation and hairline borders outrank shadows.
- Dark Mode uses role-equivalent colors, not inversion or fixed white islands.

## Typography

- Use the native sans-serif family so Arabic shaping and platform text scaling remain reliable.
- Map all text to the Material type scale; screen-specific point sizes are not allowed.
- Arabic hierarchy uses size, weight, and spacing—not uppercase or letter spacing.
- Mixed names such as `ENPO Connect`, device models, URLs, and versions use explicit direction isolation where necessary.
- Body copy stays short, concrete, and free from Firebase or server vocabulary.

## Layout

- Compact phones use a Material Navigation Bar with Home, Notifications, and Settings.
- The conceptual order remains stable; visual placement follows reading direction.
- Top-level screens use one primary scroll owner and a bounded content width on larger windows.
- Settings use grouped native rows rather than stacks of independent cards.
- Notification lists use lazy rendering and preserve item identity.
- Safe areas, system bars, scanner transitions, and system Back remain platform-native.

## Shapes and Elevation

- Controls: 12dp radius.
- Standard surfaces: 16dp radius.
- Hero/status surfaces: 24dp radius only when they establish a major state.
- Pills are limited to compact filters, priority, and read state.
- Flat by default; small tonal elevation is acceptable for a focused hero or modal surface.

## Components

- `EnpoCoBrandHeader`: fixed physical lockup with accessible localized description.
- `EnpoAppScaffold`: safe-area shell, one scroll owner, bounded width, optional navigation.
- `EnpoStatusBanner`: paired, pending, warning, failure, and success states with Trust Rail.
- `EnpoPrimaryButton` and `EnpoSecondaryButton`: 48dp minimum target and one dominant action.
- `EnpoNotificationRow`: safe general title, preview, priority, local date and time, and read state in one semantic target.
- `EnpoPriorityChip`: text and icon supported priority, never color-only.
- `EnpoSettingsRow`: icon, title, supporting text, optional state, and auto-mirrored disclosure.
- `EnpoSecurityRow`: secure-device facts with semantic icons and explicit state text.
- `EnpoEmptyState`: compact, contextual, and action-oriented.

## Motion

- Standard feedback: 150ms.
- Screen state transition: 220ms fade-through or shared-axis motion.
- Pairing success: one bounded 320ms halo reveal.
- Reduced Motion replaces translation, scale, and repeated pulse with a crossfade or immediate state.
- Loading motion never hides content or causes layout shift.

## Accessibility and Directionality

- Android targets are at least 48×48dp; iOS targets are at least 44×44pt.
- Normal text contrast is at least 4.5:1; large text and meaningful icons are at least 3:1.
- Every screen survives Android font scale 1.3 without clipped actions or navigation labels.
- TalkBack/VoiceOver reads heading, state, consequence, and action in that order.
- Icons inside a control with a visible label normally use no separate accessibility label.
- State transitions announce once through a live region; progress does not chatter.
- RTL/LTR affects flow and auto-mirrored navigation icons. The co-brand lockup alone keeps fixed physical order.

## Do

- Lead with paired state or the most important official message.
- Use real notification content and state from the inbox.
- Keep security consequences adjacent to pairing and unpairing actions.
- Preserve native Android/iOS controls and system behavior.
- Reuse tokens and components across every screen.

## Do Not

- Do not show phone frames, fixed clock values, fake camera previews, or mock device metadata in runtime UI.
- Do not turn every paragraph or icon into a card.
- Do not use gradients, glassmorphism, neon teal, or decorative dashboard metrics.
- Do not imply the in-app notification switch grants operating-system permission.
- Do not expose Firebase, HTTP, callable, token, or credential implementation details to users.
- Do not expose or link to internal transactions, documents, employee data, customer data, credentials, or operational details from a notification.
- Do not communicate verified, urgent, unread, or failed state through color alone.

## Direction Record

- Form: `seed:a5c94328575195b8`, Operate mode.
- User authority: the approved ENPO Connect concept boards pin the visual direction and outrank the generated roll.
- Build path: code-led native Compose implementation.
- Challenger discipline retained: strict state coding, high information clarity, and visible identity preservation without adopting a foreign visual costume.
