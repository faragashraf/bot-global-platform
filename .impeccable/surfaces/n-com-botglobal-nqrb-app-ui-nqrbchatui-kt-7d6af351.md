---
version: 1
slug: "n-com-botglobal-nqrb-app-ui-nqrbchatui-kt-7d6af351"
primary_target: "mobile/NqrbMobile/composeApp/src/commonMain/kotlin/com/botglobal/nqrb/app/ui/NqrbChatUi.kt"
related_targets: ["mobile/NqrbMobile/composeApp/src/commonMain/kotlin/com/botglobal/nqrb/app/ui/NqrbApp.kt"]
---

# Masar chat and call previews

Mode: Operate. The owner selected Masar on2026-11-06, retaining Nqrb name/logo. Scope now: development-only conversation and active-call previews before broad native implementation.

## Direction contract
THESIS: Recognize a person and reach the latest communication quickly; replace the dominant orbit and generic gateway cards with clear activity and focused tasks.
OWN-WORLD: Cobalt #234CD4 navigation/primary action, pale blue secondary state, white reading surfaces, dark-blue text, consistent vector icon strokes and native body typography. Preserve existing name/logo.
STORY: Recognize the person, read/play a message, reply/record deliberately, and enter a call with unmistakable mic/speaker/end state.
FIRST VIEWPORT: Chat has compact back/identity/call header, readable chronological text and voice bubbles, and reachable composer above the gesture area. Call puts participant/connection/duration above labelled controls, with red end action isolated below.
FORM: Masar is the first grounded direction, explicitly selected by owner instead of the assigned third direction; seed:0f97e424d231fe76. Code-led reference: .impeccable/mocks/decision/masar.html. Functional signature: preserve row identity and reading position as recency changes, with reduced-motion fallback.
FINISH: unreviewed and undocumented is unfinished; this build ends with the finish review, the verdict, DESIGN.md, and every shipping raster carrying its provenance

## Boundaries
Synthetic data and local simulations only. No source/API/audio/auth/push changes, ENPO, commit or publication. Inspect390x844 and360x800, Arabic RTL, legible semantic colors,44pt/48dp touch targets. Browser prototype success is not native/device acceptance. Full native documentation and device verification follow implementation.

## Owner receipt requirement
Preserve the current app receipt semantics: delivered/read use SVG double checks; read is blue and delivered muted, pending/retry/failure retains clock; incoming messages carry no outbound receipt. Status must be derived from actual existing state, never inferred or forced for visual effect. Preview seed data is explicitly illustrative.
