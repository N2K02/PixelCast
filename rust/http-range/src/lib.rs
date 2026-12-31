//! Safe, allocation-free byte-range interpretation. JNI only converts the bounded header/result.
//! The two applications have intentionally different malformed/overflow policies.
#![cfg_attr(all(not(test), any(target_os = "android", target_os = "linux")), no_std)]

// No allocator or Rust standard-library payload on Android; Linux host tests use the same lean binary.
// Other development hosts may use std when their C runtime cannot be linked as libc.
#[cfg(all(not(test), any(target_os = "android", target_os = "linux")))]
#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    // SAFETY: libc abort never returns. No unwinding may cross the JNI boundary.
    unsafe { abort() }
}
#[cfg(all(not(test), any(target_os = "android", target_os = "linux")))]
#[link(name = "c")]
extern "C" { fn abort() -> !; }
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum Policy { Movie, Cast }
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum Range { Full, Part(i64, i64), Unsatisfiable, Fallback }

fn movie_space(c: u8) -> bool { matches!(c, 9..=13 | 28..=32) }
fn http_space(c: u8) -> bool { matches!(c, 9..=13 | 32) }
fn trim_start(mut s: &[u8], pred: fn(u8) -> bool) -> &[u8] {
    while let Some((&first, rest)) = s.split_first() {
        if !pred(first) { break; }
        s = rest;
    }
    s
}
fn trim_end(mut s: &[u8], pred: fn(u8) -> bool) -> &[u8] {
    while let Some((&last, rest)) = s.split_last() {
        if !pred(last) { break; }
        s = rest;
    }
    s
}
fn trim(s: &[u8], pred: fn(u8) -> bool) -> &[u8] { trim_end(trim_start(s, pred), pred) }

/// Reject overflow without allocating or parsing a huge integer. Leading zeros remain valid.
fn decimal(s: &[u8]) -> Option<i64> {
    if s.is_empty() { return None; }
    s.iter().try_fold(0i64, |n, &d| {
        if !d.is_ascii_digit() { return None; }
        n.checked_mul(10)?.checked_add((d - b'0') as i64)
    })
}
fn split_header(header: &[u8], policy: Policy) -> Option<(&[u8], &[u8])> {
    let body = match policy {
        Policy::Movie => trim(header, movie_space).strip_prefix(b"bytes=")?,
        Policy::Cast => {
            let h = trim(header, http_space);
            let unit = h.get(..5)?;
            if !unit.eq_ignore_ascii_case(b"bytes") { return None; }
            trim_start(&h[5..], http_space).strip_prefix(b"=")?
        }
    };
    let dash = body.iter().position(|&b| b == b'-')?;
    let (left, right) = (&body[..dash], &body[dash + 1..]);
    let (left, right) = match policy {
        Policy::Movie => (left, right),
        Policy::Cast => (trim(left, http_space), trim(right, http_space)),
    };
    if !left.iter().all(u8::is_ascii_digit) || !right.iter().all(u8::is_ascii_digit) {
        return None;
    }
    if left.is_empty() && right.is_empty() { return None; }
    Some((left, right))
}

fn parse(header: &[u8], total: i64, policy: Policy) -> Range {
    if total <= 0 { return Range::Unsatisfiable; }
    // Preserve the managed parser's exact Unicode whitespace behavior and avoid unbounded JNI work.
    if header.len() > 4096 || !header.is_ascii() { return Range::Fallback; }
    if policy == Policy::Movie && trim(header, movie_space).is_empty() { return Range::Full; }
    let Some((left, right)) = split_header(header, policy) else {
        return if policy == Policy::Movie { Range::Unsatisfiable } else { Range::Full };
    };
    if left.is_empty() {
        let suffix = match decimal(right) {
            Some(n) => n,
            None if policy == Policy::Cast => i64::MAX,
            None => return Range::Unsatisfiable,
        };
        if suffix == 0 { return Range::Unsatisfiable; }
        return Range::Part(total.saturating_sub(suffix).max(0), total - 1);
    }
    let Some(start) = decimal(left) else { return Range::Unsatisfiable; };
    if start >= total { return Range::Unsatisfiable; }
    let end = if right.is_empty() { total - 1 } else {
        match decimal(right) {
            Some(n) => n.min(total - 1),
            None if policy == Policy::Cast => total - 1,
            None => return Range::Unsatisfiable,
        }
    };
    if end < start { Range::Unsatisfiable } else { Range::Part(start, end) }
}

use core::{ffi::CStr, ptr};
use jni_sys::{JNIEnv, jobject, jstring, jlongArray, jint, jlong};

