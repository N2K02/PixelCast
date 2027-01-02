## Experimental
- Improved: Read SSDP discovery replies with the bounded parser in the existing Rust library without decoding the whole reply.
- Improved: Decode only the discovered renderer address while preserving first-header and case-insensitive behavior.
- Improved: Retain the previous discovery path if the native library is unavailable.

## Stable
- Improved: Casting recovery, pause and resume, end-of-video handling, and queue progression.
- Improved: Playback-state checks and sleep coordination while a TV is paused.
- Improved: On-device subtitle processing and local media transfers using the native Rust core.
- Changed: Modern home and grouped settings with near-black charcoal dark mode.
- Improved: Shared app updater and verified download handling.
- Improved: Active controls follow Android system Material You colors while dark surfaces stay charcoal.
- Added: Optional verified Shizuku updates only when the app and all its sessions are idle.
- Improved: Neutral update status surfaces and system-accent primary download controls.
