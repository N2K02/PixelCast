## Experimental
- Improved: Rust speech PCM bypasses redundant averaging of target-rate mono samples while preserving streaming lookahead.
- Changed: Controls automatically use the Android system wallpaper accent colors.
- Changed: Dark mode keeps charcoal panels and near-black backgrounds while using system accent colors.
- Improved: Native Android controls follow the system accent on Android 12 and newer.
- Changed: Updated verified Rust networking; app updates are manual-only, with active playback and pending sessions protected.
- Improved: Update status cards remain neutral charcoal in dark mode; the main Download action follows the system accent.

## Stable
- Improved: Casting recovery, pause and resume, end-of-video handling, and queue progression.
- Improved: Playback-state checks and sleep coordination while a TV is paused.
- Improved: On-device subtitle processing and local media transfers using the native Rust core.
- Changed: Modern home and grouped settings with near-black charcoal dark mode.
- Improved: Shared app updater and verified download handling.
- Improved: Active controls follow Android system Material You colors while dark surfaces stay charcoal.
- Added: Optional verified Shizuku updates only when the app and all its sessions are idle.
- Improved: Neutral update status surfaces and system-accent primary download controls.
