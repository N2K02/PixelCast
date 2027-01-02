//! Stateless batched PCM averaging preserving the former Kotlin integer-ratio path.
#![cfg_attr(all(not(test), target_os = "android"), no_std)]
#![deny(unsafe_op_in_unsafe_fn)]

mod cues;
mod fractional;
mod cast;
mod ssdp;

use core::{ptr, slice};
use jni_sys::{JNIEnv, jboolean, jclass, jint, jfloatArray, jshortArray, JNI_ABORT};

const MAX_INPUT: usize = 262_144;
const MAX_RATIO: usize = 6;
const MAX_CHANNELS: usize = 8;

#[cfg(all(not(test), target_os = "android"))]
#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! { unsafe { abort() } }
#[cfg(all(not(test), target_os = "android"))]
#[link(name = "c")]
extern "C" { fn abort() -> !; }

// The prebuilt core library may retain an EH metadata reference even with
// panic=abort. Nothing may unwind through this JNI library; fail closed if
// unwinding is unexpectedly attempted.
#[cfg(all(not(test), target_os = "android"))]
#[no_mangle]
extern "C" fn rust_eh_personality() -> ! { unsafe { abort() } }

fn lengths(input: usize, channels: usize, ratio: usize, carry: usize) -> Option<(usize,usize)> {
    if input > MAX_INPUT || !(1..=MAX_CHANNELS).contains(&channels)
        || !(1..=MAX_RATIO).contains(&ratio) || input % channels != 0 || carry > ratio { return None; }
    let total = carry.checked_add(input / channels)?;
    let outputs = total.saturating_sub(1) / ratio;
    Some((outputs, total - outputs * ratio))
}

fn mono(input: &[i16], channels: usize, index: usize, carry: &[f32]) -> f32 {
    if let Some(x) = carry.get(index) { return *x; }
    let start = (index - carry.len()) * channels;
    let mut sum = 0.0_f32;
    for &x in &input[start..start+channels] { sum += x as f32; }
    sum / channels as f32
}

// Java Math.round ties toward +infinity, including negative samples.
fn round_java(value: f64) -> i16 {
    let shifted = value + 0.5;
    let truncated = shifted as i32;
    let rounded = if truncated as f64 > shifted { truncated - 1 } else { truncated };
    rounded.clamp(i16::MIN as i32, i16::MAX as i32) as i16
}

fn convert(input: &[i16], channels: usize, ratio: usize, carry: &[f32], output: &mut [i16], next: &mut [f32]) -> bool {
    if lengths(input.len(), channels, ratio, carry.len()) != Some((output.len(), next.len()))
        || carry.iter().any(|x| !x.is_finite() || *x < -32768.0 || *x > 32767.0) { return false; }
    let mut index = 0;
    for out in output {
        let mut sum = 0.0_f64;
        for n in 0..ratio { sum += mono(input, channels, index+n, carry) as f64; }
        *out = round_java(sum / ratio as f64);
        index += ratio;
    }
    for out in next {
        *out = mono(input, channels, index, carry);
        index += 1;
    }
    true
}

