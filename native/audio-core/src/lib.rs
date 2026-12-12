#[cfg(feature = "silk")]
pub mod silk;

#[repr(i32)]
#[derive(Debug, PartialEq, Eq, Clone, Copy)]
pub enum Codec {
    Unknown = 0,
    TencentSilk = 1,
    Silk = 2,
    AmrNb = 3,
    AmrWb = 4,
}

pub fn detect(header: &[u8]) -> Codec {
    if header.starts_with(b"\x02#!SILK_V3") {
        Codec::TencentSilk
    } else if header.starts_with(b"#!SILK_V3") {
        Codec::Silk
    } else if header.starts_with(b"#!AMR-WB\n") {
        Codec::AmrWb
    } else if header.starts_with(b"#!AMR\n") {
        Codec::AmrNb
    } else {
        Codec::Unknown
    }
}

#[cfg(target_os = "android")]
mod android {
    use super::detect;
    use jni::{objects::{JByteArray, JClass}, sys::jint, JNIEnv};

    #[no_mangle]
    pub extern "system" fn Java_com_nasahacker_convertit_nativecore_AudioCore_detectHeader(
        env: JNIEnv, _class: JClass, header: JByteArray,
    ) -> jint {
        match env.convert_byte_array(header) {
            Ok(bytes) => detect(&bytes) as jint,
            Err(_) => -1,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn recognizes_headers() {
        for (bytes, expected) in [
            (&b"\x02#!SILK_V3\x00"[..], Codec::TencentSilk),
            (&b"#!SILK_V3"[..], Codec::Silk),
            (&b"#!AMR\n"[..], Codec::AmrNb),
            (&b"#!AMR-WB\n"[..], Codec::AmrWb),
        ] {
            assert_eq!(detect(bytes), expected);
        }
    }
    #[test]
    fn rejects_partial_or_unrelated_headers() {
        for bytes in [&b""[..], &b"#!SILK"[..], &b"#!AMR"[..], &b"ID3"[..], &b"RIFF"[..]] {
            assert_eq!(detect(bytes), Codec::Unknown);
        }
    }
}
