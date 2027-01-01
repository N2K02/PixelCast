## Experimental
- Changed: TV playback, pause, stop, queue and recovery decisions now use the Rust session engine.
- Changed: Paused-cast sleep coordination and playback resume decisions use bounded native logic.
- Improved: UPnP response handling avoids repeated regular-expression processing.

## Stable
- Improved: Casting recovery, pause and resume, end-of-video handling, and queue progression.
- Improved: Playback-state checks and sleep coordination while a TV is paused.
- Improved: On-device subtitle processing and local media transfers using the native Rust core.
- Changed: Modern home and grouped settings with near-black charcoal dark mode.
- Improved: Shared app updater and verified download handling.
