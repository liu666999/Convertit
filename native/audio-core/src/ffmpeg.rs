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

mod mp3 {
    use super::*;
    use std::{fs::OpenOptions, io::{BufWriter, Write}, path::Path, ptr::NonNull};
    extern "C" {
        fn lame_init() -> *mut c_void;
        fn lame_close(g: *mut c_void) -> i32;
        fn lame_set_in_samplerate(g: *mut c_void, rate: i32) -> i32;
        fn lame_set_out_samplerate(g: *mut c_void, rate: i32) -> i32;
        fn lame_set_num_channels(g: *mut c_void, channels: i32) -> i32;
        fn lame_set_brate(g: *mut c_void, bitrate: i32) -> i32;
        fn lame_set_bWriteVbrTag(g: *mut c_void, enabled: i32) -> i32;
        fn lame_init_params(g: *mut c_void) -> i32;
        fn lame_encode_buffer(g: *mut c_void, left: *const i16, right: *const i16,
            frames: i32, out: *mut u8, size: i32) -> i32;
        fn lame_encode_buffer_interleaved(g: *mut c_void, pcm: *const i16,
            frames: i32, out: *mut u8, size: i32) -> i32;
        fn lame_encode_flush(g: *mut c_void, out: *mut u8, size: i32) -> i32;
    }
    struct Encoder(NonNull<c_void>);
    impl Drop for Encoder {
        fn drop(&mut self) { unsafe { lame_close(self.0.as_ptr()); } }
    }
    #[derive(Debug)]
    pub enum Mp3Error {
        InvalidArgument,
        Encoder(i32),
        Decode(DecodeError),
        Io(std::io::Error),
    }
    pub fn encode_mp3(input: &str, output: &Path, rate: u32, channels: u32,
        bitrate: u32, mut keep_going: impl FnMut() -> bool) -> Result<(), Mp3Error> {
        let allowed: &[u32] = match rate {
            32000 | 44100 | 48000 => &[32,40,48,56,64,80,96,112,128,160,192,224,256,320],
            8000 | 11025 | 12000 | 16000 | 22050 | 24000 => &[8,16,24,32,40,48,56,64,80,96,112,128,144,160],
            _ => return Err(Mp3Error::InvalidArgument),
        };
        if !(1..=2).contains(&channels) || !allowed.contains(&bitrate) {
            return Err(Mp3Error::InvalidArgument);
        }
        let enc = Encoder(NonNull::new(unsafe { lame_init() }).ok_or(Mp3Error::Encoder(-1))?);
        let g = enc.0.as_ptr();
        unsafe {
            for status in [lame_set_in_samplerate(g, rate as i32),
                lame_set_out_samplerate(g, rate as i32), lame_set_num_channels(g, channels as i32),
                lame_set_brate(g, bitrate as i32), lame_set_bWriteVbrTag(g, 0), lame_init_params(g)] {
                if status < 0 { return Err(Mp3Error::Encoder(status)); }
            }
        }
        let file = OpenOptions::new().write(true).create_new(true).open(output).map_err(Mp3Error::Io)?;
        let result = (|| {
            let mut writer = BufWriter::new(file);
            let mut buffer = vec![0u8; 16384];
            let mut failure = None;
            let mut frames_written = 0u64;
            let decoded = decode_pcm(input, rate, channels, |pcm| {
                for chunk in pcm.chunks(4096 * channels as usize) {
                    if !keep_going() { return false; }
                    let frames = (chunk.len() / channels as usize) as i32;
                    let n = unsafe {
                        if channels == 1 {
                            lame_encode_buffer(g, chunk.as_ptr(), chunk.as_ptr(), frames,
                                buffer.as_mut_ptr(), buffer.len() as i32)
                        } else {
                            lame_encode_buffer_interleaved(g, chunk.as_ptr(), frames,
                                buffer.as_mut_ptr(), buffer.len() as i32)
                        }
                    };
                    if n < 0 || n as usize > buffer.len() {
                        failure = Some(Mp3Error::Encoder(n)); return false;
                    }
                    if let Err(e) = writer.write_all(&buffer[..n as usize]) {
                        failure = Some(Mp3Error::Io(e)); return false;
                    }
                    frames_written += frames as u64;
                }
                true
            });
            if let Some(error) = failure { return Err(error); }
            decoded.map_err(Mp3Error::Decode)?;
            if frames_written == 0 { return Err(Mp3Error::InvalidArgument); }
            let n = unsafe { lame_encode_flush(g, buffer.as_mut_ptr(), buffer.len() as i32) };
            if n < 0 || n as usize > buffer.len() { return Err(Mp3Error::Encoder(n)); }
            writer.write_all(&buffer[..n as usize]).map_err(Mp3Error::Io)?;
            writer.flush().map_err(Mp3Error::Io)
        })();
        if result.is_err() { let _ = std::fs::remove_file(output); }
        result
    }
}
pub use mp3::{encode_mp3, Mp3Error};
