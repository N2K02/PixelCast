//! Bounded SSDP header offsets. Preserve the managed ISO-8859-1 scanner,
//! including CR/LF/CRLF and first matching header (even when blank).
use jni_sys::{jbyteArray, jclass, jint, jlong, JNIEnv};

const MAX_DATAGRAM: usize = 8192;
const ABSENT: i64 = -1;
const UNSUPPORTED: i64 = -2;
const HEADER: &[u8] = b"LOCATION:";

// Kotlin Char.isWhitespace on the ISO-8859-1 code points combines Java's
// Character.isWhitespace and isSpaceChar. NEL (0x85) is deliberately excluded.
fn space(byte: u8) -> bool {
    matches!(byte, 0x09..=0x0d | 0x1c..=0x20 | 0xa0)
}

fn location(data: &[u8]) -> i64 {
    if data.len() > MAX_DATAGRAM {
        return UNSUPPORTED;
    }
    let mut start = 0;
    while start < data.len() {
        let end = data[start..].iter().position(|&v| v == b'\r' || v == b'\n')
            .map_or(data.len(), |n| start + n);
        let line = &data[start..end];
        if line.get(..HEADER.len()).is_some_and(|p| p.eq_ignore_ascii_case(HEADER)) {
            let mut left = start + HEADER.len();
            let mut right = end;
            while left < right && space(data[left]) { left += 1; }
            while left < right && space(data[right - 1]) { right -= 1; }
            return if left == right { ABSENT } else { ((left as i64) << 32) | right as i64 };
        }
        // CRLF produces a zero-length step at LF, which cannot match HEADER.
        start = end.saturating_add(1);
    }
    ABSENT
}

/// SAFETY: JVM-owned thread-local environment and typed byte-array reference.
/// Copy only the validated received prefix; never retain references or pin the VM.
#[no_mangle]
pub unsafe extern "system" fn Java_com_pixelcast_app_CastNative_locationNative(
    env: *mut JNIEnv, _: jclass, bytes: jbyteArray, length: jint,
) -> jlong {
    if env.is_null() || bytes.is_null() || length < 0 || length as usize > MAX_DATAGRAM {
        return UNSUPPORTED;
    }
    let table = unsafe { &(**env).v1_2 };
    let size = unsafe { (table.GetArrayLength)(env, bytes) };
    if unsafe { (table.ExceptionCheck)(env) } || size < length {
        return UNSUPPORTED;
    }
    let mut data = [0u8; MAX_DATAGRAM];
    if length > 0 {
        unsafe { (table.GetByteArrayRegion)(env, bytes, 0, length, data.as_mut_ptr().cast()) };
        if unsafe { (table.ExceptionCheck)(env) } {
            return UNSUPPORTED;
        }
    }
    location(&data[..length as usize])
}

#[cfg(test)]
mod tests {
    use super::*;
    fn value(data: &[u8]) -> Option<&[u8]> {
        let packed = location(data);
        if packed < 0 { return None; }
        Some(&data[(packed >> 32) as usize..(packed as u32) as usize])
    }
    #[test]
    fn first_header_wins_and_preserves_latin1() {
        assert_eq!(value(b"HTTP/1.1 200 OK\r\nLoCaTiOn:\t\xa0http://tv/\xe9.xml\xa0 \rLOCATION:second"), Some(&b"http://tv/\xe9.xml"[..]));
        assert_eq!(value(b"LOCATION: \r\nLOCATION:second"), None);
        assert_eq!(value(b" LOCATION:no\nLOCATION:yes"), Some(&b"yes"[..]));
        assert_eq!(value(b"LOCATION:\x85"), Some(&b"\x85"[..]));
    }
    #[test]
    fn limits_and_absent() {
        assert_eq!(location(&[]), ABSENT);
        assert_eq!(location(&[b'x'; MAX_DATAGRAM]), ABSENT);
        assert_eq!(location(&[0; MAX_DATAGRAM+1]), UNSUPPORTED);
        assert_eq!(value(b"X-LOCATION:no\rxxLOCATION:no\nLOCATIONx:no"), None);
        assert_eq!(value(b"LOCATION:x"), Some(&b"x"[..]));
    }
    #[test]
    fn all_latin1_trim_bytes() {
        for b in 0..=255u8 {
            let mut data = *b"LOCATION: x ";
            data[9] = b;
            data[11] = b;
            if b == b'\r' || b == b'\n' { assert_eq!(value(&data), None); }
            else if space(b) { assert_eq!(value(&data), Some(&b"x"[..])); }
            else { assert_eq!(value(&data), Some(&data[9..])); }
        }
    }
}
