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

The general-rate native path handles 8–192 kHz sources with up to eight channels,
including 44.1 kHz and fractional upsampling. Its f64 phase, weighted averaging
or linear interpolation, f32 mono values, rounding, and short carry preserve the
former managed converter across chunk boundaries. Integer-rate native behavior
remains separate and unchanged. Checked primitive JNI buffers are bounded;
invalid or unavailable native results never publish a new phase and instead
use the old Kotlin path. Synthetic release smoke runs both 48 and 44.1 kHz
speech through actual subtitle recognition. The native path reduces Java
allocation in host tests; CPU and device battery gains are not assumed.
