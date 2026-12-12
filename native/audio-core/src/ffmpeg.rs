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

use std::{ffi::c_void, panic::{catch_unwind, AssertUnwindSafe}, slice};

extern "C" {
    fn convertit_decode_pcm(path: *const c_char, rate: i32, channels: i32,
        sink: extern "C" fn(*mut c_void, *const i16, i32, i32) -> i32,
        opaque: *mut c_void) -> i32;
}

#[derive(Debug, PartialEq, Eq)]
pub enum DecodeError {
    InvalidArgument,
    Native(i32),
    Interrupted,
    CallbackPanicked,
}

struct Sink<F> {
    callback: F,
    channels: i32,
    error: Option<DecodeError>,
}

extern "C" fn receive<F: FnMut(&[i16]) -> bool>(
    opaque: *mut c_void, pcm: *const i16, frames: i32, channels: i32,
) -> i32 {
    if opaque.is_null() { return 1; }
    let state = unsafe { &mut *opaque.cast::<Sink<F>>() };
    if pcm.is_null() || frames <= 0 || frames > 1048576 || channels != state.channels {
        state.error = Some(DecodeError::InvalidArgument);
        return 1;
    }
    let samples = unsafe { slice::from_raw_parts(pcm, frames as usize * channels as usize) };
    match catch_unwind(AssertUnwindSafe(|| (state.callback)(samples))) {
        Ok(true) => 0,
        Ok(false) => { state.error = Some(DecodeError::Interrupted); 1 }
        Err(_) => { state.error = Some(DecodeError::CallbackPanicked); 1 }
    }
}

/// Synchronously decode interleaved signed 16-bit PCM.
/// Return false from the callback to stop decoding.
pub fn decode_pcm<F: FnMut(&[i16]) -> bool>(
    path: &str, rate: u32, channels: u32, callback: F,
) -> Result<(), DecodeError> {
    if !(8000..=192000).contains(&rate) || !(1..=2).contains(&channels) {
        return Err(DecodeError::InvalidArgument);
    }
    let path = CString::new(path).map_err(|_| DecodeError::InvalidArgument)?;
    let mut state = Sink { callback, channels: channels as i32, error: None };
    let result = unsafe {
        convertit_decode_pcm(path.as_ptr(), rate as i32, channels as i32,
            receive::<F>, (&mut state as *mut Sink<F>).cast())
    };
    if let Some(error) = state.error { return Err(error); }
    if result < 0 { Err(DecodeError::Native(result)) } else { Ok(()) }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn rejects_invalid_parameters() {
        assert_eq!(decode_pcm("missing", 0, 2, |_| true), Err(DecodeError::InvalidArgument));
        assert_eq!(decode_pcm("missing", 48000, 3, |_| true), Err(DecodeError::InvalidArgument));
        assert_eq!(decode_pcm("bad\0path", 48000, 2, |_| true), Err(DecodeError::InvalidArgument));
    }
    #[test]
    fn callback_can_interrupt() {
        let mut state = Sink { callback: |_: &[i16]| false, channels: 1, error: None };
        let samples = [0i16; 2];
        fn invoke<F: FnMut(&[i16]) -> bool>(state: &mut Sink<F>, samples: &[i16]) -> i32 {
            receive::<F>((state as *mut Sink<F>).cast(), samples.as_ptr(), 2, 1)
        }
        assert_eq!(invoke(&mut state, &samples), 1);
        assert_eq!(state.error, Some(DecodeError::Interrupted));
    }
}
