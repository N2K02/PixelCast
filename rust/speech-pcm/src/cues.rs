//! Bounded, allocation-free word-to-cue segmentation. The JVM retains text and
//! stable Unicode sorting/wrapping; only validated numeric metadata crosses JNI.
use core::{ptr, slice};
use jni_sys::{JNIEnv, jclass, jint, jintArray, jlongArray, JNI_ABORT};

const FIELDS: usize = 4; // start/end milliseconds, UTF-16 length, Float confidence bits
const MAX_WORDS: usize = 100_000;
const MAX_TIME: i64 = i64::MAX / 2 - 10_000;

fn segments(words: &[i64], out: &mut [i32]) -> Option<usize> {
    if words.is_empty() || words.len() % FIELDS != 0 || words.len() / FIELDS > MAX_WORDS
        || out.len() != words.len() / FIELDS * 2 { return None; }
    let mut previous = 0;
    for word in words.chunks_exact(FIELDS) {
        let (start, end, chars, bits) = (word[0], word[1], word[2], word[3]);
        if !(0..=MAX_TIME).contains(&start) || start < previous || end < start || end > MAX_TIME
            || !(0..=i32::MAX as i64).contains(&chars) || !(0..=u32::MAX as i64).contains(&bits)
            || !(0.0..=1.0).contains(&f32::from_bits(bits as u32)) { return None; }
        previous = start;
    }
    let count = words.len() / FIELDS;
    let mut first = 0;
    let mut previous_end = 0;
    let mut total_chars = 0;
    let mut confidence = 0.0_f64;
    let mut emitted = 0;
    for (i, word) in words.chunks_exact(FIELDS).enumerate() {
        let starts = i == 0 || word[0] - previous_end >= 700
            || word[1] - words[first * FIELDS] > 6_000
            || total_chars + word[2] > 84;
        if starts && i != 0 {
            if confidence / (i - first) as f64 >= 0.5 {
                out[2 * emitted] = first as i32;
                out[2 * emitted + 1] = i as i32;
                emitted += 1;
            }
            first = i; total_chars = 0; confidence = 0.0;
        }
        previous_end = word[1];
        total_chars += word[2] + 1;
        confidence += f32::from_bits(word[3] as u32) as f64;
    }
    if confidence / (count - first) as f64 >= 0.5 {
        out[2 * emitted] = first as i32;
        out[2 * emitted + 1] = count as i32;
        emitted += 1;
    }
    Some(emitted)
}

/// JNI refs are JVM-owned, and types differ so input and output cannot alias.
/// Validate lengths before creating slices, retain no references, release all
/// acquired elements on every exit. -1 means fallback to managed implementation.
unsafe fn group_jni(env: *mut JNIEnv, words: jlongArray, out: jintArray) -> jint {
    if env.is_null() || words.is_null() || out.is_null() { return -1; }
    let table = unsafe { &(**env).v1_2 };
    let input_len = unsafe { (table.GetArrayLength)(env, words) };
    let output_len = unsafe { (table.GetArrayLength)(env, out) };
    if unsafe { (table.ExceptionCheck)(env) } || input_len <= 0 || input_len as usize > MAX_WORDS*FIELDS
        || input_len % FIELDS as i32 != 0 || output_len != input_len / 2 { return -1; }
    let input = unsafe { (table.GetLongArrayElements)(env, words, ptr::null_mut()) };
    if input.is_null() { return -1; }
    let output = unsafe { (table.GetIntArrayElements)(env, out, ptr::null_mut()) };
    if output.is_null() {
        unsafe { (table.ReleaseLongArrayElements)(env, words, input, JNI_ABORT) };
        return -1;
    }
    let result = segments(unsafe { slice::from_raw_parts(input, input_len as usize) },
                          unsafe { slice::from_raw_parts_mut(output, output_len as usize) });
    unsafe { (table.ReleaseIntArrayElements)(env, out, output, if result.is_some() { 0 } else { JNI_ABORT }) };
    unsafe { (table.ReleaseLongArrayElements)(env, words, input, JNI_ABORT) };
    if unsafe { (table.ExceptionCheck)(env) } { -1 } else { result.map_or(-1, |n| n as jint) }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_movietogether_app_watch_SpeechPcm_groupNative(
    env: *mut JNIEnv, _: jclass, words: jlongArray, out: jintArray) -> jint {
    unsafe { group_jni(env, words, out) }
}
#[no_mangle]
pub unsafe extern "system" fn Java_com_pixelcast_app_SpeechPcm_groupNative(
    env: *mut JNIEnv, _: jclass, words: jlongArray, out: jintArray) -> jint {
    unsafe { group_jni(env, words, out) }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn word(s:i64,e:i64,n:i64,c:f32)->[i64;4] {[s,e,n,c.to_bits() as i64]}
    #[test] fn timing_confidence_and_length_boundaries() {
        let input=[word(0,400,42,0.2),word(450,700,41,0.8),word(800,900,1,0.2),
            word(1_600,1_700,84,1.0),word(1_700,7_701,1,0.9)].concat();
        let mut out=[-1;10];
        assert_eq!(segments(&input,&mut out),Some(3));
        assert_eq!(&out[..6], &[0,2,3,4,4,5]);
    }
    #[test] fn invalid_shapes_and_metadata_never_write_output() {
        let mut out=[17;2];
        for input in [word(-1,0,1,1.0),word(0,MAX_TIME+1,1,1.0),word(1,0,1,1.0),
            word(0,1,-1,1.0),word(0,1,1,f32::NAN),word(0,1,1,1.5)] {
            assert_eq!(segments(&input,&mut out),None);
            assert_eq!(out,[17,17]);
        }
        assert_eq!(segments(&[1,2,3],&mut out),None);
        assert_eq!(segments(&word(0,1,1,1.0),&mut []),None);
        let input=[word(20,25,1,1.0),word(10,30,1,1.0)].concat();
        let mut out=[17;4];
        assert_eq!(segments(&input,&mut out),None);
        assert_eq!(out,[17;4]);
    }
    #[test] fn all_noise_and_last_group() {
        let input=[word(0,100,1,0.49),word(800,900,1,0.0)].concat();
        let mut out=[-1;4];
        assert_eq!(segments(&input,&mut out),Some(0));
        assert_eq!(segments(&word(5,10,1,0.5),&mut out[..2]),Some(1));
        assert_eq!(&out[..2], &[0,1]);
    }
}
