use std::{ffi::CString, os::raw::c_char};

extern "C" {
    fn convertit_probe_audio(path: *const c_char, sample_rate: *mut i32,
        channels: *mut i32, duration_us: *mut i64) -> i32;
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AudioInfo {
    pub sample_rate: u32,
    pub channels: u32,
    pub duration_us: Option<u64>,
}

pub fn probe(path: &str) -> Result<AudioInfo, i32> {
    let path = CString::new(path).map_err(|_| -22)?;
    let (mut rate, mut channels, mut duration) = (0, 0, -1);
    let status = unsafe { convertit_probe_audio(path.as_ptr(), &mut rate, &mut channels, &mut duration) };
    if status < 0 { return Err(status); }
    if rate <= 0 || channels <= 0 { return Err(-22); }
    Ok(AudioInfo { sample_rate: rate as u32, channels: channels as u32,
        duration_us: u64::try_from(duration).ok() })
}
