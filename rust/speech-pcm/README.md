# Optional native speech processing

Rust 1.101.0 and NDK r28c, three existing Android ABIs. This is a stateless
integer-ratio PCM resampler; Vosk model inference remains unchanged. JNI
bounds and validates primitive arrays, carries at most one averaging window,
and falls back to the existing Kotlin implementation for noninteger rates or
native failures. The Rust library never retains JVM references or model data.
Both app variants use identical audited native source; only their Kotlin
package differs. The checked-in lockfile pins jni-sys; MIT license is packaged
in app assets. Build-time macro dependencies are not shipped. The existing
emulator speech fixture verifies actual Rust use while preserving words/times.

The existing library also segments recognized words into cue ranges using a
validated numeric batch (up to 100,000 words). Timing, pause and duration
limits, UTF-16 line budget, and confidence average match the managed algorithm.
The Kotlin side retains the stable sort and Unicode capitalization/wrapping;
no recognized text crosses this JNI call. Non-finite, malformed or oversized
metadata and unavailable native code fall back to the old implementation.
The same actual subtitle emulator smoke requires the native segmentation marker.