/// Private JNI method: only primitive arrays, no handles or retained references.
/// SAFETY: called with a JVM-owned thread-local environment and typed JNI refs.
unsafe fn convert_jni(env: *mut JNIEnv, input: jshortArray, count: jint, channels: jint, ratio: jint,
    carry: jfloatArray, output: jshortArray, next: jfloatArray) -> jboolean {
    if env.is_null() || input.is_null() || carry.is_null() || output.is_null() || next.is_null()
        || count < 0 || channels <= 0 || ratio <= 0 { return false; }
    let table = unsafe { &(**env).v1_2 };
    // Refuse aliases so Rust slices never overlap if JNI returns pinned arrays.
    if unsafe { (table.IsSameObject)(env, input, output) } || unsafe { (table.IsSameObject)(env, carry, next) } { return false; }
    let input_len = unsafe { (table.GetArrayLength)(env, input) };
    let carry_len = unsafe { (table.GetArrayLength)(env, carry) };
    let output_len = unsafe { (table.GetArrayLength)(env, output) };
    let next_len = unsafe { (table.GetArrayLength)(env, next) };
    if unsafe { (table.ExceptionCheck)(env) } || input_len < 0 || input_len as usize > MAX_INPUT || count > input_len || carry_len < 0 || output_len < 0 || next_len < 0
        || lengths(count as usize, channels as usize, ratio as usize, carry_len as usize) != Some((output_len as usize, next_len as usize)) { return false; }
    let mut old = [0.0_f32; MAX_RATIO];
    let mut new = [0.0_f32; MAX_RATIO];
    if carry_len > 0 {
        unsafe { (table.GetFloatArrayRegion)(env, carry, 0, carry_len, old.as_mut_ptr()) };
        if unsafe { (table.ExceptionCheck)(env) } { return false; }
    }
    if old[..carry_len as usize].iter().any(|x| !x.is_finite() || *x < -32768.0 || *x > 32767.0) { return false; }
    let src = if count == 0 { ptr::null_mut() } else { unsafe { (table.GetShortArrayElements)(env, input, ptr::null_mut()) } };
    if count > 0 && src.is_null() { return false; }
    let dst = if output_len == 0 { ptr::null_mut() } else { unsafe { (table.GetShortArrayElements)(env, output, ptr::null_mut()) } };
    if output_len > 0 && dst.is_null() {
        if !src.is_null() { unsafe { (table.ReleaseShortArrayElements)(env, input, src, JNI_ABORT) }; }
        return false;
    }
    // Lengths validated before acquiring elements. No JNI calls while slices live.
    let valid = {
        let values = if count == 0 { &[] } else { unsafe { slice::from_raw_parts(src, count as usize) } };
        let result = if output_len == 0 { &mut [] } else { unsafe { slice::from_raw_parts_mut(dst, output_len as usize) } };
        convert(values, channels as usize, ratio as usize, &old[..carry_len as usize], result, &mut new[..next_len as usize])
    };
    if !dst.is_null() { unsafe { (table.ReleaseShortArrayElements)(env, output, dst, if valid { 0 } else { JNI_ABORT }) }; }
    if !src.is_null() { unsafe { (table.ReleaseShortArrayElements)(env, input, src, JNI_ABORT) }; }
    if !valid || unsafe { (table.ExceptionCheck)(env) } { return false; }
    if next_len > 0 { unsafe { (table.SetFloatArrayRegion)(env, next, 0, next_len, new.as_ptr()) }; }
    !unsafe { (table.ExceptionCheck)(env) }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_movietogether_app_watch_SpeechPcm_convertNative(
    env: *mut JNIEnv, _: jclass, input: jshortArray, count: jint, channels: jint, ratio: jint,
    carry: jfloatArray, output: jshortArray, next: jfloatArray) -> jboolean {
    unsafe { convert_jni(env, input,count,channels,ratio,carry,output,next) }
}
#[no_mangle]
pub unsafe extern "system" fn Java_com_pixelcast_app_SpeechPcm_convertNative(
    env: *mut JNIEnv, _: jclass, input: jshortArray, count: jint, channels: jint, ratio: jint,
    carry: jfloatArray, output: jshortArray, next: jfloatArray) -> jboolean {
    unsafe { convert_jni(env, input,count,channels,ratio,carry,output,next) }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn rounding_matches_java() {
        for (a,b) in [(-32768.0,-32768),(-1.5,-1),(-0.5,0),(0.5,1),(32767.0,32767)] { assert_eq!(round_java(a),b); }
    }
    #[test] fn preserve_one_frame_lookahead_and_carry() {
        let mut output=[0;2];let mut next=[0.0];
        assert!(convert(&[1,2,3,4,5,6,7],1,3,&[],&mut output,&mut next));
        assert_eq!(output,[2,5]);assert_eq!(next,[7.0]);
        let mut output=[0;1];let mut next=[0.0];
        assert!(convert(&[8,9,10],1,3,&[7.0],&mut output,&mut next));
        assert_eq!(output,[8]);assert_eq!(next,[10.0]);
    }
    #[test] fn malformed_fails_without_output_mutation() {
        let mut out=[17]; let mut next=[12.0, 13.0];
        assert!(!convert(&[1,2,3],1,2,&[f32::NAN],&mut out,&mut next));
        assert_eq!(out,[17]); assert_eq!(next,[12.0, 13.0]);
        assert_eq!(lengths(MAX_INPUT+1,1,1,0),None);
        assert_eq!(lengths(3,2,1,0),None);
        assert_eq!(lengths(0,0,1,0),None);
    }
}