/// This is the only unsafe boundary. The JVM supplies the thread-local JNIEnv and typed
/// String/long[] references, which remain live throughout this private native method call.
/// The parser borrows the JNI byte slice only until ReleaseStringUTFChars; it never allocates.
unsafe fn parse_jni(env: *mut JNIEnv, header: jstring, total: jlong, output: jlongArray, policy: Policy) -> jint {
    if env.is_null() || header.is_null() || output.is_null() { return -2; }
    // SAFETY: the VM guarantees a valid function table on the calling thread.
    // JNI 1.2 functions are available on every supported Android release and desktop JVM.
    let table = unsafe { &(**env).v1_2 };
    let units = unsafe { (table.GetStringLength)(env, header) };
    if !(0..=4096).contains(&units) { return -2; }
    let raw = unsafe { (table.GetStringUTFChars)(env, header, ptr::null_mut()) };
    if raw.is_null() { return -2; }
    // SAFETY: successful GetStringUTFChars returns a NUL-terminated modified UTF-8 buffer
    // owned by JNI until ReleaseStringUTFChars. There are at most 4096 Java UTF-16 units.
    // Non-ASCII and encoded embedded NUL intentionally go back to the Kotlin fallback.
    let result = parse(unsafe { CStr::from_ptr(raw) }.to_bytes(), total, policy);
    unsafe { (table.ReleaseStringUTFChars)(env, header, raw) };
    match result {
        Range::Fallback => -2,
        Range::Unsatisfiable => -1,
        Range::Full => 0,
        Range::Part(start, end) => {
            if unsafe { (table.GetArrayLength)(env, output) } < 2 { return -2; }
            let bounds = [start, end];
            // SAFETY: the JVM type is long[]; the array length and source slice length
            // are both checked. JNI copies the two values synchronously.
            unsafe { (table.SetLongArrayRegion)(env, output, 0, 2, bounds.as_ptr()) };
            if unsafe { (table.ExceptionCheck)(env) } { -2 } else { 1 }
        }
    }
}

#[cfg(feature = "movie")]
#[no_mangle]
pub unsafe extern "system" fn Java_com_movietogether_app_watch_RustHttpRange_parseNative(
    env: *mut JNIEnv, _: jobject, header: jstring, total: jlong, output: jlongArray,
) -> jint { unsafe { parse_jni(env, header, total, output, Policy::Movie) } }

#[cfg(feature = "cast")]
#[no_mangle]
pub unsafe extern "system" fn Java_com_pixelcast_app_RustHttpRange_parseNative(
    env: *mut JNIEnv, _: jobject, header: jstring, total: jlong, output: jlongArray,
) -> jint { unsafe { parse_jni(env, header, total, output, Policy::Cast) } }

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn exact_policies() {
        use Range::*;
        let cases: &[(&[u8], Range, Range)] = &[
            (b"", Full, Full), (b"  ", Full, Full),
            (b"bytes=1-5", Part(1,5), Part(1,5)),
            (b"bytes=-5", Part(95,99), Part(95,99)),
            (b"bytes=95-", Part(95,99), Part(95,99)),
            (b"bytes=95-9999", Part(95,99), Part(95,99)),
            (b"bytes=100-", Unsatisfiable, Unsatisfiable),
            (b"bytes=5-4", Unsatisfiable, Unsatisfiable),
            (b"bytes=-0", Unsatisfiable, Unsatisfiable),
            (b"bytes=-", Unsatisfiable, Full),
            (b" BYTES \t= 9 - 12\r\n", Unsatisfiable, Part(9,12)),
            (b"bytes=1-5,8-9", Unsatisfiable, Full),
            (b"bytes=1-9223372036854775808", Unsatisfiable, Part(1,99)),
            (b"bytes=-9223372036854775808", Unsatisfiable, Part(0,99)),
            (b"bytes=9223372036854775808-", Unsatisfiable, Unsatisfiable),
            (b"bytes=000000000000000000000001-2", Part(1,2), Part(1,2)),
            (b"bytes=+1-2", Unsatisfiable, Full),
            (b"bytes=1\0-2", Unsatisfiable, Full),
        ];
        for (header, movie, cast) in cases {
            assert_eq!(parse(header, 100, Policy::Movie), *movie, "{header:?}");
            assert_eq!(parse(header, 100, Policy::Cast), *cast, "{header:?}");
        }
    }
    #[test]
    fn bounds_and_fallback() {
        use Range::*;
        for policy in [Policy::Movie, Policy::Cast] {
            assert_eq!(parse(b"bytes=0-", 0, policy), Unsatisfiable);
            assert_eq!(parse(b"bytes=0-", -1, policy), Unsatisfiable);
            assert_eq!(parse(b"bytes=9223372036854775806-", i64::MAX, policy), Part(i64::MAX-1,i64::MAX-1));
            assert_eq!(parse(b"bytes=-9223372036854775807", i64::MAX, policy), Part(0,i64::MAX-1));
            assert_eq!(parse(&[b'x';4097], 5, policy), Fallback);
            assert_eq!(parse("bytes=é-1".as_bytes(), 5, policy), Fallback);
        }
    }
    #[test]
    fn numeric_property_and_malformed_bytes() {
        for policy in [Policy::Movie, Policy::Cast] {
            for total in [1, 100, i64::MAX] {
                for start in [0,1,9,99,100,i64::MAX-1,i64::MAX] {
                    for end in [0,1,9,99,100,i64::MAX-1,i64::MAX] {
                        let header = format!("bytes={start}-{end}");
                        let want = if start >= total || end < start { Range::Unsatisfiable }
                            else { Range::Part(start, end.min(total-1)) };
                        assert_eq!(parse(header.as_bytes(), total, policy), want);
                    }
                }
            }
            let mut rng = 7u64;
            for len in 0..100 {
                for _ in 0..500 {
                    let mut bytes = vec![0;len];
                    for b in &mut bytes {
                        rng = rng.wrapping_mul(6364136223846793005).wrapping_add(1);
                        *b = (rng >> 32) as u8;
                    }
                    if let Range::Part(a,b) = parse(&bytes, 100, policy) {
                        assert!(a >= 0 && b >= a && b < 100);
                    }
                }
            }
        }
    }
}
