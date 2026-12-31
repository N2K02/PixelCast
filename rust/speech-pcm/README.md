# Optional speech PCM integer-rate fast path

Rust 1.101.0 and NDK r28c, three existing Android ABIs. This is a stateless
integer-ratio PCM resampler; Vosk model inference remains unchanged. JNI
bounds and validates primitive arrays, carries at most one averaging window,
and falls back to the existing Kotlin implementation for noninteger rates or
native failures. The Rust library never retains JVM references or model data.
Both app variants use identical audited native source; only their Kotlin
package differs. The checked-in lockfile pins jni-sys; MIT license is packaged
in app assets. Build-time macro dependencies are not shipped. The existing
emulator speech fixture verifies actual Rust use while preserving words/times.
