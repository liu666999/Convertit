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
    use std::{fs::OpenOptions, io::{BufWriter, Write, Seek, SeekFrom}, path::Path, ptr::NonNull};
    extern "C" {
        fn lame_init() -> *mut c_void;
        fn lame_close(g: *mut c_void) -> i32;
        fn lame_set_in_samplerate(g: *mut c_void, rate: i32) -> i32;
        fn lame_set_out_samplerate(g: *mut c_void, rate: i32) -> i32;
        fn lame_set_num_channels(g: *mut c_void, channels: i32) -> i32;
        fn lame_set_brate(g: *mut c_void, bitrate: i32) -> i32;
        fn lame_set_VBR(g: *mut c_void, mode: i32) -> i32;
        fn lame_set_VBR_q(g: *mut c_void, quality: i32) -> i32;
        fn lame_set_VBR_mean_bitrate_kbps(g: *mut c_void, bitrate: i32) -> i32;
        fn lame_encode_buffer_ieee_double(g: *mut c_void, left: *const f64, right: *const f64, frames: i32, out: *mut u8, size: i32) -> i32;
        fn lame_encode_buffer_interleaved_ieee_double(g: *mut c_void, pcm: *const f64, frames: i32, out: *mut u8, size: i32) -> i32;
        fn lame_set_bWriteVbrTag(g: *mut c_void, enabled: i32) -> i32;
        fn lame_init_params(g: *mut c_void) -> i32;
        fn lame_get_lametag_frame(g: *const c_void, buffer: *mut u8, size: usize) -> usize;
        fn lame_set_write_id3tag_automatic(g: *mut c_void, enabled: i32);

        fn lame_encode_flush(g: *mut c_void, out: *mut u8, size: i32) -> i32;
    }
    struct Encoder(NonNull<c_void>);
    impl Drop for Encoder {
        fn drop(&mut self) { unsafe { lame_close(self.0.as_ptr()); } }
    }
    #[derive(Debug)]
    pub enum Mp3Error {
        InvalidArgument,
        Metadata(&'static str),
        Encoder(i32),
        Decode(DecodeError),
        Io(std::io::Error),
    }
    #[derive(Clone,Copy,Debug,PartialEq,Eq)]
    pub enum Mp3RateControl { Cbr(u32), Vbr(u8), Abr(u32) }
    pub fn encode_mp3(input: &str, output: &Path, rate: u32, channels: u32,
        bitrate: u32, keep_going: impl FnMut() -> bool) -> Result<(), Mp3Error> {
        encode_mp3_mode(input,output,rate,channels,Mp3RateControl::Cbr(bitrate),ResampleQuality::Standard,keep_going)
    }
    pub fn encode_mp3_mode(input: &str, output: &Path, rate: u32, channels: u32,
        control: Mp3RateControl, quality: ResampleQuality, keep_going: impl FnMut() -> bool) -> Result<(), Mp3Error> {
        encode_mp3_tagged(input,output,rate,channels,control,quality,&[],&[],keep_going)
    }
    fn configured_encoder(rate:u32,channels:u32,control:Mp3RateControl)->Result<Encoder,Mp3Error>{
        let allowed: &[u32] = match rate {
            32000 | 44100 | 48000 => &[32,40,48,56,64,80,96,112,128,160,192,224,256,320],
            8000 | 11025 | 12000 | 16000 | 22050 | 24000 => &[8,16,24,32,40,48,56,64,80,96,112,128,144,160],
            _ => return Err(Mp3Error::InvalidArgument),
        };
        if !(1..=2).contains(&channels) || !match control { Mp3RateControl::Cbr(b)=>allowed.contains(&b), Mp3RateControl::Vbr(q)=>q<=9, Mp3RateControl::Abr(b)=>b>=allowed[0] && b<=*allowed.last().unwrap() } {
            return Err(Mp3Error::InvalidArgument);
        }
        let enc = Encoder(NonNull::new(unsafe { lame_init() }).ok_or(Mp3Error::Encoder(-1))?);
        let g = enc.0.as_ptr();
        unsafe {
            for status in [lame_set_in_samplerate(g, rate as i32),
                lame_set_out_samplerate(g, rate as i32), lame_set_num_channels(g, channels as i32),
                lame_set_bWriteVbrTag(g, 1)] {
                if status < 0 { return Err(Mp3Error::Encoder(status)); }
            }
        }
        unsafe {
            let statuses = match control {
                Mp3RateControl::Cbr(b)=>[lame_set_VBR(g,0),lame_set_brate(g,b as i32)],
                Mp3RateControl::Vbr(q)=>[lame_set_VBR(g,4),lame_set_VBR_q(g,q as i32)],
                Mp3RateControl::Abr(b)=>[lame_set_VBR(g,3),lame_set_VBR_mean_bitrate_kbps(g,b as i32)],
            };
            for status in statuses { if status<0 {return Err(Mp3Error::Encoder(status));} }
            lame_set_write_id3tag_automatic(g,0);
            let status=lame_init_params(g);
            if status<0 {return Err(Mp3Error::Encoder(status));}
        }
        Ok(enc)
    }
    pub fn probe_mp3_capability(rate:u32,channels:u32,control:Mp3RateControl)->Result<(),Mp3Error>{
        configured_encoder(rate,channels,control).map(|_|())
    }
    pub fn encode_mp3_tagged(input: &str, output: &Path, rate: u32, channels: u32,
        control: Mp3RateControl, quality: ResampleQuality, tags: &[MetadataTag], covers: &[CoverArt],
        mut keep_going: impl FnMut() -> bool) -> Result<(), Mp3Error> {
        let id3 = id3v24::build(tags,covers).map_err(Mp3Error::Metadata)?;
        let enc = configured_encoder(rate,channels,control)?;
        let g = enc.0.as_ptr();
        let layout=ChannelLayout::standard(channels).ok_or(Mp3Error::InvalidArgument)?;
        let file = OpenOptions::new().write(true).create_new(true).open(output).map_err(Mp3Error::Io)?;
        let result = (|| {
            let mut writer = BufWriter::new(file);
            writer.write_all(&id3).map_err(Mp3Error::Io)?;
            let audio_offset = writer.stream_position().map_err(Mp3Error::Io)?;
            let mut buffer = vec![0u8; 16384];
            let mut failure = None;
            let mut frames_written = 0u64;
            let decoded = decode_f64_quality(input, rate, layout, quality, |pcm| {
                for chunk in pcm.chunks(4096 * channels as usize) {
                    if !keep_going() { return false; }
                    let frames = (chunk.len() / channels as usize) as i32;
                    let n = unsafe {
                        if channels == 1 {
                            lame_encode_buffer_ieee_double(g, chunk.as_ptr(), chunk.as_ptr(), frames,
                                buffer.as_mut_ptr(), buffer.len() as i32)
                        } else {
                            lame_encode_buffer_interleaved_ieee_double(g, chunk.as_ptr(), frames,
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
            writer.flush().map_err(Mp3Error::Io)?;
            let tag_len = unsafe { lame_get_lametag_frame(g, buffer.as_mut_ptr(), buffer.len()) };
            if tag_len == 0 || tag_len > buffer.len() || tag_len as u64 > writer.stream_position().map_err(Mp3Error::Io)?.saturating_sub(audio_offset) {
                return Err(Mp3Error::Encoder(-1));
            }
            writer.seek(SeekFrom::Start(audio_offset)).map_err(Mp3Error::Io)?;
            writer.write_all(&buffer[..tag_len]).map_err(Mp3Error::Io)?;
            writer.flush().map_err(Mp3Error::Io)
        })();
        if result.is_err() { let _ = std::fs::remove_file(output); }
        result
    }
    pub fn concatenate_mp3(inputs: &[&str], output: &Path, rate: u32, channels: u32,
        control: Mp3RateControl, quality: ResampleQuality, tags: &[MetadataTag], covers: &[CoverArt], gap_frames:u64,
        mut keep_going: impl FnMut() -> bool) -> Result<u64, Mp3Error> {
        if inputs.len()<2 {return Err(Mp3Error::InvalidArgument);}
        if !keep_going(){return Err(Mp3Error::Decode(DecodeError::Interrupted));}
        let id3 = id3v24::build(tags,covers).map_err(Mp3Error::Metadata)?;
        let enc = configured_encoder(rate,channels,control)?;
        let g = enc.0.as_ptr();
        let layout=ChannelLayout::standard(channels).ok_or(Mp3Error::InvalidArgument)?;
        let file = OpenOptions::new().write(true).create_new(true).open(output).map_err(Mp3Error::Io)?;
        let result = (|| {
            let mut writer = BufWriter::new(file);
            writer.write_all(&id3).map_err(Mp3Error::Io)?;
            let audio_offset = writer.stream_position().map_err(Mp3Error::Io)?;
            let mut buffer = vec![0u8; 16384];
            let mut failure = None;
            let mut frames_written = 0u64;
            let decoded = concatenate_pcm(inputs, rate, layout, quality, gap_frames, |pcm| {
                for chunk in pcm.chunks(4096 * channels as usize) {
                    let frames = (chunk.len() / channels as usize) as i32;
                    let n = unsafe {
                        if channels == 1 {
                            lame_encode_buffer_ieee_double(g, chunk.as_ptr(), chunk.as_ptr(), frames,
                                buffer.as_mut_ptr(), buffer.len() as i32)
                        } else {
                            lame_encode_buffer_interleaved_ieee_double(g, chunk.as_ptr(), frames,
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
            }, &mut keep_going);
            if let Some(error) = failure { return Err(error); }
            let total=decoded.map_err(Mp3Error::Decode)?;
            if !keep_going(){return Err(Mp3Error::Decode(DecodeError::Interrupted));}
            if frames_written == 0 { return Err(Mp3Error::InvalidArgument); }
            let n = unsafe { lame_encode_flush(g, buffer.as_mut_ptr(), buffer.len() as i32) };
            if n < 0 || n as usize > buffer.len() { return Err(Mp3Error::Encoder(n)); }
            writer.write_all(&buffer[..n as usize]).map_err(Mp3Error::Io)?;
            writer.flush().map_err(Mp3Error::Io)?;
            let tag_len = unsafe { lame_get_lametag_frame(g, buffer.as_mut_ptr(), buffer.len()) };
            if tag_len == 0 || tag_len > buffer.len() || tag_len as u64 > writer.stream_position().map_err(Mp3Error::Io)?.saturating_sub(audio_offset) {
                return Err(Mp3Error::Encoder(-1));
            }
            writer.seek(SeekFrom::Start(audio_offset)).map_err(Mp3Error::Io)?;
            writer.write_all(&buffer[..tag_len]).map_err(Mp3Error::Io)?;
            writer.flush().map_err(Mp3Error::Io)?;
            Ok(total)
        })();
        if result.is_err() { let _ = std::fs::remove_file(output); }
        result
    }
}
pub use mp3::{concatenate_mp3, encode_mp3, encode_mp3_mode, encode_mp3_tagged, Mp3RateControl, Mp3Error};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum OutputFormat { Mp3, Wav, Flac, Aac, M4a, Ogg, Opus }

#[derive(Debug, Clone, Copy)]
pub struct ConversionOptions {
    pub format: OutputFormat,
    pub sample_rate: u32,
    pub channels: u32,
    pub bitrate_kbps: u32,
}

#[derive(Debug)]
pub enum WavError {
    InsufficientSpace { required: u64, available: u64 },
    InvalidArgument,
    TooLarge,
    Decode(DecodeError),
    Io(std::io::Error),
}

fn wav_header(rate: u32, channels: u32, size: u32) -> [u8; 44] {
    let mut h = [0u8; 44];
    h[..4].copy_from_slice(b"RIFF");
    h[4..8].copy_from_slice(&(size + 36).to_le_bytes());
    h[8..16].copy_from_slice(b"WAVEfmt ");
    h[16..20].copy_from_slice(&16u32.to_le_bytes());
    h[20..22].copy_from_slice(&1u16.to_le_bytes());
    h[22..24].copy_from_slice(&(channels as u16).to_le_bytes());
    h[24..28].copy_from_slice(&rate.to_le_bytes());
    h[28..32].copy_from_slice(&(rate * channels * 2).to_le_bytes());
    h[32..34].copy_from_slice(&((channels * 2) as u16).to_le_bytes());
    h[34..36].copy_from_slice(&16u16.to_le_bytes());
    h[36..40].copy_from_slice(b"data");
    h[40..44].copy_from_slice(&size.to_le_bytes());
    h
}

pub fn encode_wav(input: &str, output: &std::path::Path, rate: u32, channels: u32,
    mut keep_going: impl FnMut() -> bool) -> Result<(), WavError> {
    use std::{fs::OpenOptions, io::{BufWriter, Write, Seek, SeekFrom}};
    if !(8000..=192000).contains(&rate) || !(1..=2).contains(&channels) {
        return Err(WavError::InvalidArgument);
    }
    let file = OpenOptions::new().write(true).create_new(true).open(output).map_err(WavError::Io)?;
    let result = (|| {
        let mut writer = BufWriter::new(file);
        writer.write_all(&wav_header(rate, channels, 0)).map_err(WavError::Io)?;
        let mut size = 0u32;
        let mut failure = None;
        let mut bytes = Vec::with_capacity(8192);
        let decoded = decode_pcm(input, rate, channels, |pcm| {
            if !keep_going() { return false; }
            let next = size.checked_add((pcm.len() * 2) as u32).filter(|n| *n <= u32::MAX - 36);
            let Some(next) = next else { failure = Some(WavError::TooLarge); return false; };
            for chunk in pcm.chunks(4096) {
                bytes.clear();
                for sample in chunk { bytes.extend_from_slice(&sample.to_le_bytes()); }
                if let Err(e) = writer.write_all(&bytes) {
                    failure = Some(WavError::Io(e)); return false;
                }
            }
            size = next;
            true
        });
        if let Some(error) = failure { return Err(error); }
        decoded.map_err(WavError::Decode)?;
        if size == 0 { return Err(WavError::InvalidArgument); }
        writer.seek(SeekFrom::Start(0)).map_err(WavError::Io)?;
        writer.write_all(&wav_header(rate, channels, size)).map_err(WavError::Io)?;
        writer.flush().map_err(WavError::Io)
    })();
    if result.is_err() { let _ = std::fs::remove_file(output); }
    result
}

#[cfg(test)]
mod wav_tests {
    use super::*;
    #[test]
    fn stereo_header() {
        let h = wav_header(48000, 2, 192000);
        assert_eq!(&h[..4], b"RIFF");
        assert_eq!(u32::from_le_bytes(h[4..8].try_into().unwrap()), 192036);
        assert_eq!(u32::from_le_bytes(h[28..32].try_into().unwrap()), 192000);
        assert_eq!(u16::from_le_bytes(h[32..34].try_into().unwrap()), 4);
        assert_eq!(u32::from_le_bytes(h[40..44].try_into().unwrap()), 192000);
    }
}

extern "C" {

}
struct FloatSink<F> { callback: F, channels: i32, error: Option<DecodeError> }
extern "C" fn receive_f64<F: FnMut(&[f64]) -> bool>(
    opaque: *mut c_void, pcm: *const f64, frames: i32, channels: i32) -> i32 {
    if opaque.is_null() { return 1; }
    let s = unsafe { &mut *opaque.cast::<FloatSink<F>>() };
    if pcm.is_null() || frames <= 0 || frames > 1048576 || channels != s.channels {
        s.error = Some(DecodeError::InvalidArgument); return 1;
    }
    let data = unsafe { slice::from_raw_parts(pcm, frames as usize * channels as usize) };
    match catch_unwind(AssertUnwindSafe(|| (s.callback)(data))) {
        Ok(true) => 0,
        Ok(false) => { s.error = Some(DecodeError::Interrupted); 1 }
        Err(_) => { s.error = Some(DecodeError::CallbackPanicked); 1 }
    }
}
extern "C" {
    fn convertit_decode_f64_quality(path: *const c_char, rate: i32, channels: i32, mask: u64, quality: i32,
        sink: extern "C" fn(*mut c_void, *const f64, i32, i32) -> i32, opaque: *mut c_void) -> i32;
}
pub fn decode_f64<F: FnMut(&[f64]) -> bool>(path: &str, rate: u32, channels: u32,
    callback: F) -> Result<(), DecodeError> {
    decode_f64_layout(path, rate, ChannelLayout::standard(channels).ok_or(DecodeError::InvalidArgument)?, callback)
}
#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum ResampleQuality { Fast = 0, #[default] Standard = 1, High = 2, Ultra = 3 }

pub fn decode_f64_layout<F: FnMut(&[f64]) -> bool>(path: &str, rate: u32, layout: ChannelLayout,
    callback: F) -> Result<(), DecodeError> {
    decode_f64_quality(path, rate, layout, ResampleQuality::Standard, callback)
}
pub fn decode_f64_quality<F: FnMut(&[f64]) -> bool>(path: &str, rate: u32, layout: ChannelLayout,
    quality: ResampleQuality, callback: F) -> Result<(), DecodeError> {
    let channels = layout.channels();
    if ChannelLayout::from_mask(u64::from(layout.mask)).is_none() { return Err(DecodeError::InvalidArgument); }
    if !(8000..=768000).contains(&rate) || !(1..=8).contains(&channels) {
        return Err(DecodeError::InvalidArgument);
    }
    let path = CString::new(path).map_err(|_| DecodeError::InvalidArgument)?;
    let mut callback=callback;
    let callback=|pcm:&[f64]|{
        let ok=callback(pcm);
        if ok { record_progress_frames((pcm.len()/channels as usize) as u64,rate); }
        ok
    };
    fn run<F:FnMut(&[f64])->bool>(path:&CString,rate:u32,channels:u32,layout:ChannelLayout,quality:ResampleQuality,callback:F)->Result<(),DecodeError>{
    let mut s = FloatSink { callback, channels: channels as i32, error: None };
    let ret = unsafe { convertit_decode_f64_quality(path.as_ptr(), rate as i32, channels as i32, u64::from(layout.mask), quality as i32,
        receive_f64::<F>, (&mut s as *mut FloatSink<F>).cast()) };
    if let Some(e) = s.error { return Err(e); }
    if ret < 0 { Err(DecodeError::Native(ret)) } else { Ok(()) }
    }
    run(&path,rate,channels,layout,quality,callback)
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum WavDepth { U8, I16, I24, I32, F32, F64 }
impl WavDepth {
    fn bits(self) -> u16 {
        match self { Self::U8=>8, Self::I16=>16, Self::I24=>24,
            Self::I32|Self::F32=>32, Self::F64=>64 }
    }
    fn float(self) -> bool { matches!(self, Self::F32|Self::F64) }
    fn append(self, x: f64, b: &mut Vec<u8>) {
        let integer = |bits: u32| {
            let scale = (1u64 << (bits-1)) as f64;
            (x * scale).round().clamp(-scale, scale-1.0) as i64
        };
        match self {
            Self::U8 => b.push((integer(8)+128) as u8),
            Self::I16 => b.extend_from_slice(&(integer(16) as i16).to_le_bytes()),
            Self::I24 => b.extend_from_slice(&(integer(24) as i32).to_le_bytes()[..3]),
            Self::I32 => b.extend_from_slice(&(integer(32) as i32).to_le_bytes()),
            Self::F32 => b.extend_from_slice(&(x as f32).to_le_bytes()),
            Self::F64 => b.extend_from_slice(&x.to_le_bytes()),
        }
    }
}
#[cfg(test)]
fn precision_header(rate: u32, channels: u32, depth: WavDepth, size: u64) -> Vec<u8> {
    precision_layout_header(rate, ChannelLayout::standard(channels).expect("validated channels"), depth, size)
}
fn precision_layout_header(rate: u32, layout: ChannelLayout, depth: WavDepth, size: u64) -> Vec<u8> {
    let channels = layout.channels();
    let extensible = channels > 2 || layout.mask != CHANNEL_MASKS[channels as usize];
    let align = channels * u32::from(depth.bits()) / 8;
    let frames = size / u64::from(align);
    let header_len = if extensible { if depth.float() {116} else {104} } else { precision_header_len(channels, depth) };
    let riff_size = header_len - 8 + size + (size & 1);
    let rf64 = riff_size > u32::MAX as u64;
    let mut h = Vec::new();
    h.extend_from_slice(if rf64 { b"RF64" } else { b"RIFF" });
    h.extend_from_slice(&(if rf64 { u32::MAX } else { riff_size as u32 }).to_le_bytes());
    h.extend_from_slice(b"WAVE");
    h.extend_from_slice(if rf64 { b"ds64" } else { b"JUNK" });
    h.extend_from_slice(&28u32.to_le_bytes());
    for n in [riff_size, size, frames] {
        h.extend_from_slice(&(if rf64 { n } else { 0 }).to_le_bytes());
    }
    h.extend_from_slice(&0u32.to_le_bytes());
    h.extend_from_slice(b"fmt ");
    h.extend_from_slice(&(if extensible {40u32} else if depth.float() {18u32} else {16u32}).to_le_bytes());
    h.extend_from_slice(&(if extensible {0xfffeu16} else if depth.float() {3u16} else {1u16}).to_le_bytes());
    h.extend_from_slice(&(channels as u16).to_le_bytes());
    h.extend_from_slice(&rate.to_le_bytes());
    h.extend_from_slice(&(rate * align).to_le_bytes());
    h.extend_from_slice(&(align as u16).to_le_bytes());
    h.extend_from_slice(&depth.bits().to_le_bytes());
    if extensible {
        h.extend_from_slice(&22u16.to_le_bytes());
        h.extend_from_slice(&depth.bits().to_le_bytes());
        h.extend_from_slice(&layout.mask.to_le_bytes());
        h.extend_from_slice(&(if depth.float() {3u32} else {1u32}).to_le_bytes());
        h.extend_from_slice(&[0,0,16,0,128,0,0,170,0,56,155,113]);
    } else if depth.float() {
        h.extend_from_slice(&0u16.to_le_bytes());
    }
    if depth.float() {
        h.extend_from_slice(b"fact");
        h.extend_from_slice(&4u32.to_le_bytes());
        h.extend_from_slice(&(frames.min(u32::MAX as u64) as u32).to_le_bytes());
    }
    h.extend_from_slice(b"data");
    h.extend_from_slice(&(if rf64 {u32::MAX} else {size as u32}).to_le_bytes());
    h
}
pub fn encode_precision_wav(input: &str, output: &std::path::Path, rate: u32,
    channels: u32, depth: WavDepth, keep_going: impl FnMut() -> bool) -> Result<(), WavError> {
    encode_precision_wav_dither(input, output, rate, channels, depth, Dither::Off, keep_going)
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Dither { Off, Tpdf { seed: u64 }, Auto { seed: u64 } }

struct Noise(u64);
impl Noise {
    fn uniform(&mut self) -> f64 {
        self.0 ^= self.0 >> 12;
        self.0 ^= self.0 << 25;
        self.0 ^= self.0 >> 27;
        ((self.0.wrapping_mul(2685821657736338717) >> 11) as f64) / 9007199254740992.0
    }
    fn tpdf(&mut self, bits: u16) -> f64 {
        (self.uniform() - self.uniform()) / ((1u64 << (bits - 1)) as f64)
    }
}

pub fn encode_precision_wav_dither(input: &str, output: &std::path::Path, rate: u32,
    channels: u32, depth: WavDepth, dither: Dither, keep_going: impl FnMut() -> bool) -> Result<(), WavError> {
    let layout = ChannelLayout::standard(channels).ok_or(WavError::InvalidArgument)?;
    encode_layout_wav(input, output, rate, layout, depth, dither, keep_going)
}
pub fn encode_layout_wav(input: &str, output: &std::path::Path, rate: u32,
    layout: ChannelLayout, depth: WavDepth, dither: Dither, keep_going: impl FnMut() -> bool) -> Result<(), WavError> {
    encode_quality_wav(input, output, rate, layout, depth, dither, ResampleQuality::Standard, keep_going)
}
pub fn encode_quality_wav(input: &str, output: &std::path::Path, rate: u32,
    layout: ChannelLayout, depth: WavDepth, dither: Dither, quality: ResampleQuality,
    keep_going: impl FnMut() -> bool) -> Result<(), WavError> {
    encode_quality_wav_tagged(input,output,rate,layout,depth,dither,quality,&[],&[],keep_going)
}
pub fn encode_quality_wav_tagged(input:&str,output:&std::path::Path,rate:u32,layout:ChannelLayout,depth:WavDepth,dither:Dither,quality:ResampleQuality,tags:&[MetadataTag],covers:&[CoverArt],
    mut keep_going:impl FnMut()->bool)->Result<(),WavError>{
    let metadata=wav_metadata_chunks(tags,covers)?;
    use std::{fs::OpenOptions, io::{BufWriter, Write, Seek, SeekFrom}};
    let channels = layout.channels();
    if ChannelLayout::from_mask(u64::from(layout.mask)).is_none() { return Err(WavError::InvalidArgument); }
    if !(8000..=768000).contains(&rate) || !(1..=8).contains(&channels) {
        return Err(WavError::InvalidArgument);
    }
    let source = probe_source(input).map_err(|e| WavError::Decode(DecodeError::Native(e)))?;
    let parent = output.parent().filter(|p| !p.as_os_str().is_empty()).unwrap_or(std::path::Path::new("."));
    let estimate = source.audio.duration_us.and_then(|us| estimate_layout_duration(us, rate, layout, depth));
    check_space(parent, estimate.unwrap_or(128).checked_add(metadata.len() as u64).ok_or(WavError::TooLarge)?)?;
    let dither = match dither {
        Dither::Auto { seed } if !depth.float() => {
            resolve_dither(&source, rate, layout, depth, seed)
        }
        Dither::Auto { .. } => Dither::Off,
        other => other,
    };
    let file = OpenOptions::new().write(true).create_new(true).open(output).map_err(WavError::Io)?;
    let result = (|| {
        let mut w = BufWriter::new(file);
        w.write_all(&precision_layout_header(rate, layout, depth, 0)).map_err(WavError::Io)?;
        let mut size = 0u64;
        let mut next_check = 0u64;
        let mut error = None;
        let mut bytes = Vec::with_capacity(32768);
        let mut noise = match dither { Dither::Tpdf { seed } if !depth.float() => Some(Noise(if seed == 0 { 1 } else { seed })), _ => None };
        let decoded = decode_f64_quality(input, rate, layout, quality, |pcm| {
            for chunk in pcm.chunks(4096) {
                if !keep_going() { return false; }
                bytes.clear();
                for &x in chunk {
                    let x = if let Some(n) = noise.as_mut() { x + n.tpdf(depth.bits()) } else { x };
                    depth.append(x, &mut bytes);
                }
                let Some(next) = size.checked_add(bytes.len() as u64).filter(|n| *n <= u64::MAX-128-metadata.len() as u64) else {
                    error = Some(WavError::TooLarge); return false;
                };
                if size >= next_check {
                    if let Err(e) = check_space(parent, bytes.len() as u64 + 128) { error = Some(e); return false; }
                    next_check = size.saturating_add(1024 * 1024);
                }
                if let Err(e) = w.write_all(&bytes) { error = Some(WavError::Io(e)); return false; }
                size = next;
            }
            true
        });
        if let Some(e) = error { return Err(e); }
        decoded.map_err(WavError::Decode)?;
        if size == 0 { return Err(WavError::InvalidArgument); }
        if size & 1 != 0 { w.write_all(&[0]).map_err(WavError::Io)?; }
        if !keep_going(){return Err(WavError::Decode(DecodeError::Interrupted));}
        check_space(parent,metadata.len() as u64)?;
        w.write_all(&metadata).map_err(WavError::Io)?;
        w.seek(SeekFrom::Start(0)).map_err(WavError::Io)?;
        w.write_all(&wav_header_with_metadata(rate,layout,depth,size,metadata.len() as u64)?).map_err(WavError::Io)?;
        w.flush().map_err(WavError::Io)
    })();
    if result.is_err() { let _ = std::fs::remove_file(output); }
    result
}
#[cfg(test)]
mod precision_tests {
    use super::*;
    #[test]
    fn headers_and_rf64() {
        for depth in [WavDepth::U8,WavDepth::I16,WavDepth::I24,WavDepth::I32,WavDepth::F32,WavDepth::F64] {
            let h = precision_header(96000, 2, depth, 0);
            assert_eq!(h.len(), if depth.float() {94} else {80});
            assert_eq!(&h[..4], b"RIFF");
            let h = precision_header(96000, 2, depth, 1u64<<32);
            assert_eq!(&h[..4], b"RF64");
            assert_eq!(&h[12..16], b"ds64");
            assert_eq!(u64::from_le_bytes(h[28..36].try_into().unwrap()), 1u64<<32);
        }
    }
    #[test]
    fn float_headroom_and_integer_clipping() {
        let mut b = Vec::new();
        WavDepth::F64.append(1.5, &mut b);
        assert_eq!(f64::from_le_bytes(b.try_into().unwrap()), 1.5);
        let mut b = Vec::new();
        WavDepth::I24.append(1.5, &mut b);
        assert_eq!(b, [255,255,127]);
    }
}

pub fn estimate_wav_bytes(frames: u64, channels: u32, depth: WavDepth) -> Option<u64> {
    if !(1..=8).contains(&channels) { return None; }
    let data = frames.checked_mul(u64::from(channels) * u64::from(depth.bits()/8))?;
    data.checked_add(data & 1)?.checked_add(precision_header_len(channels, depth))
}

#[cfg(test)]
mod dither_tests {
    use super::*;
    #[test]
    fn tpdf_is_bounded_and_centered() {
        let mut n = Noise(42);
        let mut sum = 0.0;
        for _ in 0..100000 {
            let x = n.tpdf(16) * 32768.0;
            assert!(x.abs() <= 1.0);
            sum += x;
        }
        assert!((sum / 100000.0).abs() < 0.01);
    }
    #[test]
    fn estimate_large_file() {
        assert_eq!(estimate_wav_bytes(96000*7200, 2, WavDepth::F64), Some(11059200094));
        assert_eq!(estimate_wav_bytes(u64::MAX, 2, WavDepth::F64), None);
        assert_eq!(estimate_wav_bytes(1, 1, WavDepth::U8), Some(82));
    }
}

extern "C" {
    fn convertit_probe_layout(path: *const c_char, rate: *mut i32, channels: *mut i32,
        duration: *mut i64, bits: *mut i32, kind: *mut i32, mask: *mut u64) -> i32;
}
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SourceInfo {
    pub audio: AudioInfo,
    pub depth: Option<WavDepth>,
    pub source_bits: Option<u32>,
    pub channel_mask: Option<u64>,
}
pub fn probe_source(path: &str) -> Result<SourceInfo, i32> {
    let path = CString::new(path).map_err(|_| -22)?;
    let (mut rate, mut channels, mut duration, mut bits, mut kind) = (0,0,-1,0,0);
    let mut mask = 0u64;
    let ret = unsafe { convertit_probe_layout(path.as_ptr(), &mut rate, &mut channels,
        &mut duration, &mut bits, &mut kind, &mut mask) };
    if ret < 0 { return Err(ret); }
    if rate <= 0 || channels <= 0 { return Err(-22); }
    let depth = match (kind,bits) {
        (1,8)=>Some(WavDepth::U8), (1,16)=>Some(WavDepth::I16),
        (1,24)=>Some(WavDepth::I24), (1,32)=>Some(WavDepth::I32),
        (2,32)=>Some(WavDepth::F32), (2,64)=>Some(WavDepth::F64), _=>None
    };
    Ok(SourceInfo { audio: AudioInfo { sample_rate: rate as u32, channels: channels as u32,
        duration_us: u64::try_from(duration).ok() }, depth,
        source_bits: if bits > 0 {Some(bits as u32)} else {None},
        channel_mask: if mask != 0 && mask.count_ones() == channels as u32 {Some(mask)} else {None} })
}
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct WavOptions {
    pub sample_rate: Option<u32>,
    pub channels: Option<u32>,
    pub depth: Option<WavDepth>,
}
impl WavOptions {
    pub fn resolve(self, source: &SourceInfo) -> Result<(u32,u32,WavDepth), WavError> {
        let rate = self.sample_rate.unwrap_or(source.audio.sample_rate);
        let channels = self.channels.unwrap_or(source.audio.channels);
        let depth = self.depth.or(source.depth).ok_or(WavError::InvalidArgument)?;
        if !(8000..=768000).contains(&rate) || !(1..=8).contains(&channels) {
            return Err(WavError::InvalidArgument);
        }
        Ok((rate,channels,depth))
    }
}
#[cfg(test)]
mod source_tests {
    use super::*;
    #[test]
    fn preserve_known_source() {
        let source = SourceInfo { audio: AudioInfo {sample_rate:96000,channels:2,duration_us:None},
            depth:Some(WavDepth::F64),source_bits:Some(64),channel_mask:Some(3) };
        let options = WavOptions {sample_rate:None,channels:None,depth:None};
        assert_eq!(options.resolve(&source).unwrap(),(96000,2,WavDepth::F64));
        let unknown = SourceInfo {depth:None,source_bits:None,..source};
        assert!(options.resolve(&unknown).is_err());
    }
}

const CHANNEL_MASKS: [u32;9] = [0,4,3,0xb,0x33,0x607,0x60f,0x70f,0x63f];
fn precision_header_len(channels: u32, depth: WavDepth) -> u64 {
    if channels > 2 { if depth.float() {116} else {104} }
    else if depth.float() {94} else {80}
}
#[cfg(test)]
mod surround_tests {
    use super::*;
    #[test]
    fn extensible_surround_header() {
        for channels in 3..=8 {
            for depth in [WavDepth::I24,WavDepth::F64] {
                let h = precision_header(96000,channels,depth,0);
                assert_eq!(h.len() as u64,precision_header_len(channels,depth));
                assert_eq!(u16::from_le_bytes(h[56..58].try_into().unwrap()),0xfffe);
                assert_eq!(u32::from_le_bytes(h[76..80].try_into().unwrap()),CHANNEL_MASKS[channels as usize]);
                assert_eq!(CHANNEL_MASKS[channels as usize].count_ones(),channels);
            }
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ChannelLayout { pub mask: u32 }
impl ChannelLayout {
    pub fn from_mask(mask: u64) -> Option<Self> {
        // WAVE_FORMAT_EXTENSIBLE standard speaker positions, up to eight channels.
        if mask == 0 || mask & !0x3ffff != 0 || mask.count_ones() > 8 { return None; }
        Some(Self { mask: mask as u32 })
    }
    pub fn standard(channels: u32) -> Option<Self> {
        Self::from_mask(u64::from(*CHANNEL_MASKS.get(channels as usize)?))
    }
    pub fn channels(self) -> u32 { self.mask.count_ones() }
    pub fn preserve(source: &SourceInfo) -> Option<Self> {
        let layout = Self::from_mask(source.channel_mask?)?;
        if layout.channels() == source.audio.channels { Some(layout) } else { None }
    }
}
#[cfg(test)]
mod layout_tests {
    use super::*;
    #[test]
    fn distinguish_surround_layouts() {
        let rear = ChannelLayout::from_mask(0x3f).unwrap();
        let side = ChannelLayout::from_mask(0x60f).unwrap();
        assert_eq!(rear.channels(),6);
        assert_eq!(side.channels(),6);
        assert_ne!(rear,side);
        assert!(ChannelLayout::from_mask(1u64<<40).is_none());
    }
}

#[cfg(test)]
mod explicit_layout_tests {
    use super::*;
    #[test]
    fn rear_and_side_headers() {
        for mask in [0x3f,0x60f,0x30] {
            let layout = ChannelLayout::from_mask(mask).unwrap();
            let h = precision_layout_header(48000,layout,WavDepth::I24,0);
            assert_eq!(h.len(),104);
            assert_eq!(u32::from_le_bytes(h[76..80].try_into().unwrap()),mask as u32);
        }
    }
}

pub fn resolve_dither(source: &SourceInfo, rate: u32, layout: ChannelLayout,
    depth: WavDepth, seed: u64) -> Dither {
    if depth.float() { return Dither::Off; }
    let unchanged = source.audio.sample_rate == rate
        && source.audio.channels == layout.channels()
        && source.channel_mask == Some(u64::from(layout.mask));
    let exact_integer = source.depth.map(|d| !d.float() && d.bits() <= depth.bits()).unwrap_or(false);
    if unchanged && exact_integer { Dither::Off } else { Dither::Tpdf { seed } }
}
#[cfg(test)]
mod auto_dither_tests {
    use super::*;
    #[test]
    fn quantization_policy() {
        let source = SourceInfo { audio: AudioInfo {sample_rate:48000,channels:2,duration_us:None},
            depth:Some(WavDepth::I24),source_bits:Some(24),channel_mask:Some(3) };
        let layout = ChannelLayout::standard(2).unwrap();
        assert_eq!(resolve_dither(&source,48000,layout,WavDepth::I24,42),Dither::Off);
        assert_eq!(resolve_dither(&source,48000,layout,WavDepth::I32,42),Dither::Off);
        assert_eq!(resolve_dither(&source,48000,layout,WavDepth::I16,42),Dither::Tpdf{seed:42});
        assert_eq!(resolve_dither(&source,44100,layout,WavDepth::I24,42),Dither::Tpdf{seed:42});
        assert_eq!(resolve_dither(&source,44100,layout,WavDepth::F32,42),Dither::Off);
        let unknown = SourceInfo {depth:None,source_bits:None,..source};
        assert_eq!(resolve_dither(&unknown,48000,layout,WavDepth::I16,42),Dither::Tpdf{seed:42});
    }
}

pub fn estimate_layout_duration(us: u64, rate: u32, layout: ChannelLayout, depth: WavDepth) -> Option<u64> {
    ChannelLayout::from_mask(u64::from(layout.mask))?;
    if !(8000..=768000).contains(&rate) { return None; }
    let frames = u64::try_from((u128::from(us)*u128::from(rate)+999999)/1000000).ok()?;
    let data = frames.checked_mul(u64::from(layout.channels()) * u64::from(depth.bits()/8))?;
    data.checked_add(data & 1)?.checked_add(precision_layout_header(rate,layout,depth,0).len() as u64)
}
#[cfg(unix)]
fn check_space(path: &std::path::Path, required: u64) -> Result<(), WavError> {
    use std::os::unix::ffi::OsStrExt;
    extern "C" { fn convertit_available_bytes(path: *const c_char, available: *mut u64) -> i32; }
    let path = CString::new(path.as_os_str().as_bytes()).map_err(|_| WavError::InvalidArgument)?;
    let mut available = 0;
    let status = unsafe { convertit_available_bytes(path.as_ptr(), &mut available) };
    if status != 0 { return Err(WavError::Io(std::io::Error::from_raw_os_error(status))); }
    if available < required { return Err(WavError::InsufficientSpace {required,available}); }
    Ok(())
}
#[cfg(not(unix))]
fn check_space(_: &std::path::Path, _: u64) -> Result<(), WavError> { Ok(()) }
#[cfg(test)]
mod space_tests {
    use super::*;
    #[test]
    fn estimate_duration_and_custom_header() {
        let layout = ChannelLayout::from_mask(0x30).unwrap();
        assert_eq!(estimate_layout_duration(1000000,48000,layout,WavDepth::I24),Some(288104));
        assert_eq!(estimate_layout_duration(u64::MAX,768000,ChannelLayout::standard(8).unwrap(),WavDepth::F64),None);
    }
}

#[derive(Clone, Copy)]
pub struct PrecisionWavOptions {
    pub sample_rate: Option<u32>,
    pub layout: Option<ChannelLayout>,
    pub depth: Option<WavDepth>,
    pub quality: ResampleQuality,
    pub dither: Dither,
}
impl PrecisionWavOptions {
    pub fn resolve(&self, source: &SourceInfo) -> Result<(u32, ChannelLayout, WavDepth), WavError> {
        let rate = self.sample_rate.unwrap_or(source.audio.sample_rate);
        let layout = self.layout.or_else(|| ChannelLayout::preserve(source)).ok_or(WavError::InvalidArgument)?;
        let depth = self.depth.or(source.depth).ok_or(WavError::InvalidArgument)?;
        if !(8000..=768000).contains(&rate) || ChannelLayout::from_mask(u64::from(layout.mask)).is_none() {
            return Err(WavError::InvalidArgument);
        }
        Ok((rate, layout, depth))
    }
    pub fn estimate(&self, source: &SourceInfo) -> Result<Option<u64>, WavError> {
        let (rate, layout, depth) = self.resolve(source)?;
        match source.audio.duration_us {
            Some(us) => estimate_layout_duration(us,rate,layout,depth).map(Some).ok_or(WavError::TooLarge),
            None => Ok(None),
        }
    }
}
pub fn convert_precision_wav(input: &str, output: &std::path::Path,
    options: PrecisionWavOptions, keep_going: impl FnMut() -> bool) -> Result<(), WavError> {
    let source = probe_source(input).map_err(|e| WavError::Decode(DecodeError::Native(e)))?;
    let (rate,layout,depth) = options.resolve(&source)?;
    options.estimate(&source)?;
    encode_quality_wav(input,output,rate,layout,depth,options.dither,options.quality,keep_going)
}
#[cfg(test)]
mod unified_wav_tests {
    use super::*;
    #[test]
    fn preserve_rear_layout_and_reject_unknown() {
        let source = SourceInfo { audio: AudioInfo {sample_rate:48000,channels:6,duration_us:Some(1000000)},
            depth:Some(WavDepth::I24),source_bits:Some(24),channel_mask:Some(0x3f) };
        let options = PrecisionWavOptions {sample_rate:None,layout:None,depth:None,
            quality:ResampleQuality::Standard,dither:Dither::Off};
        assert_eq!(options.resolve(&source).unwrap().1.mask,0x3f);
        assert_eq!(options.estimate(&source).unwrap(),Some(864104));
        let unknown = SourceInfo {channel_mask:None,..source};
        assert!(options.resolve(&unknown).is_err());
    }
}

extern "C" {

    fn convertit_flac_write(enc: *mut c_void, pcm: *const i32, frames: i32) -> i32;
    fn convertit_encoder_finish(enc: *mut c_void) -> i32;
    fn convertit_encoder_free(enc: *mut c_void);
}
struct FlacEncoder(*mut c_void);
impl Drop for FlacEncoder {
    fn drop(&mut self) { unsafe { convertit_encoder_free(self.0) }; }
}
#[derive(Clone, Copy)]
pub struct FlacOptions {
    pub sample_rate: Option<u32>,
    pub layout: Option<ChannelLayout>,
    pub depth: Option<WavDepth>,
    pub compression: u8,
    pub quality: ResampleQuality,
    pub dither: Dither,
}
fn flac_quantize(x: f64, bits: u16) -> i32 {
    let scale = (1u64 << (bits-1)) as f64;
    let q = (x*scale).round().clamp(-scale,scale-1.0) as i64;
    (q << (32-bits)) as i32
}
pub fn encode_precision_flac(input: &str, output: &std::path::Path,
    options: FlacOptions, keep_going: impl FnMut() -> bool) -> Result<(), WavError> {
    encode_flac_tagged(input,output,options,&[],keep_going)
}
pub fn encode_flac_tagged(input:&str,output:&std::path::Path,options:FlacOptions,tags:&[MetadataTag],
    keep_going:impl FnMut()->bool)->Result<(),WavError>{
    encode_flac_with_covers(input,output,options,tags,&[],keep_going)
}
pub fn encode_flac_with_covers(input:&str,output:&std::path::Path,options:FlacOptions,tags:&[MetadataTag],covers:&[CoverArt],
    mut keep_going:impl FnMut()->bool)->Result<(),WavError>{
    let pictures=native_covers(covers)?;
    let native_tags=NativeTags::new(tags)?;
    let source = probe_source(input).map_err(|e| WavError::Decode(DecodeError::Native(e)))?;
    let rate = options.sample_rate.unwrap_or(source.audio.sample_rate);
    let layout = options.layout.or_else(|| ChannelLayout::preserve(&source)).ok_or(WavError::InvalidArgument)?;
    let depth = options.depth.or(source.depth).ok_or(WavError::InvalidArgument)?;
    if !matches!(depth,WavDepth::U8|WavDepth::I16|WavDepth::I24|WavDepth::I32) || !(8000..=655350).contains(&rate)
        || options.compression > 8 || ChannelLayout::from_mask(u64::from(layout.mask)).is_none() {
        return Err(WavError::InvalidArgument);
    }
    probe_flac_capability(rate,layout,depth,options.compression).map_err(WavError::Decode)?;
    let channels = layout.channels() as usize;
    let path = CString::new(output.to_str().ok_or(WavError::InvalidArgument)?).map_err(|_| WavError::InvalidArgument)?;
    let parent = output.parent().filter(|p| !p.as_os_str().is_empty()).unwrap_or(std::path::Path::new("."));
    check_space(parent,65536)?;
    // Reserve the destination exclusively before passing its path to the muxer.
    drop(std::fs::OpenOptions::new().write(true).create_new(true).open(output).map_err(WavError::Io)?);
    let result = (|| {
        let mut ptr = std::ptr::null_mut();
        let status = unsafe { convertit_flac_open_with_covers(&mut ptr,path.as_ptr(),rate as i32,channels as i32,
            depth.bits() as i32,u64::from(layout.mask),options.compression as i32,native_tags.keys.as_ptr(),native_tags.values.as_ptr(),native_tags.keys.len() as i32,pictures.as_ptr(),pictures.len() as i32) };
        if status < 0 { return Err(WavError::Decode(DecodeError::Native(status))); }
        if ptr.is_null() { return Err(WavError::InvalidArgument); }
        let encoder = FlacEncoder(ptr);
        let dither = match options.dither {
            Dither::Auto {seed} => resolve_dither(&source,rate,layout,depth,seed),
            other => other,
        };
        let mut noise = match dither { Dither::Tpdf{seed} => Some(Noise(seed.max(1))), _ => None };
        let mut pcm = Vec::with_capacity(4096*channels);
        let mut error = None;
        let mut samples_since_check = 0usize;
        let decoded = decode_f64_quality(input,rate,layout,options.quality,|samples| {
            for chunk in samples.chunks(4096*channels) {
                if !keep_going() { return false; }
                if chunk.len()%channels != 0 { error=Some(WavError::InvalidArgument); return false; }
                if samples_since_check == 0 || samples_since_check >= 262144 {
                    if let Err(e)=check_space(parent,65536) {error=Some(e);return false;}
                    samples_since_check=0;
                }
                samples_since_check+=chunk.len();
                pcm.clear();
                pcm.extend(chunk.iter().map(|&x| {
                    let x = if let Some(n)=noise.as_mut() {x+n.tpdf(depth.bits())} else {x};
                    flac_quantize(x,depth.bits())
                }));
                let ret=unsafe {convertit_flac_write(encoder.0,pcm.as_ptr(),(pcm.len()/channels) as i32)};
                if ret<0 {error=Some(WavError::Decode(DecodeError::Native(ret)));return false;}
            }
            true
        });
        if let Some(e)=error {return Err(e);}
        decoded.map_err(WavError::Decode)?;
        let ret=unsafe {convertit_encoder_finish(encoder.0)};
        if ret<0 {return Err(WavError::Decode(DecodeError::Native(ret)));}
        Ok(())
    })();
    if result.is_err() {let _=std::fs::remove_file(output);}
    result
}
#[cfg(test)]
mod flac_precision_tests {
    use super::*;
    #[test]
    fn left_aligned_quantization() {
        assert_eq!(flac_quantize(-1.0,24),i32::MIN);
        assert_eq!(flac_quantize(1.0,24),0x7fffff00);
        assert_eq!(flac_quantize(1.0/8388608.0,24),256);
        assert_eq!(flac_quantize(1.0,16),0x7fff0000);
        assert_eq!(flac_quantize(1.0,32),i32::MAX);
        assert_eq!(flac_quantize(-1.0,8),i32::MIN);
    }
}

extern "C" {
    fn convertit_flac_capability(rate: i32, mask: u64, bits: i32, compression: i32) -> i32;
}
pub fn probe_flac_capability(rate: u32, layout: ChannelLayout, depth: WavDepth,
    compression: u8) -> Result<(), DecodeError> {
    if depth.float() || !(8000..=655350).contains(&rate) || compression > 8
        || ChannelLayout::from_mask(u64::from(layout.mask)).is_none() {
        return Err(DecodeError::InvalidArgument);
    }
    let ret = unsafe { convertit_flac_capability(rate as i32,u64::from(layout.mask),
        depth.bits() as i32,compression as i32) };
    if ret < 0 { Err(DecodeError::Native(ret)) } else { Ok(()) }
}
pub fn supported_flac_depths(rate: u32, layout: ChannelLayout, compression: u8) -> Vec<WavDepth> {
    [WavDepth::U8,WavDepth::I16,WavDepth::I24,WavDepth::I32].into_iter()
        .filter(|&depth| probe_flac_capability(rate,layout,depth,compression).is_ok()).collect()
}

extern "C" {
    fn convertit_lossy_capability(format: i32, rate: i32, channels: i32, bitrate: i32) -> i32;

    fn convertit_lossy_write_f64(enc: *mut c_void, pcm: *const f64, frames: i32) -> i32;
}
#[derive(Clone, Copy)]
pub struct LossyOptions {
    pub format: OutputFormat,
    pub sample_rate: u32,
    pub channels: u32,
    pub bitrate_kbps: u32,
    pub quality: ResampleQuality,
}
impl LossyOptions {
    fn native_params(self) -> Result<(i32,i32),DecodeError> {
        let format = match self.format {
            OutputFormat::Aac=>1, OutputFormat::M4a=>2,
            OutputFormat::Ogg=>3, OutputFormat::Opus=>4,
            _=>return Err(DecodeError::InvalidArgument),
        };
        if !(8000..=192000).contains(&self.sample_rate) ||
            !(1..=2).contains(&self.channels) || !(1..=1000).contains(&self.bitrate_kbps) {
            return Err(DecodeError::InvalidArgument);
        }
        Ok((format,(self.bitrate_kbps*1000) as i32))
    }
}
pub fn probe_lossy_capability(options: LossyOptions) -> Result<(),DecodeError> {
    let (format,bitrate)=options.native_params()?;
    let ret=unsafe {convertit_lossy_capability(format,options.sample_rate as i32,options.channels as i32,bitrate)};
    if ret<0 {Err(DecodeError::Native(ret))} else {Ok(())}
}
pub fn encode_lossy(input: &str, output: &std::path::Path, options: LossyOptions,
    keep_going: impl FnMut()->bool) -> Result<(),WavError> {
    encode_lossy_mode(input,output,options,RateControl::TargetBitrate(options.bitrate_kbps),keep_going)
}
pub fn encode_lossy_mode(input: &str, output: &std::path::Path, options: LossyOptions,
    control: RateControl, keep_going: impl FnMut()->bool) -> Result<(),WavError> {
    encode_lossy_tagged(input,output,options,control,&[],keep_going)
}
pub fn encode_lossy_tagged(input:&str,output:&std::path::Path,options:LossyOptions,control:RateControl,tags:&[MetadataTag],
    keep_going:impl FnMut()->bool)->Result<(),WavError>{
    encode_lossy_with_covers(input,output,options,control,tags,&[],keep_going)
}
pub fn encode_lossy_with_covers(input:&str,output:&std::path::Path,options:LossyOptions,control:RateControl,tags:&[MetadataTag],covers:&[CoverArt],
    mut keep_going:impl FnMut()->bool)->Result<(),WavError>{
    if !covers.is_empty() && options.format!=OutputFormat::M4a{return Err(WavError::InvalidArgument);}
    let pictures=native_covers(covers)?;
    if options.format==OutputFormat::Aac && !tags.is_empty(){return Err(WavError::InvalidArgument);}
    let native_tags=NativeTags::new(tags)?;
    let (format,bitrate,mode,quality)=rate_control_params(options,control).map_err(WavError::Decode)?;
    probe_lossy_mode(options,control).map_err(WavError::Decode)?;
    let layout=ChannelLayout::standard(options.channels).ok_or(WavError::InvalidArgument)?;
    let channels=options.channels as usize;
    let path=CString::new(output.to_str().ok_or(WavError::InvalidArgument)?).map_err(|_|WavError::InvalidArgument)?;
    let parent=output.parent().filter(|p|!p.as_os_str().is_empty()).unwrap_or(std::path::Path::new("."));
    check_space(parent,65536)?;
    drop(std::fs::OpenOptions::new().write(true).create_new(true).open(output).map_err(WavError::Io)?);
    let result=(|| {
        let mut ptr=std::ptr::null_mut();
        let ret=unsafe {if pictures.is_empty(){convertit_lossy_open_tagged(&mut ptr,path.as_ptr(),format,options.sample_rate as i32,channels as i32,bitrate,mode,quality,native_tags.keys.as_ptr(),native_tags.values.as_ptr(),native_tags.keys.len() as i32)}else{convertit_m4a_open_with_covers(&mut ptr,path.as_ptr(),options.sample_rate as i32,channels as i32,bitrate,mode,quality,native_tags.keys.as_ptr(),native_tags.values.as_ptr(),native_tags.keys.len() as i32,pictures.as_ptr(),pictures.len() as i32)}};
        if ret<0 {return Err(WavError::Decode(DecodeError::Native(ret)));}
        if ptr.is_null(){return Err(WavError::InvalidArgument);}
        let encoder=FlacEncoder(ptr);
        let mut error=None;
        let mut samples_since_check=262144usize;
        let mut wrote=false;
        let decoded=decode_f64_quality(input,options.sample_rate,layout,options.quality,|samples|{
            for chunk in samples.chunks(4096*channels) {
                if !keep_going(){return false;}
                if chunk.len()%channels!=0 {error=Some(WavError::InvalidArgument);return false;}
                if samples_since_check>=262144 {
                    if let Err(e)=check_space(parent,65536){error=Some(e);return false;}
                    samples_since_check=0;
                }
                samples_since_check+=chunk.len();
                let ret=unsafe {convertit_lossy_write_f64(encoder.0,chunk.as_ptr(),(chunk.len()/channels) as i32)};
                if ret<0 {error=Some(WavError::Decode(DecodeError::Native(ret)));return false;}
                wrote=true;
            }
            true
        });
        if let Some(e)=error{return Err(e);}
        decoded.map_err(WavError::Decode)?;
        if !wrote{return Err(WavError::InvalidArgument);}
        if !keep_going(){return Err(WavError::Decode(DecodeError::Interrupted));}
        let ret=unsafe {convertit_encoder_finish(encoder.0)};
        if ret<0 {return Err(WavError::Decode(DecodeError::Native(ret)));}
        Ok(())
    })();
    if result.is_err(){let _=std::fs::remove_file(output);}
    result
}
#[cfg(test)]
mod lossy_options_tests {
    use super::*;
    #[test]
    fn validates_native_parameters(){
        let o=LossyOptions{format:OutputFormat::Aac,sample_rate:48000,channels:2,bitrate_kbps:128,quality:ResampleQuality::Standard};
        assert_eq!(o.native_params(),Ok((1,128000)));
        assert!(LossyOptions{bitrate_kbps:u32::MAX,..o}.native_params().is_err());
        assert!(LossyOptions{format:OutputFormat::Wav,..o}.native_params().is_err());
        assert!(LossyOptions{channels:0,..o}.native_params().is_err());
    }
}

#[derive(Clone,Copy,Debug,PartialEq,Eq)]
pub enum RateControl { TargetBitrate(u32), QualityVbr(u8) }
extern "C" {
    fn convertit_lossy_capability_mode(format:i32,rate:i32,channels:i32,bitrate:i32,mode:i32,quality:i32)->i32;

}
fn rate_control_params(mut options:LossyOptions,control:RateControl)->Result<(i32,i32,i32,i32),DecodeError>{
    match control {
        RateControl::TargetBitrate(kbps)=>{options.bitrate_kbps=kbps;let (f,b)=options.native_params()?;Ok((f,b,0,0))}
        RateControl::QualityVbr(q)=>{
            if !matches!(options.format,OutputFormat::Aac|OutputFormat::M4a)|| !(1..=5).contains(&q){return Err(DecodeError::InvalidArgument);}
            options.bitrate_kbps=128;
            let (f,_)=options.native_params()?;
            Ok((f,0,1,q as i32))
        }
    }
}
pub fn probe_lossy_mode(options:LossyOptions,control:RateControl)->Result<(),DecodeError>{
    let (f,b,m,q)=rate_control_params(options,control)?;
    let ret=unsafe{convertit_lossy_capability_mode(f,options.sample_rate as i32,options.channels as i32,b,m,q)};
    if ret<0{Err(DecodeError::Native(ret))}else{Ok(())}
}
#[cfg(test)]
mod rate_control_tests{
    use super::*;
    #[test]
    fn validates_modes(){
        let o=LossyOptions{format:OutputFormat::Aac,sample_rate:48000,channels:2,bitrate_kbps:128,quality:ResampleQuality::Standard};
        assert_eq!(rate_control_params(o,RateControl::QualityVbr(3)),Ok((1,0,1,3)));
        assert!(rate_control_params(o,RateControl::QualityVbr(0)).is_err());
        assert!(rate_control_params(LossyOptions{format:OutputFormat::Opus,..o},RateControl::QualityVbr(3)).is_err());
    }
}

#[derive(Clone,Debug,PartialEq,Eq)]
pub enum MetadataScope { Container, AudioStream }
#[derive(Clone,Debug,PartialEq,Eq)]
pub struct MetadataTag { pub key:String, pub value:String, pub scope:MetadataScope }
extern "C" {
    fn convertit_read_metadata(path:*const c_char,
        sink:extern "C" fn(*mut c_void,*const c_char,*const c_char,i32)->i32,
        opaque:*mut c_void)->i32;
}
struct MetadataCollector { tags:Vec<MetadataTag>, bytes:usize }
extern "C" fn collect_metadata(opaque:*mut c_void,key:*const c_char,value:*const c_char,scope:i32)->i32 {
    if opaque.is_null() || key.is_null() || value.is_null(){return 1;}
    let result=std::panic::catch_unwind(std::panic::AssertUnwindSafe(||{
        let c=unsafe{&mut *(opaque as *mut MetadataCollector)};
        let k=unsafe{std::ffi::CStr::from_ptr(key)}.to_bytes();
        let v=unsafe{std::ffi::CStr::from_ptr(value)}.to_bytes();
        let Some(total)=c.bytes.checked_add(k.len()).and_then(|n|n.checked_add(v.len())) else{return 1;};
        if total>4*1024*1024 || c.tags.len()>=4096{return 1;}
        let scope=match scope{0=>MetadataScope::Container,1=>MetadataScope::AudioStream,_=>return 1};
        c.tags.push(MetadataTag{key:String::from_utf8_lossy(k).into_owned(),value:String::from_utf8_lossy(v).into_owned(),scope});
        c.bytes=total;
        0
    }));
    result.unwrap_or(1)
}
pub fn read_metadata(path:&str)->Result<Vec<MetadataTag>,DecodeError>{
    let path=CString::new(path).map_err(|_|DecodeError::InvalidArgument)?;
    let mut collector=MetadataCollector{tags:Vec::new(),bytes:0};
    let ret=unsafe{convertit_read_metadata(path.as_ptr(),collect_metadata,(&mut collector as *mut MetadataCollector).cast())};
    if ret<0{Err(DecodeError::Native(ret))}else{Ok(collector.tags)}
}
#[cfg(test)]
mod metadata_tests{
    use super::*;
    #[test]
    fn collects_unicode_tags(){
        let mut c=MetadataCollector{tags:Vec::new(),bytes:0};
        let k=CString::new("title").unwrap();
        let v=CString::new("测试歌曲").unwrap();
        assert_eq!(collect_metadata((&mut c as *mut MetadataCollector).cast(),k.as_ptr(),v.as_ptr(),0),0);
        assert_eq!(c.tags[0].value,"测试歌曲");
        assert_eq!(c.tags[0].scope,MetadataScope::Container);
    }
}

#[derive(Clone,Debug,PartialEq,Eq)]
pub struct CoverArt {
    pub data:Vec<u8>,
    pub codec:String,
    pub width:Option<u32>,
    pub height:Option<u32>,
}
impl CoverArt {
    pub fn mime_type(&self)->Option<&'static str>{
        match self.codec.as_str(){
            "mjpeg"=>Some("image/jpeg"),"png"=>Some("image/png"),
            "webp"=>Some("image/webp"),"bmp"=>Some("image/bmp"),
            "gif"=>Some("image/gif"),"tiff"=>Some("image/tiff"),_=>None
        }
    }
}
extern "C" {
    fn convertit_read_covers(path:*const c_char,
        sink:extern "C" fn(*mut c_void,*const u8,i32,*const c_char,i32,i32)->i32,
        opaque:*mut c_void)->i32;
}
struct CoverCollector { covers:Vec<CoverArt>, bytes:usize }
extern "C" fn collect_cover(opaque:*mut c_void,data:*const u8,size:i32,codec:*const c_char,width:i32,height:i32)->i32{
    if opaque.is_null()||data.is_null()||codec.is_null()||size<=0{return 1;}
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(||{
        let c=unsafe{&mut *(opaque as *mut CoverCollector)};
        let n=size as usize;
        let Some(total)=c.bytes.checked_add(n) else{return 1;};
        if n>16*1024*1024||total>32*1024*1024||c.covers.len()>=16{return 1;}
        let codec=unsafe{std::ffi::CStr::from_ptr(codec)}.to_string_lossy().into_owned();
        let data=unsafe{std::slice::from_raw_parts(data,n)}.to_vec();
        c.covers.push(CoverArt{data,codec,width:u32::try_from(width).ok().filter(|&v|v>0),height:u32::try_from(height).ok().filter(|&v|v>0)});
        c.bytes=total;
        0
    })).unwrap_or(1)
}
pub fn read_covers(path:&str)->Result<Vec<CoverArt>,DecodeError>{
    let path=CString::new(path).map_err(|_|DecodeError::InvalidArgument)?;
    let mut c=CoverCollector{covers:Vec::new(),bytes:0};
    let ret=unsafe{convertit_read_covers(path.as_ptr(),collect_cover,(&mut c as *mut CoverCollector).cast())};
    if ret<0{Err(DecodeError::Native(ret))}else{Ok(c.covers)}
}
#[cfg(test)]
mod cover_tests{
    use super::*;
    #[test]
    fn preserves_bytes_and_rejects_oversize(){
        let mut c=CoverCollector{covers:Vec::new(),bytes:0};
        let codec=CString::new("png").unwrap();
        let data=[1u8,2,3];
        let p=(&mut c as *mut CoverCollector).cast();
        assert_eq!(collect_cover(p,data.as_ptr(),3,codec.as_ptr(),100,200),0);
        assert_eq!(c.covers[0].data,data.to_vec());
        assert_eq!(c.covers[0].mime_type(),Some("image/png"));
        assert_eq!(collect_cover(p,data.as_ptr(),17*1024*1024,codec.as_ptr(),0,0),1);
    }
}

pub mod id3v24 {
    use super::{MetadataTag,CoverArt};
    const LIMIT:usize=40*1024*1024;
    fn syncsafe(n:usize)->Result<[u8;4], &'static str>{
        if n>0x0fffffff{return Err("ID3 size overflow");}
        Ok([(n>>21) as u8&127,(n>>14) as u8&127,(n>>7) as u8&127,n as u8&127])
    }
    fn frame(out:&mut Vec<u8>,id:&[u8;4],data:&[u8])->Result<(), &'static str>{
        if out.len().checked_add(10).and_then(|n|n.checked_add(data.len())).filter(|&n|n<=LIMIT).is_none(){return Err("ID3 size limit");}
        out.extend_from_slice(id);out.extend_from_slice(&syncsafe(data.len())?);
        out.extend_from_slice(&[0,0]);out.extend_from_slice(data);Ok(())
    }
    pub fn build(tags:&[MetadataTag],covers:&[CoverArt])->Result<Vec<u8>, &'static str>{
        let mut body=Vec::new();
        for tag in tags {
            if tag.key.contains('\0')||tag.value.contains('\0'){return Err("embedded NUL");}
            let key=tag.key.to_ascii_lowercase();
            let id=match key.as_str(){
                "title"=>b"TIT2","artist"=>b"TPE1","album"=>b"TALB",
                "album_artist"=>b"TPE2","composer"=>b"TCOM","lyricist"=>b"TEXT",
                "genre"=>b"TCON","date"|"year"=>b"TDRC","track"=>b"TRCK",
                "disc"=>b"TPOS","copyright"=>b"TCOP","lyrics"=>b"USLT",
                "comment"=>b"COMM",_=>b"TXXX"
            };
            if tag.key.len().saturating_add(tag.value.len())>4*1024*1024{return Err("tag size limit");}
            let mut data=vec![3];
            if id==b"USLT"||id==b"COMM"{data.extend_from_slice(b"und\0");}
            if id==b"TXXX"{data.extend_from_slice(tag.key.as_bytes());data.push(0);}
            data.extend_from_slice(tag.value.as_bytes());
            frame(&mut body,id,&data)?;
        }
        for (i,cover) in covers.iter().enumerate(){
            let mime=match cover.mime_type(){Some("image/jpeg")=>"image/jpeg",Some("image/png")=>"image/png",_=>return Err("unsupported ID3 cover format")};
            if cover.data.is_empty()||cover.data.len()>16*1024*1024{return Err("cover size limit");}
            let mut data=vec![3];data.extend_from_slice(mime.as_bytes());data.push(0);
            data.push(if i==0{3}else{0});data.push(0);data.extend_from_slice(&cover.data);
            frame(&mut body,b"APIC",&data)?;
        }
        if body.is_empty(){return Ok(Vec::new());}
        let mut out=b"ID3\x04\x00\x00".to_vec();
        out.extend_from_slice(&syncsafe(body.len())?);out.extend_from_slice(&body);Ok(out)
    }
    #[cfg(test)]
    mod tests{
        use super::*;
        #[test]
        fn unicode_title(){
            let t=MetadataTag{key:"title".into(),value:"测试".into(),scope:super::super::MetadataScope::Container};
            let bytes=build(&[t],&[]).unwrap();
            assert_eq!(&bytes[..6],b"ID3\x04\x00\x00");
            assert_eq!(&bytes[10..14],b"TIT2");
            assert_eq!(bytes[20],3);
            assert_eq!(&bytes[21..],"测试".as_bytes());
        }
    }
}

pub fn encode_mp3_preserving_metadata(input:&str,output:&std::path::Path,rate:u32,channels:u32,
    control:Mp3RateControl,quality:ResampleQuality,keep_going:impl FnMut()->bool)->Result<(),Mp3Error>{
    let tags=read_metadata(input).map_err(Mp3Error::Decode)?;
    let covers=read_covers(input).map_err(Mp3Error::Decode)?;
    encode_mp3_tagged(input,output,rate,channels,control,quality,&tags,&covers,keep_going)
}

extern "C" {

    fn convertit_lossy_open_tagged(out:*mut *mut c_void,path:*const c_char,format:i32,rate:i32,channels:i32,bitrate:i32,mode:i32,quality:i32,keys:*const *const c_char,values:*const *const c_char,count:i32)->i32;
}
struct NativeTags {
    _storage:Vec<(CString,CString)>,
    keys:Vec<*const c_char>,
    values:Vec<*const c_char>,
}
impl NativeTags {
    fn new(tags:&[MetadataTag])->Result<Self,WavError>{
        if tags.len()>4096{return Err(WavError::InvalidArgument);}
        let mut storage=Vec::with_capacity(tags.len());
        let mut bytes=0usize;
        for tag in tags {
            bytes=bytes.checked_add(tag.key.len()).and_then(|n|n.checked_add(tag.value.len())).ok_or(WavError::InvalidArgument)?;
            if bytes>4*1024*1024||tag.key.is_empty(){return Err(WavError::InvalidArgument);}
            storage.push((CString::new(tag.key.as_str()).map_err(|_|WavError::InvalidArgument)?,CString::new(tag.value.as_str()).map_err(|_|WavError::InvalidArgument)?));
        }
        let keys=storage.iter().map(|(k,_)|k.as_ptr()).collect();
        let values=storage.iter().map(|(_,v)|v.as_ptr()).collect();
        Ok(Self{_storage:storage,keys,values})
    }
}
pub fn encode_flac_preserving_tags(input:&str,output:&std::path::Path,options:FlacOptions,keep_going:impl FnMut()->bool)->Result<(),WavError>{
    let tags=read_metadata(input).map_err(WavError::Decode)?;
    encode_flac_tagged(input,output,options,&tags,keep_going)
}
pub fn encode_lossy_preserving_tags(input:&str,output:&std::path::Path,options:LossyOptions,control:RateControl,keep_going:impl FnMut()->bool)->Result<(),WavError>{
    let tags=read_metadata(input).map_err(WavError::Decode)?;
    encode_lossy_tagged(input,output,options,control,&tags,keep_going)
}
#[cfg(test)]
mod native_tag_tests {
    use super::*;
    #[test]
    fn validates_strings_and_lifetime(){
        let mut t=MetadataTag{key:"title".into(),value:"中文".into(),scope:MetadataScope::Container};
        let n=NativeTags::new(&[t.clone()]).unwrap();
        assert_eq!(unsafe{std::ffi::CStr::from_ptr(n.values[0])}.to_str().unwrap(),"中文");
        t.key="bad\0key".into();
        assert!(NativeTags::new(&[t]).is_err());
    }
}

pub mod picture_block {
    use super::CoverArt;
    fn field(out:&mut Vec<u8>,data:&[u8])->Result<(), &'static str>{
        let n=u32::try_from(data.len()).map_err(|_|"picture field too large")?;
        out.extend_from_slice(&n.to_be_bytes());
        out.extend_from_slice(data);
        Ok(())
    }
    pub fn build(cover:&CoverArt,picture_type:u32,description:&str,depth:u32,colors:u32)->Result<Vec<u8>, &'static str>{
        let mime=cover.mime_type().ok_or("unknown picture MIME")?;
        if picture_type>20||cover.data.is_empty()||cover.data.len()>16*1024*1024||description.len()>65536{return Err("invalid picture");}
        let mut out=Vec::new();
        out.extend_from_slice(&picture_type.to_be_bytes());
        field(&mut out,mime.as_bytes())?;
        field(&mut out,description.as_bytes())?;
        for n in [cover.width.unwrap_or(0),cover.height.unwrap_or(0),depth,colors]{out.extend_from_slice(&n.to_be_bytes());}
        field(&mut out,&cover.data)?;
        if out.len()>0xffffff{return Err("FLAC picture block exceeds 24-bit length");}
        Ok(out)
    }
    pub fn base64(block:&[u8])->String{
        const ALPHABET:&[u8;64]=b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        let mut out=String::with_capacity((block.len()+2)/3*4);
        for c in block.chunks(3){
            let n=((c[0] as u32)<<16)|((c.get(1).copied().unwrap_or(0) as u32)<<8)|(c.get(2).copied().unwrap_or(0) as u32);
            for shift in [18,12]{out.push(ALPHABET[((n>>shift)&63) as usize] as char);}
            out.push(if c.len()>1{ALPHABET[((n>>6)&63) as usize] as char}else{'='});
            out.push(if c.len()>2{ALPHABET[(n&63) as usize] as char}else{'='});
        }
        out
    }
    #[cfg(test)]
    mod tests{
        use super::*;
        #[test]
        fn picture_fields_and_padding(){
            let c=CoverArt{data:vec![1,2,3],codec:"png".into(),width:Some(100),height:Some(200)};
            let b=build(&c,3,"封面",24,0).unwrap();
            assert_eq!(&b[..4],&3u32.to_be_bytes());
            assert_eq!(&b[8..17],b"image/png");
            assert_eq!(&b[b.len()-3..],&[1,2,3]);
            assert_eq!(base64(b"f"),"Zg==");
            assert_eq!(base64(b"fo"),"Zm8=");
            assert_eq!(base64(b"foo"),"Zm9v");
        }
    }
}

pub fn encode_ogg_with_covers(input:&str,output:&std::path::Path,options:LossyOptions,control:RateControl,
    tags:&[MetadataTag],covers:&[CoverArt],keep_going:impl FnMut()->bool)->Result<(),WavError>{
    if !matches!(options.format,OutputFormat::Ogg|OutputFormat::Opus)||covers.len()>1{
        return Err(WavError::InvalidArgument);
    }
    let mut tags:Vec<_>=tags.iter().filter(|t|!t.key.eq_ignore_ascii_case("METADATA_BLOCK_PICTURE")).cloned().collect();
    for cover in covers{
        // NativeTags currently limits total text to 4 MiB, including Base64.
        if cover.data.len()>3*1024*1024{return Err(WavError::InvalidArgument);}
        let block=picture_block::build(cover,3,"",0,0).map_err(|_|WavError::InvalidArgument)?;
        tags.push(MetadataTag{key:"METADATA_BLOCK_PICTURE".into(),value:picture_block::base64(&block),scope:MetadataScope::AudioStream});
    }
    encode_lossy_tagged(input,output,options,control,&tags,keep_going)
}

#[repr(C)]
struct NativeCover<'a>{
    data:*const u8,size:i32,codec:i32,width:i32,height:i32,
    _borrow:std::marker::PhantomData<&'a [u8]>,
}
fn native_covers(covers:&[CoverArt])->Result<Vec<NativeCover<'_>>,WavError>{
    if covers.len()>16{return Err(WavError::InvalidArgument);}
    let mut total=0usize;
    covers.iter().map(|c|{
        total=total.checked_add(c.data.len()).ok_or(WavError::InvalidArgument)?;
        if total>32*1024*1024||c.data.is_empty()||c.data.len()>0xffff00{return Err(WavError::InvalidArgument);}
        let codec=match c.mime_type(){Some("image/jpeg")=>1,Some("image/png")=>2,_=>return Err(WavError::InvalidArgument)};
        let dim=|v:Option<u32>|v.and_then(|n|i32::try_from(n).ok()).filter(|&n|n>0).ok_or(WavError::InvalidArgument);
        Ok(NativeCover{data:c.data.as_ptr(),size:c.data.len() as i32,codec,width:dim(c.width)?,height:dim(c.height)?,_borrow:std::marker::PhantomData})
    }).collect()
}
extern "C"{
    fn convertit_flac_open_with_covers(out:*mut *mut c_void,path:*const c_char,rate:i32,channels:i32,bits:i32,mask:u64,compression:i32,keys:*const *const c_char,values:*const *const c_char,count:i32,covers:*const NativeCover<'_>,cover_count:i32)->i32;
    fn convertit_m4a_open_with_covers(out:*mut *mut c_void,path:*const c_char,rate:i32,channels:i32,bitrate:i32,mode:i32,quality:i32,keys:*const *const c_char,values:*const *const c_char,count:i32,covers:*const NativeCover<'_>,cover_count:i32)->i32;
}
pub fn encode_flac_preserving_metadata(input:&str,output:&std::path::Path,options:FlacOptions,keep_going:impl FnMut()->bool)->Result<(),WavError>{
    let tags=read_metadata(input).map_err(WavError::Decode)?;
    let covers=read_covers(input).map_err(WavError::Decode)?;
    encode_flac_with_covers(input,output,options,&tags,&covers,keep_going)
}
pub fn encode_m4a_preserving_metadata(input:&str,output:&std::path::Path,options:LossyOptions,control:RateControl,keep_going:impl FnMut()->bool)->Result<(),WavError>{
    if options.format!=OutputFormat::M4a{return Err(WavError::InvalidArgument);}
    let tags=read_metadata(input).map_err(WavError::Decode)?;
    let covers=read_covers(input).map_err(WavError::Decode)?;
    encode_lossy_with_covers(input,output,options,control,&tags,&covers,keep_going)
}

pub fn encode_aac_with_metadata(input:&str,output:&std::path::Path,options:LossyOptions,control:RateControl,
    tags:&[MetadataTag],covers:&[CoverArt],mut keep_going:impl FnMut()->bool)->Result<(),WavError>{
    use std::io::{Read,Write};
    if options.format!=OutputFormat::Aac{return Err(WavError::InvalidArgument);}
    let id3=id3v24::build(tags,covers).map_err(|_|WavError::InvalidArgument)?;
    if id3.is_empty(){return encode_lossy_mode(input,output,options,control,keep_going);}
    let parent=output.parent().filter(|p|!p.as_os_str().is_empty()).unwrap_or(std::path::Path::new("."));
    // Private staging directory; never overwrite an existing destination.
    let mut stage=None;
    for i in 0..128 {
        let nonce=std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_nanos();
        let p=parent.join(format!(".convertit-aac-{}-{}-{}",std::process::id(),nonce,i));
        match std::fs::create_dir(&p){
            Ok(())=>{stage=Some(p);break;},
            Err(e) if e.kind()==std::io::ErrorKind::AlreadyExists=>continue,
            Err(e)=>return Err(WavError::Io(e)),
        }
    }
    let stage=stage.ok_or(WavError::InvalidArgument)?;
    struct Stage(std::path::PathBuf);
    impl Drop for Stage{fn drop(&mut self){let _=std::fs::remove_dir_all(&self.0);}}
    let stage=Stage(stage);
    let raw=stage.0.join("audio.aac");
    encode_lossy_mode(input,&raw,options,control,&mut keep_going)?;
    let mut src=std::fs::File::open(&raw).map_err(WavError::Io)?;
    let required=src.metadata().map_err(WavError::Io)?.len().checked_add(id3.len() as u64).ok_or(WavError::TooLarge)?;
    check_space(parent,required)?;
    let mut dst=std::fs::OpenOptions::new().write(true).create_new(true).open(output).map_err(WavError::Io)?;
    let result=(||{
        dst.write_all(&id3).map_err(WavError::Io)?;
        let mut buf=vec![0u8;65536];
        loop{
            if !keep_going(){return Err(WavError::Decode(DecodeError::Interrupted));}
            let n=src.read(&mut buf).map_err(WavError::Io)?;
            if n==0{break;}
            dst.write_all(&buf[..n]).map_err(WavError::Io)?;
        }
        dst.flush().map_err(WavError::Io)
    })();
    drop(dst);
    if result.is_err(){let _=std::fs::remove_file(output);}
    result
}
pub fn encode_aac_preserving_metadata(input:&str,output:&std::path::Path,options:LossyOptions,control:RateControl,
    keep_going:impl FnMut()->bool)->Result<(),WavError>{
    let tags=read_metadata(input).map_err(WavError::Decode)?;
    let covers=read_covers(input).map_err(WavError::Decode)?;
    encode_aac_with_metadata(input,output,options,control,&tags,&covers,keep_going)
}

fn wav_chunk(out:&mut Vec<u8>,id:&[u8;4],data:&[u8])->Result<(),WavError>{
    let n=u32::try_from(data.len()).map_err(|_|WavError::TooLarge)?;
    out.extend_from_slice(id);out.extend_from_slice(&n.to_le_bytes());out.extend_from_slice(data);
    if n&1!=0{out.push(0);}Ok(())
}
fn wav_metadata_chunks(tags:&[MetadataTag],covers:&[CoverArt])->Result<Vec<u8>,WavError>{
    let id3=id3v24::build(tags,covers).map_err(|_|WavError::InvalidArgument)?;
    let mut info=b"INFO".to_vec();
    for t in tags{
        let id=match t.key.to_ascii_lowercase().as_str(){
            "title"=>b"INAM","artist"=>b"IART","album"=>b"IPRD","comment"=>b"ICMT",
            "genre"=>b"IGNR","date"=>b"ICRD","copyright"=>b"ICOP","track"=>b"ITRK",_=>continue
        };
        let mut v=t.value.as_bytes().to_vec();v.push(0);wav_chunk(&mut info,id,&v)?;
    }
    let mut out=Vec::new();
    if info.len()>4{wav_chunk(&mut out,b"LIST",&info)?;}
    if !id3.is_empty(){wav_chunk(&mut out,b"id3 ",&id3)?;}
    Ok(out)
}
fn wav_header_with_metadata(rate:u32,layout:ChannelLayout,depth:WavDepth,size:u64,extra:u64)->Result<Vec<u8>,WavError>{
    let mut h=precision_layout_header(rate,layout,depth,size);
    let riff=(h.len() as u64-8).checked_add(size).and_then(|n|n.checked_add(size&1)).and_then(|n|n.checked_add(extra)).ok_or(WavError::TooLarge)?;
    if riff>u32::MAX as u64{
        h[..4].copy_from_slice(b"RF64");h[4..8].copy_from_slice(&u32::MAX.to_le_bytes());
        h[12..16].copy_from_slice(b"ds64");h[20..28].copy_from_slice(&riff.to_le_bytes());
        h[28..36].copy_from_slice(&size.to_le_bytes());
        let frames=size/(u64::from(layout.channels())*u64::from(depth.bits()/8));
        h[36..44].copy_from_slice(&frames.to_le_bytes());
        let end=h.len();h[end-4..].copy_from_slice(&u32::MAX.to_le_bytes());
    }else{h[4..8].copy_from_slice(&(riff as u32).to_le_bytes());}
    Ok(h)
}
#[cfg(test)]
mod wav_metadata_tests{
    use super::*;
    #[test]
    fn padding_and_rf64_threshold(){
        let mut b=Vec::new();wav_chunk(&mut b,b"id3 ",&[1,2,3]).unwrap();assert_eq!(b.len(),12);
        let l=ChannelLayout::standard(2).unwrap();
        let h=wav_header_with_metadata(48000,l,WavDepth::I16,100,12).unwrap();
        assert_eq!(u32::from_le_bytes(h[4..8].try_into().unwrap()) as usize,h.len()-8+112);
        let h=wav_header_with_metadata(48000,l,WavDepth::I16,0xfffffff0-80,128).unwrap();
        assert_eq!(&h[..4],b"RF64");
    }
}

#[derive(Clone,Debug)]
pub enum TagPolicy {
    Preserve,
    Clear,
    Replace(Vec<MetadataTag>),
    Edit { remove:Vec<String>, set:Vec<MetadataTag> },
}
#[derive(Clone,Debug)]
pub enum CoverPolicy { Preserve, Clear, Replace(Vec<CoverArt>) }
#[derive(Clone,Debug)]
pub struct MetadataPolicy { pub tags:TagPolicy, pub covers:CoverPolicy }
#[derive(Clone,Debug)]
pub struct ResolvedMetadata { pub tags:Vec<MetadataTag>, pub covers:Vec<CoverArt> }
impl MetadataPolicy {
    pub fn resolve(&self,input:&str)->Result<ResolvedMetadata,WavError>{
        let tags=match &self.tags{
            TagPolicy::Preserve=>read_metadata(input).map_err(WavError::Decode)?,
            TagPolicy::Clear=>Vec::new(),
            TagPolicy::Replace(tags)=>tags.clone(),
            TagPolicy::Edit{remove,set}=>{
                let mut tags=read_metadata(input).map_err(WavError::Decode)?;
                tags.retain(|t|!remove.iter().any(|k|k.eq_ignore_ascii_case(&t.key))
                    && !set.iter().any(|v|v.key.eq_ignore_ascii_case(&t.key)));
                tags.extend(set.iter().cloned());tags
            }
        };
        // Pictures are managed separately, not as ordinary text comments.
        let tags:Vec<_>=tags.into_iter().filter(|t|!t.key.eq_ignore_ascii_case("METADATA_BLOCK_PICTURE")
            && !t.key.eq_ignore_ascii_case("COVERART") && !t.key.eq_ignore_ascii_case("COVERARTMIME")).collect();
        NativeTags::new(&tags)?;
        let covers=match &self.covers{
            CoverPolicy::Preserve=>read_covers(input).map_err(WavError::Decode)?,
            CoverPolicy::Clear=>Vec::new(),
            CoverPolicy::Replace(c)=>c.clone(),
        };
        let mut total=0usize;
        if covers.len()>16{return Err(WavError::InvalidArgument);}
        for c in &covers{
            total=total.checked_add(c.data.len()).ok_or(WavError::TooLarge)?;
            if c.data.is_empty()||c.data.len()>16*1024*1024||total>32*1024*1024{return Err(WavError::InvalidArgument);}
        }
        Ok(ResolvedMetadata{tags,covers})
    }
}
#[cfg(test)]
mod metadata_policy_tests{
    use super::*;
    #[test]
    fn clear_and_replace_do_not_read_source(){
        let policy=MetadataPolicy{tags:TagPolicy::Replace(vec![MetadataTag{key:"title".into(),value:"新标题".into(),scope:MetadataScope::Container}]),covers:CoverPolicy::Clear};
        let result=policy.resolve("nonexistent").unwrap();
        assert_eq!(result.tags[0].value,"新标题");
        assert!(result.covers.is_empty());
    }
}

#[derive(Clone)]
pub enum ConversionTarget {
    Mp3 { rate:u32, channels:u32, control:Mp3RateControl, quality:ResampleQuality },
    Wav(PrecisionWavOptions),
    Flac(FlacOptions),
    Lossy { options:LossyOptions, control:RateControl },
}
#[derive(Debug)]
pub enum ConversionError { Audio(WavError), Mp3(Mp3Error) }
pub struct ConversionEngine;
impl ConversionEngine {
    pub fn convert(input:&str,output:&std::path::Path,target:ConversionTarget,policy:&MetadataPolicy,
        mut keep_going:impl FnMut()->bool)->Result<(),ConversionError>{
        Self::convert_direct(input,output,target,policy,&mut keep_going)
    }
    pub fn convert_unique(input:&str,output:&std::path::Path,target:ConversionTarget,policy:&MetadataPolicy,
        mut keep_going:impl FnMut()->bool)->Result<std::path::PathBuf,ConversionError>{
        Self::convert_staged(input,output,target,policy,true,&mut keep_going)
    }
    fn convert_staged(input:&str,output:&std::path::Path,target:ConversionTarget,policy:&MetadataPolicy,unique:bool,
        keep_going:&mut impl FnMut()->bool)->Result<std::path::PathBuf,ConversionError>{
        let io=|e|ConversionError::Audio(WavError::Io(e));
        if !keep_going(){return Err(ConversionError::Audio(WavError::Decode(DecodeError::Interrupted)));}
        let stage=OutputStage::new(output).map_err(io)?;
        let temp=stage.0.join(output.file_name().ok_or(ConversionError::Audio(WavError::InvalidArgument))?);
        Self::convert_direct(input,&temp,target,policy,&mut *keep_going)?;
        if !keep_going(){return Err(ConversionError::Audio(WavError::Decode(DecodeError::Interrupted)));}
        if unique{publish_unique_output(&temp,output).map_err(io)}
        else{publish_without_replace(&temp,output).map_err(io)?;Ok(output.to_path_buf())}
    }
    fn convert_direct(input:&str,output:&std::path::Path,target:ConversionTarget,policy:&MetadataPolicy,
        mut keep_going:impl FnMut()->bool)->Result<(),ConversionError>{
        if !keep_going(){return Err(ConversionError::Audio(WavError::Decode(DecodeError::Interrupted)));}
        use std::io::Read;
        let mut file=std::fs::File::open(input).map_err(|e|ConversionError::Audio(WavError::Io(e)))?;
        let mut header=Vec::new();
        (&mut file).take(16).read_to_end(&mut header).map_err(|e|ConversionError::Audio(WavError::Io(e)))?;
        let codec=crate::detect(&header);
        if matches!(codec,crate::Codec::Silk|crate::Codec::TencentSilk){
            #[cfg(feature="silk")]
            {
                let stage=SilkStage::new(output).map_err(|e|ConversionError::Audio(WavError::Io(e)))?;
                let wav=stage.0.join("decoded.wav");
                let source=std::fs::File::open(input).map_err(|e|ConversionError::Audio(WavError::Io(e)))?;
                let dest=std::fs::OpenOptions::new().write(true).create_new(true).open(&wav).map_err(|e|ConversionError::Audio(WavError::Io(e)))?;
                crate::silk::decode_wav_cancelable(std::io::BufReader::new(source),std::io::BufWriter::new(dest),&mut keep_going)
                    .map_err(|e|ConversionError::Audio(if e.kind()==std::io::ErrorKind::Interrupted{WavError::Decode(DecodeError::Interrupted)}else{WavError::Io(e)}))?;
                let path=wav.to_str().ok_or(ConversionError::Audio(WavError::InvalidArgument))?;
                return Self::convert_direct(path,output,target,policy,keep_going);
            }
            #[cfg(not(feature="silk"))]
            return Err(ConversionError::Audio(WavError::InvalidArgument));
        }
        let metadata=policy.resolve(input).map_err(ConversionError::Audio)?;
        let tags=&metadata.tags;
        let covers=&metadata.covers;
        if !keep_going(){return Err(ConversionError::Audio(WavError::Decode(DecodeError::Interrupted)));}
        match target {
            ConversionTarget::Mp3{rate,channels,control,quality} =>
                encode_mp3_tagged(input,output,rate,channels,control,quality,tags,covers,keep_going).map_err(ConversionError::Mp3),
            ConversionTarget::Wav(options)=>{
                let source=probe_source(input).map_err(|e|ConversionError::Audio(WavError::Decode(DecodeError::Native(e))))?;
                let (rate,layout,depth)=options.resolve(&source).map_err(ConversionError::Audio)?;
                encode_quality_wav_tagged(input,output,rate,layout,depth,options.dither,options.quality,tags,covers,keep_going).map_err(ConversionError::Audio)
            },
            ConversionTarget::Flac(options)=>encode_flac_with_covers(input,output,options,tags,covers,keep_going).map_err(ConversionError::Audio),
            ConversionTarget::Lossy{options,control}=>{
                match options.format {
                    OutputFormat::Aac=>encode_aac_with_metadata(input,output,options,control,tags,covers,keep_going),
                    OutputFormat::M4a=>encode_lossy_with_covers(input,output,options,control,tags,covers,keep_going),
                    OutputFormat::Ogg|OutputFormat::Opus=>encode_ogg_with_covers(input,output,options,control,tags,covers,keep_going),
                    _=>Err(WavError::InvalidArgument),
                }.map_err(ConversionError::Audio)
            }
        }
    }
}
#[cfg(test)]
mod engine_tests {
    use super::*;
    #[test]
    fn cancellation_precedes_source_access(){
        let policy=MetadataPolicy{tags:TagPolicy::Preserve,covers:CoverPolicy::Preserve};
        let target=ConversionTarget::Mp3{rate:44100,channels:2,control:Mp3RateControl::Cbr(128),quality:ResampleQuality::Standard};
        assert!(matches!(ConversionEngine::convert("missing",std::path::Path::new("unused"),target,&policy,||false),
            Err(ConversionError::Audio(WavError::Decode(DecodeError::Interrupted)))));
    }
}

#[cfg(feature="silk")]
struct SilkStage(std::path::PathBuf);
#[cfg(feature="silk")]
impl SilkStage {
    fn new(output:&std::path::Path)->std::io::Result<Self>{
        let parent=output.parent().filter(|p|!p.as_os_str().is_empty()).unwrap_or(std::path::Path::new("."));
        for i in 0..128 {
            let nonce=std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_nanos();
            let p=parent.join(format!(".convertit-silk-{}-{}-{}",std::process::id(),nonce,i));
            let mut builder=std::fs::DirBuilder::new();
            #[cfg(unix)] {use std::os::unix::fs::DirBuilderExt;builder.mode(0o700);}
            match builder.create(&p){
                Ok(())=>return Ok(Self(p)),
                Err(e) if e.kind()==std::io::ErrorKind::AlreadyExists=>continue,
                Err(e)=>return Err(e),
            }
        }
        Err(std::io::Error::new(std::io::ErrorKind::AlreadyExists,"Cannot reserve SILK staging directory"))
    }
}
#[cfg(feature="silk")]
impl Drop for SilkStage {fn drop(&mut self){let _=std::fs::remove_dir_all(&self.0);}}

impl ConversionEngine {
    /// Check the selected encoder configuration without creating an output file.
    /// WAV/FLAC require resolved source properties when options preserve them.
    pub fn check_target(target:&ConversionTarget,source:Option<&SourceInfo>)->Result<(),ConversionError>{
        let invalid=||ConversionError::Audio(WavError::InvalidArgument);
        match target{
            ConversionTarget::Mp3{rate,channels,control,..}=>mp3::probe_mp3_capability(*rate,*channels,*control).map_err(ConversionError::Mp3),
            ConversionTarget::Wav(o)=>{
                let rate=o.sample_rate.or_else(||source.map(|s|s.audio.sample_rate)).ok_or_else(invalid)?;
                let layout=o.layout.or_else(||source.and_then(ChannelLayout::preserve)).ok_or_else(invalid)?;
                let _depth=o.depth.or_else(||source.and_then(|s|s.depth)).ok_or_else(invalid)?;
                if !(8000..=768000).contains(&rate)||ChannelLayout::from_mask(u64::from(layout.mask)).is_none(){return Err(invalid());}
                Ok(())
            },
            ConversionTarget::Flac(o)=>{
                let rate=o.sample_rate.or_else(||source.map(|s|s.audio.sample_rate)).ok_or_else(invalid)?;
                let layout=o.layout.or_else(||source.and_then(ChannelLayout::preserve)).ok_or_else(invalid)?;
                let depth=o.depth.or_else(||source.and_then(|s|s.depth)).ok_or_else(invalid)?;
                probe_flac_capability(rate,layout,depth,o.compression).map_err(|e|ConversionError::Audio(WavError::Decode(e)))
            },
            ConversionTarget::Lossy{options,control}=>probe_lossy_mode(*options,*control).map_err(|e|ConversionError::Audio(WavError::Decode(e))),
        }
    }
}

#[derive(Clone,Copy,Debug,PartialEq,Eq)]
pub enum ProgressPhase { Preparing, Processing, Finalizing, Completed, Failed, Cancelled }
#[derive(Clone,Copy,Debug)]
pub struct ConversionProgress {
    pub phase:ProgressPhase,
    pub processed_us:u64,
    pub total_us:Option<u64>,
    pub percent:Option<u8>,
    pub speed:Option<f64>,
    pub remaining_us:Option<u64>,
}
struct ProgressCounter { frames:u64, rate:u32 }
thread_local! {
    static PROGRESS_COUNTER:std::cell::RefCell<Option<ProgressCounter>>=const{std::cell::RefCell::new(None)};
}
fn record_progress_frames(frames:u64,rate:u32){
    PROGRESS_COUNTER.with(|slot|{
        if let Some(c)=slot.borrow_mut().as_mut(){
            c.rate=rate;c.frames=c.frames.saturating_add(frames);
        }
    });
}
struct ProgressGuard;
impl Drop for ProgressGuard{fn drop(&mut self){PROGRESS_COUNTER.with(|s|{*s.borrow_mut()=None;});}}
fn progress_snapshot(phase:ProgressPhase,total:Option<u64>,elapsed:std::time::Duration)->ConversionProgress{
    let processed=PROGRESS_COUNTER.with(|s|s.borrow().as_ref().map(|c|
        if c.rate==0{0}else{((u128::from(c.frames)*1000000/u128::from(c.rate)).min(u128::from(u64::MAX))) as u64}).unwrap_or(0));
    let speed=if elapsed.as_secs_f64()>0.0&&processed>0{Some(processed as f64/1000000.0/elapsed.as_secs_f64())}else{None};
    let percent=if phase==ProgressPhase::Completed{Some(100)}else{total.filter(|&n|n>0).map(|n|((u128::from(processed)*100/u128::from(n)).min(99)) as u8)};
    let remaining_us=total.zip(speed).map(|(n,v)|(n.saturating_sub(processed) as f64/v) as u64);
    ConversionProgress{phase,processed_us:processed,total_us:total,percent,speed,remaining_us}
}
impl ConversionEngine{
    pub fn convert_with_progress(input:&str,output:&std::path::Path,target:ConversionTarget,policy:&MetadataPolicy,
        mut keep_going:impl FnMut()->bool,mut notify:impl FnMut(ConversionProgress))->Result<(),ConversionError>{
        let active=PROGRESS_COUNTER.with(|s|{let mut s=s.borrow_mut();if s.is_some(){true}else{*s=Some(ProgressCounter{frames:0,rate:0});false}});
        if active{return Err(ConversionError::Audio(WavError::InvalidArgument));}
        let _guard=ProgressGuard;
        let start=std::time::Instant::now();
        notify(progress_snapshot(ProgressPhase::Preparing,None,start.elapsed()));
        let total=probe_source(input).ok().and_then(|s|s.audio.duration_us);
        let mut last=std::time::Instant::now();
        let mut cancelled=false;
        let result=Self::convert(input,output,target,policy,||{
            if !keep_going(){cancelled=true;return false;}
            if last.elapsed()>=std::time::Duration::from_millis(100){
                notify(progress_snapshot(ProgressPhase::Processing,total,start.elapsed()));
                last=std::time::Instant::now();
            }
            true
        });
        notify(progress_snapshot(if result.is_ok(){ProgressPhase::Completed}else if cancelled{ProgressPhase::Cancelled}else{ProgressPhase::Failed},total,start.elapsed()));
        result
    }
    pub fn convert_unique_with_progress(input:&str,output:&std::path::Path,target:ConversionTarget,policy:&MetadataPolicy,
        mut keep_going:impl FnMut()->bool,mut notify:impl FnMut(ConversionProgress))->Result<std::path::PathBuf,ConversionError>{
        let active=PROGRESS_COUNTER.with(|s|{let mut s=s.borrow_mut();if s.is_some(){true}else{*s=Some(ProgressCounter{frames:0,rate:0});false}});
        if active{return Err(ConversionError::Audio(WavError::InvalidArgument));}
        let _guard=ProgressGuard;
        let start=std::time::Instant::now();
        notify(progress_snapshot(ProgressPhase::Preparing,None,start.elapsed()));
        let total=probe_source(input).ok().and_then(|s|s.audio.duration_us);
        let mut last=std::time::Instant::now();
        let mut cancelled=false;
        let result=Self::convert_unique(input,output,target,policy,||{
            if !keep_going(){cancelled=true;return false;}
            if last.elapsed()>=std::time::Duration::from_millis(100){
                notify(progress_snapshot(ProgressPhase::Processing,total,start.elapsed()));
                last=std::time::Instant::now();
            }
            true
        });
        notify(progress_snapshot(if result.is_ok(){ProgressPhase::Completed}else if cancelled{ProgressPhase::Cancelled}else{ProgressPhase::Failed},total,start.elapsed()));
        result
    }
}

#[derive(Clone)]
pub struct ConversionTask {
    id:u64,
    state:std::sync::Arc<TaskState>,
}
struct TaskState {
    cancelled:std::sync::atomic::AtomicBool,
    started:std::sync::atomic::AtomicBool,
    progress:std::sync::Mutex<ConversionProgress>,
    actual_output:std::sync::Mutex<Option<std::path::PathBuf>>,
}
static NEXT_TASK_ID:std::sync::atomic::AtomicU64=std::sync::atomic::AtomicU64::new(1);
impl ConversionTask {
    pub fn new()->Self{
        Self{id:NEXT_TASK_ID.fetch_add(1,std::sync::atomic::Ordering::Relaxed),
            state:std::sync::Arc::new(TaskState{
                cancelled:std::sync::atomic::AtomicBool::new(false),
                started:std::sync::atomic::AtomicBool::new(false),
                actual_output:Default::default(),
                progress:std::sync::Mutex::new(ConversionProgress{phase:ProgressPhase::Preparing,processed_us:0,total_us:None,percent:None,speed:None,remaining_us:None})
            })}
    }
    pub fn id(&self)->u64{self.id}
    pub fn cancel(&self){self.state.cancelled.store(true,std::sync::atomic::Ordering::Release);}
    pub fn is_cancelled(&self)->bool{self.state.cancelled.load(std::sync::atomic::Ordering::Acquire)}
    pub fn progress(&self)->ConversionProgress{
        *self.state.progress.lock().unwrap_or_else(|e|e.into_inner())
    }
    pub fn actual_output(&self)->Option<std::path::PathBuf>{
        self.state.actual_output.lock().unwrap_or_else(|e|e.into_inner()).clone()
    }
    pub fn run_unique(&self,input:&str,output:&std::path::Path,target:ConversionTarget,policy:&MetadataPolicy,
        mut notify:impl FnMut(ConversionProgress))->Result<(),ConversionError>{
        if self.state.started.swap(true,std::sync::atomic::Ordering::AcqRel){
            return Err(ConversionError::Audio(WavError::InvalidArgument));
        }
        let mut terminal=None;
        let result=ConversionEngine::convert_unique_with_progress(input,output,target,policy,||!self.is_cancelled(),|p|{
            if matches!(p.phase,ProgressPhase::Completed|ProgressPhase::Failed|ProgressPhase::Cancelled){terminal=Some(p);}
            else{
                *self.state.progress.lock().unwrap_or_else(|e|e.into_inner())=p;
                notify(p);
            }
        });
        if let Ok(path)=&result{*self.state.actual_output.lock().unwrap_or_else(|e|e.into_inner())=Some(path.clone());}
        if let Some(p)=terminal{
            *self.state.progress.lock().unwrap_or_else(|e|e.into_inner())=p;
            notify(p);
        }
        result.map(|_|())
    }
    pub fn run(&self,input:&str,output:&std::path::Path,target:ConversionTarget,policy:&MetadataPolicy,
        mut notify:impl FnMut(ConversionProgress))->Result<(),ConversionError>{
        if self.state.started.swap(true,std::sync::atomic::Ordering::AcqRel){
            return Err(ConversionError::Audio(WavError::InvalidArgument));
        }
        ConversionEngine::convert_with_progress(input,output,target,policy,||!self.is_cancelled(),|p|{
            *self.state.progress.lock().unwrap_or_else(|e|e.into_inner())=p;
            notify(p);
        })
    }
}
impl Default for ConversionTask{fn default()->Self{Self::new()}}
#[cfg(test)]
mod task_tests{
    use super::*;
    #[test]
    fn cancellation_shared_across_threads(){
        let a=ConversionTask::new();
        let b=a.clone();
        assert_ne!(a.id(),ConversionTask::new().id());
        std::thread::spawn(move||b.cancel()).join().unwrap();
        assert!(a.is_cancelled());
    }
}

pub struct ConversionTaskManager {
    tasks:std::sync::Mutex<std::collections::HashMap<u64,ConversionTask>>,
    max_parallel:usize,
    active:std::sync::Mutex<usize>,
}
impl ConversionTaskManager {
    pub fn new(max_parallel:usize)->Self{
        Self{tasks:Default::default(),max_parallel:max_parallel.clamp(1,16),active:Default::default()}
    }
    pub fn register(&self)->ConversionTask{
        let task=ConversionTask::new();
        self.tasks.lock().unwrap_or_else(|e|e.into_inner()).insert(task.id(),task.clone());
        task
    }
    pub fn get(&self,id:u64)->Option<ConversionTask>{
        self.tasks.lock().unwrap_or_else(|e|e.into_inner()).get(&id).cloned()
    }
    pub fn cancel(&self,id:u64)->bool{
        if let Some(t)=self.get(id){t.cancel();true}else{false}
    }
    pub fn cancel_all(&self){
        for t in self.tasks.lock().unwrap_or_else(|e|e.into_inner()).values(){t.cancel();}
    }
    pub fn snapshots(&self)->Vec<(u64,ConversionProgress)>{
        let mut out:Vec<_>=self.tasks.lock().unwrap_or_else(|e|e.into_inner()).values().map(|t|(t.id(),t.progress())).collect();
        out.sort_by_key(|v|v.0);out
    }
    pub fn remove_finished(&self,id:u64)->bool{
        let mut tasks=self.tasks.lock().unwrap_or_else(|e|e.into_inner());
        if tasks.get(&id).is_some_and(|t|matches!(t.progress().phase,ProgressPhase::Completed|ProgressPhase::Failed|ProgressPhase::Cancelled)){
            tasks.remove(&id);true
        }else{false}
    }
    pub fn try_run(&self,id:u64,input:&str,output:&std::path::Path,target:ConversionTarget,policy:&MetadataPolicy,
        notify:impl FnMut(ConversionProgress))->Result<(),ManagedTaskError>{
        let task=self.get(id).ok_or(ManagedTaskError::UnknownTask)?;
        {
            let mut active=self.active.lock().unwrap_or_else(|e|e.into_inner());
            if *active>=self.max_parallel{return Err(ManagedTaskError::Busy);}
            *active+=1;
        }
        struct Permit<'a>(&'a std::sync::Mutex<usize>);
        impl Drop for Permit<'_>{fn drop(&mut self){*self.0.lock().unwrap_or_else(|e|e.into_inner())-=1;}}
        let _permit=Permit(&self.active);
        task.run(input,output,target,policy,notify).map_err(ManagedTaskError::Conversion)
    }
}
pub enum ManagedTaskError { UnknownTask, Busy, Conversion(ConversionError) }
#[cfg(test)]
mod manager_tests{
    use super::*;
    #[test]
    fn registration_and_cancel_all(){
        let m=ConversionTaskManager::new(2);
        let a=m.register();let b=m.register();
        assert_eq!(m.snapshots().len(),2);
        assert!(!m.remove_finished(a.id()));
        m.cancel_all();
        assert!(a.is_cancelled()&&b.is_cancelled());
        assert!(!m.cancel(0));
    }
}

#[derive(Clone)]
pub struct BatchRequest {
    pub input:String,
    pub output:std::path::PathBuf,
    pub target:ConversionTarget,
    pub policy:MetadataPolicy,
}
pub struct BatchQueue {
    manager:ConversionTaskManager,
    pending:std::sync::Mutex<std::collections::VecDeque<(u64,BatchRequest)>>,
    drain_lock:std::sync::Mutex<()>,
    wake:std::sync::Condvar,
    closed:std::sync::atomic::AtomicBool,
    retryable:std::sync::Mutex<std::collections::HashMap<u64,BatchRequest>>,
}
impl BatchQueue {
    pub fn new(parallel:usize)->Self{
        Self{manager:ConversionTaskManager::new(parallel),pending:Default::default(),drain_lock:Default::default(),retryable:Default::default(),wake:Default::default(),closed:Default::default()}
    }
    pub fn enqueue(&self,request:BatchRequest)->u64{
        let task=self.manager.register();
        self.pending.lock().unwrap_or_else(|e|e.into_inner()).push_back((task.id(),request));
        self.wake.notify_one();
        task.id()
    }
    pub fn cancel(&self,id:u64)->bool{self.manager.cancel(id)}
    pub fn cancel_all(&self){self.manager.cancel_all();}
    pub fn snapshots(&self)->Vec<(u64,ConversionProgress)>{self.manager.snapshots()}
    /// Drain queued jobs using bounded scoped workers. Call on a background thread.
    /// Enqueue before starting a drain; jobs arriving after workers exit require another drain.
    pub fn drain(&self)->Vec<(u64,Result<(),ConversionError>)>{
        let _drain=self.drain_lock.lock().unwrap_or_else(|e|e.into_inner());
        let results=std::sync::Mutex::new(Vec::new());
        std::thread::scope(|scope|{
            for _ in 0..self.manager.max_parallel{
                let results=&results;
                scope.spawn(move||loop{
                    let next=self.pending.lock().unwrap_or_else(|e|e.into_inner()).pop_front();
                    let Some((id,req))=next else{break;};
                    let result=match self.manager.get(id){
                        Some(task)=>task.run_unique(&req.input,&req.output,req.target.clone(),&req.policy,|_|{}),
                        None=>Err(ConversionError::Audio(WavError::InvalidArgument)),
                    };
                    if result.is_err(){self.retryable.lock().unwrap_or_else(|e|e.into_inner()).insert(id,req);}
                    results.lock().unwrap_or_else(|e|e.into_inner()).push((id,result));
                });
            }
        });
        let mut out=results.into_inner().unwrap_or_else(|e|e.into_inner());
        out.sort_by_key(|v|v.0);out
    }
}

#[derive(Debug,Clone,Copy,Default)]
pub struct BatchSummary {
    pub total:usize,
    pub preparing:usize,
    pub processing:usize,
    pub completed:usize,
    pub failed:usize,
    pub cancelled:usize,
    pub percent:Option<f64>,
}
impl BatchSummary {
    pub fn from_snapshots(snapshots:&[(u64,ConversionProgress)])->Self{
        let mut summary=Self{total:snapshots.len(),..Self::default()};
        let mut sum=0u128;
        let mut known=true;
        for (_,p) in snapshots{
            match p.phase{
                ProgressPhase::Preparing=>{summary.preparing+=1;},
                ProgressPhase::Processing|ProgressPhase::Finalizing=>{
                    summary.processing+=1;
                    match p.percent{Some(n)=>sum+=u128::from(n.min(99)),None=>known=false}
                },
                ProgressPhase::Completed=>{summary.completed+=1;sum+=100;},
                ProgressPhase::Failed=>{summary.failed+=1;sum+=100;},
                ProgressPhase::Cancelled=>{summary.cancelled+=1;sum+=100;},
            }
        }
        if known&&summary.total>0{summary.percent=Some(sum as f64/summary.total as f64);}
        summary
    }
    pub fn finished(&self)->usize{self.completed+self.failed+self.cancelled}
    pub fn success_rate(&self)->Option<f64>{
        let n=self.finished();
        if n==0{None}else{Some(self.completed as f64*100.0/n as f64)}
    }
}
impl BatchQueue{
    pub fn summary(&self)->BatchSummary{BatchSummary::from_snapshots(&self.snapshots())}
    pub fn pending_count(&self)->usize{self.pending.lock().unwrap_or_else(|e|e.into_inner()).len()}
}
#[cfg(test)]
mod batch_summary_tests{
    use super::*;
    fn p(phase:ProgressPhase,percent:Option<u8>)->ConversionProgress{
        ConversionProgress{phase,percent,processed_us:0,total_us:None,speed:None,remaining_us:None}
    }
    #[test]
    fn terminal_failures_count_as_processed(){
        let s=BatchSummary::from_snapshots(&[(1,p(ProgressPhase::Completed,Some(100))),(2,p(ProgressPhase::Failed,None)),(3,p(ProgressPhase::Cancelled,None))]);
        assert_eq!(s.percent,Some(100.0));assert_eq!(s.finished(),3);assert_eq!(s.completed,1);
    }
    #[test]
    fn unknown_active_progress_is_indeterminate(){
        let s=BatchSummary::from_snapshots(&[(1,p(ProgressPhase::Processing,None))]);
        assert_eq!(s.percent,None);
    }
}

impl BatchQueue{
    /// Remove a job only if no worker has claimed it.
    pub fn remove_pending(&self,id:u64)->bool{
        let mut pending=self.pending.lock().unwrap_or_else(|e|e.into_inner());
        let Some(index)=pending.iter().position(|(n,_)|*n==id)else{return false;};
        let (_,req)=pending.remove(index).unwrap();
        if let Some(task)=self.manager.get(id){
            task.cancel();
            task.state.started.store(true,std::sync::atomic::Ordering::Release);
            let mut p=task.state.progress.lock().unwrap_or_else(|e|e.into_inner());
            p.phase=ProgressPhase::Cancelled;
        }
        self.retryable.lock().unwrap_or_else(|e|e.into_inner()).insert(id,req);
        true
    }
    /// Consume a retry record, retaining the original task's terminal snapshot.
    /// Existing output files are still protected by the encoders.
    pub fn retry(&self,id:u64)->Option<u64>{
        let req=self.retryable.lock().unwrap_or_else(|e|e.into_inner()).remove(&id)?;
        Some(self.enqueue(req))
    }
    pub fn discard_retry(&self,id:u64)->bool{
        self.retryable.lock().unwrap_or_else(|e|e.into_inner()).remove(&id).is_some()
    }
}
#[cfg(test)]
mod batch_retry_tests{
    use super::*;
    #[test]
    fn removed_job_can_retry_with_fresh_id(){
        let q=BatchQueue::new(1);
        let id=q.enqueue(BatchRequest{input:"missing".into(),output:"unused".into(),
            target:ConversionTarget::Mp3{rate:44100,channels:2,control:Mp3RateControl::Cbr(128),quality:ResampleQuality::Standard},
            policy:MetadataPolicy{tags:TagPolicy::Clear,covers:CoverPolicy::Clear}});
        assert!(q.remove_pending(id));
        assert_eq!(q.pending_count(),0);
        assert_eq!(q.summary().cancelled,1);
        let new=q.retry(id).unwrap();
        assert_ne!(id,new);
        assert_eq!(q.pending_count(),1);
        assert!(q.retry(id).is_none());
    }
}

impl BatchQueue {
    /// Stop the persistent worker session after queued work finishes.
    /// Requests added after workers exit remain available for a later drain().
    pub fn stop_workers(&self){
        let _pending=self.pending.lock().unwrap_or_else(|e|e.into_inner());
        self.closed.store(true,std::sync::atomic::Ordering::Release);
        self.wake.notify_all();
    }
    /// Run persistent workers on a background thread until stop_workers().
    /// A stopped session is not restarted; drain() remains available.
    pub fn serve(&self,notify:impl Fn(u64,Result<(),ConversionError>)+Sync){
        let _drain=self.drain_lock.lock().unwrap_or_else(|e|e.into_inner());
        std::thread::scope(|scope|{
            for _ in 0..self.manager.max_parallel{
                let notify=&notify;
                scope.spawn(move||loop{
                    let next={
                        let mut q=self.pending.lock().unwrap_or_else(|e|e.into_inner());
                        while q.is_empty()&&!self.closed.load(std::sync::atomic::Ordering::Acquire){
                            q=self.wake.wait(q).unwrap_or_else(|e|e.into_inner());
                        }
                        q.pop_front()
                    };
                    let Some((id,req))=next else{break;};
                    let result=match self.manager.get(id){
                        Some(task)=>task.run_unique(&req.input,&req.output,req.target.clone(),&req.policy,|_|{}),
                        None=>Err(ConversionError::Audio(WavError::InvalidArgument)),
                    };
                    if result.is_err(){self.retryable.lock().unwrap_or_else(|e|e.into_inner()).insert(id,req);}
                    notify(id,result);
                });
            }
        });
    }
}
#[cfg(test)]
mod persistent_queue_tests{
    use super::*;
    #[test]
    fn stopped_empty_queue_exits(){
        let q=BatchQueue::new(2);
        q.stop_workers();
        q.serve(|_,_|panic!("unexpected task"));
        assert_eq!(q.pending_count(),0);
    }
}

 /// Reserve a new output exclusively, then atomically replace our own reservation.
/// Android invokes this only in app-private workspaces, never on a SAF path.
/// Avoid hard links, which can be denied by Android SELinux. Staging and target
/// are on the same filesystem; no second copy of a large audio file is needed.
#[cfg(any(target_os="android",test))]
fn publish_reserved(staging:&std::path::Path,destination:&std::path::Path)->std::io::Result<()>{
    let reservation=std::fs::OpenOptions::new().write(true).create_new(true).open(destination)?;
    drop(reservation);
    match std::fs::rename(staging,destination){
        Ok(())=>Ok(()),
        Err(e)=>{let _=std::fs::remove_file(destination);Err(e)}
    }
}

fn publish_without_replace(staging:&std::path::Path,destination:&std::path::Path)->std::io::Result<()>{
    #[cfg(target_os="android")]
    {publish_reserved(staging,destination)}
    #[cfg(not(target_os="android"))]
    {std::fs::hard_link(staging,destination)}
}

/// Publish a completed staging file without replacing an existing destination.
 /// Staging must be on the same filesystem.
pub fn publish_unique_output(staging:&std::path::Path,requested:&std::path::Path)->std::io::Result<std::path::PathBuf>{
    use std::io::{Error,ErrorKind};
    let stem=requested.file_stem().ok_or_else(||Error::new(ErrorKind::InvalidInput,"missing filename"))?;
    let parent=requested.parent().unwrap_or_else(||std::path::Path::new("."));
    for n in 0..10000{
        let candidate=if n==0{requested.to_path_buf()}else{
            let mut name=stem.to_os_string();
            name.push(format!(" ({n})"));
            if let Some(ext)=requested.extension(){name.push(".");name.push(ext);}
            parent.join(name)
        };
        match publish_without_replace(staging,&candidate){
            Ok(())=>return Ok(candidate),
            Err(e) if e.kind()==ErrorKind::AlreadyExists=>continue,
            Err(e)=>return Err(e),
        }
    }
    Err(Error::new(ErrorKind::AlreadyExists,"output name limit reached"))
}
#[cfg(test)]
mod unique_output_tests{
    use super::*;
    #[test]
    fn android_reservation_preserves_existing_and_cleans_up_on_failure(){
        let dir=std::env::temp_dir().join(format!("convertit-reserve-{}-{}",std::process::id(),NEXT_TASK_ID.fetch_add(1,std::sync::atomic::Ordering::Relaxed)));
        std::fs::create_dir(&dir).unwrap();
        let _cleanup=OutputStage(dir.clone());
        let stage=dir.join("stage");
        let existing=dir.join("existing.mp3");
        let fresh=dir.join("fresh.mp3");
        std::fs::write(&stage,b"new").unwrap();
        std::fs::write(&existing,b"old").unwrap();
        assert_eq!(publish_reserved(&stage,&existing).unwrap_err().kind(),std::io::ErrorKind::AlreadyExists);
        assert_eq!(std::fs::read(&existing).unwrap(),b"old");
        assert_eq!(std::fs::read(&stage).unwrap(),b"new");
        publish_reserved(&stage,&fresh).unwrap();
        assert_eq!(std::fs::read(&fresh).unwrap(),b"new");
        assert!(!stage.exists());
        let failed=dir.join("failed.mp3");
        assert!(publish_reserved(&stage,&failed).is_err());
        assert!(!failed.exists());
    }
    #[test]
    fn preserves_existing_output(){
        let dir=std::env::temp_dir().join(format!("convertit-output-{}-{}",std::process::id(),NEXT_TASK_ID.fetch_add(1,std::sync::atomic::Ordering::Relaxed)));
        std::fs::create_dir(&dir).unwrap();
        let stage=dir.join("stage");let dest=dir.join("audio.mp3");
        std::fs::write(&stage,b"new").unwrap();std::fs::write(&dest,b"old").unwrap();
        let actual=publish_unique_output(&stage,&dest).unwrap();
        assert_eq!(actual,dir.join("audio (1).mp3"));
        assert_eq!(std::fs::read(&dest).unwrap(),b"old");
        assert_eq!(std::fs::read(&actual).unwrap(),b"new");
        std::fs::remove_dir_all(dir).unwrap();
    }
}

struct OutputStage(std::path::PathBuf);
impl OutputStage{
    fn new(output:&std::path::Path)->std::io::Result<Self>{
        let parent=output.parent().filter(|p|!p.as_os_str().is_empty()).unwrap_or(std::path::Path::new("."));
        for _ in 0..128{
            let id=NEXT_TASK_ID.fetch_add(1,std::sync::atomic::Ordering::Relaxed);
            let path=parent.join(format!(".convertit-output-{}-{id}",std::process::id()));
            let mut builder=std::fs::DirBuilder::new();
            #[cfg(unix)] {use std::os::unix::fs::DirBuilderExt;builder.mode(0o700);}
            match builder.create(&path){
                Ok(())=>return Ok(Self(path)),
                Err(e) if e.kind()==std::io::ErrorKind::AlreadyExists=>continue,
                Err(e)=>return Err(e),
            }
        }
        Err(std::io::Error::new(std::io::ErrorKind::AlreadyExists,"output staging directory unavailable"))
    }
}
impl Drop for OutputStage{fn drop(&mut self){let _=std::fs::remove_dir_all(&self.0);}}

impl BatchQueue{
    pub fn actual_output(&self,id:u64)->Option<std::path::PathBuf>{
        self.manager.get(id).and_then(|t|t.actual_output())
    }
}

#[cfg(test)]
mod audio_roundtrip_tests {
    use super::*;
    #[test]
    fn flac_24bit_roundtrip_preserves_pcm() {
        let dir=std::env::temp_dir().join(format!("convertit-roundtrip-{}-{}",std::process::id(),NEXT_TASK_ID.fetch_add(1,std::sync::atomic::Ordering::Relaxed)));
        std::fs::create_dir(&dir).unwrap();
        let _cleanup=OutputStage(dir.clone());
        let source=dir.join("source.wav");
        let target=dir.join("result.flac");
        let samples:Vec<i32>=(0..4096).map(|i| ((i*7919)%16777216)-8388608).collect();
        let mut wav=Vec::new();
        let bytes=(samples.len()*3) as u32;
        wav.extend_from_slice(b"RIFF");wav.extend_from_slice(&(36+bytes).to_le_bytes());
        wav.extend_from_slice(b"WAVEfmt ");wav.extend_from_slice(&16u32.to_le_bytes());
        wav.extend_from_slice(&1u16.to_le_bytes());wav.extend_from_slice(&1u16.to_le_bytes());
        wav.extend_from_slice(&48000u32.to_le_bytes());wav.extend_from_slice(&144000u32.to_le_bytes());
        wav.extend_from_slice(&3u16.to_le_bytes());wav.extend_from_slice(&24u16.to_le_bytes());
        wav.extend_from_slice(b"data");wav.extend_from_slice(&bytes.to_le_bytes());
        for x in &samples {wav.extend_from_slice(&x.to_le_bytes()[..3]);}
        std::fs::write(&source,wav).unwrap();
        assert!(encode_precision_flac(source.to_str().unwrap(),&target,FlacOptions{
            sample_rate:Some(48000),layout:ChannelLayout::standard(1),depth:Some(WavDepth::I24),
            compression:5,quality:ResampleQuality::Standard,dither:Dither::Off
        },||true).is_ok(),"FLAC encoding failed");
        let mut actual=Vec::new();
        assert!(decode_f64(target.to_str().unwrap(),48000,1,|pcm|{
            actual.extend(pcm.iter().map(|x|(x*8388608.0).round() as i32));true
        }).is_ok(),"FLAC decoding failed");
        assert_eq!(actual,samples);
    }
}

#[cfg(test)]
mod mp3_roundtrip_tests {
    use super::*;
    #[test]
    fn mp3_rate_modes_decode_nonempty_audio() {
        let dir=std::env::temp_dir().join(format!("convertit-mp3-{}-{}",std::process::id(),NEXT_TASK_ID.fetch_add(1,std::sync::atomic::Ordering::Relaxed)));
        std::fs::create_dir(&dir).unwrap();
        let _cleanup=OutputStage(dir.clone());
        let source=dir.join("source.wav");
        let rate=44100u32;
        let mut wav=Vec::new();
        let bytes=rate*2;
        wav.extend_from_slice(b"RIFF");wav.extend_from_slice(&(36+bytes).to_le_bytes());
        wav.extend_from_slice(b"WAVEfmt ");wav.extend_from_slice(&16u32.to_le_bytes());
        wav.extend_from_slice(&1u16.to_le_bytes());wav.extend_from_slice(&1u16.to_le_bytes());
        wav.extend_from_slice(&rate.to_le_bytes());wav.extend_from_slice(&(rate*2).to_le_bytes());
        wav.extend_from_slice(&2u16.to_le_bytes());wav.extend_from_slice(&16u16.to_le_bytes());
        wav.extend_from_slice(b"data");wav.extend_from_slice(&bytes.to_le_bytes());
        for i in 0..rate {
            let x=(12000.0*(2.0*std::f64::consts::PI*440.0*i as f64/rate as f64).sin()) as i16;
            wav.extend_from_slice(&x.to_le_bytes());
        }
        std::fs::write(&source,wav).unwrap();
        for (name,control) in [("cbr",Mp3RateControl::Cbr(128)),("vbr",Mp3RateControl::Vbr(2)),("abr",Mp3RateControl::Abr(128))] {
            let target=dir.join(format!("{name}.mp3"));
            assert!(encode_mp3_mode(source.to_str().unwrap(),&target,rate,1,control,ResampleQuality::Standard,||true).is_ok(),"{name} encode failed");
            let mut count=0usize;
            let mut energy=0.0;
            assert!(decode_f64(target.to_str().unwrap(),rate,1,|pcm|{
                count+=pcm.len();energy+=pcm.iter().map(|x|x*x).sum::<f64>();true
            }).is_ok(),"{name} decode failed");
            assert!((42000..=47000).contains(&count),"{name} unexpected sample count {count}");
            assert!(energy/count as f64>0.01,"{name} silent output");
        }
    }
}

#[cfg(test)]
mod wav_roundtrip_tests {
    use super::*;
    #[test]
    fn all_wav_depths_roundtrip() {
        let dir=std::env::temp_dir().join(format!("convertit-wav-{}-{}",std::process::id(),NEXT_TASK_ID.fetch_add(1,std::sync::atomic::Ordering::Relaxed)));
        std::fs::create_dir(&dir).unwrap();
        let _cleanup=OutputStage(dir.clone());
        let source=dir.join("source.wav");
        let samples:Vec<f64>=(0..4096).map(|i| ((i*7919%65536) as f64-32768.0)/32768.0).collect();
        let mut wav=precision_header(48000,1,WavDepth::F64,(samples.len()*8) as u64);
        for x in &samples {wav.extend_from_slice(&x.to_le_bytes());}
        std::fs::write(&source,wav).unwrap();
        for depth in [WavDepth::U8,WavDepth::I16,WavDepth::I24,WavDepth::I32,WavDepth::F32,WavDepth::F64] {
            let target=dir.join(format!("result-{depth:?}.wav"));
            assert!(encode_precision_wav(source.to_str().unwrap(),&target,48000,1,depth,||true).is_ok(),"{depth:?} encode failed");
            let mut actual=Vec::new();
            assert!(decode_f64(target.to_str().unwrap(),48000,1,|pcm|{actual.extend_from_slice(pcm);true}).is_ok(),"{depth:?} decode failed");
            assert_eq!(actual.len(),samples.len());
            for (a,b) in actual.iter().zip(&samples) {
                let expected=if depth.float(){
                    if depth.bits()==32{*b as f32 as f64}else{*b}
                }else{
                    let scale=(1u64<<(depth.bits()-1)) as f64;
                    (*b*scale).round().clamp(-scale,scale-1.0)/scale
                };
                assert!((*a-expected).abs()<=1e-12,"{depth:?}: {a} != {expected}");
            }
        }
    }
}

#[cfg(test)]
mod flac_depth_tests {
    use super::*;
    #[test]
    fn flac_integer_depths_preserve_precision_or_reject() {
        let dir=std::env::temp_dir().join(format!("convertit-flac-depth-{}-{}",std::process::id(),NEXT_TASK_ID.fetch_add(1,std::sync::atomic::Ordering::Relaxed)));
        std::fs::create_dir(&dir).unwrap();
        let _cleanup=OutputStage(dir.clone());
        let layout=ChannelLayout::standard(1).unwrap();
        for depth in [WavDepth::U8,WavDepth::I16,WavDepth::I24,WavDepth::I32] {
            let scale=(1u64<<(depth.bits()-1)) as f64;
            let samples:Vec<f64>=(0..4096u64).map(|i| ((i.wrapping_mul(2654435761) % (2*scale as u64)) as f64-scale)/scale).collect();
            let source=dir.join(format!("source-{depth:?}.wav"));
            let target=dir.join(format!("target-{depth:?}.flac"));
            let mut wav=precision_header(48000,1,WavDepth::F64,(samples.len()*8) as u64);
            for x in &samples {wav.extend_from_slice(&x.to_le_bytes());}
            std::fs::write(&source,wav).unwrap();
            let supported=probe_flac_capability(48000,layout,depth,5).is_ok();
            let result=encode_precision_flac(source.to_str().unwrap(),&target,FlacOptions{
                sample_rate:Some(48000),layout:Some(layout),depth:Some(depth),
                compression:5,quality:ResampleQuality::Standard,dither:Dither::Off
            },||true);
            if !supported {
                assert!(!matches!(depth,WavDepth::I16|WavDepth::I24),"required FLAC depth unavailable");
                assert!(result.is_err() && !target.exists(),"unsupported depth must not publish");
                continue;
            }
            assert!(result.is_ok(),"{depth:?} encoding failed");
            let info=probe_source(target.to_str().unwrap()).unwrap();
            assert_eq!(info.source_bits,Some(u32::from(depth.bits())),"silent bit depth change");
            let mut actual=Vec::new();
            assert!(decode_f64(target.to_str().unwrap(),48000,1,|pcm|{actual.extend_from_slice(pcm);true}).is_ok());
            assert_eq!(actual,samples,"{depth:?} PCM mismatch");
        }
    }
}

#[cfg(test)]
mod aac_roundtrip_tests {
    use super::*;
    #[test]
    fn aac_and_m4a_rate_modes_roundtrip() {
        let dir=std::env::temp_dir().join(format!("convertit-aac-{}-{}",std::process::id(),NEXT_TASK_ID.fetch_add(1,std::sync::atomic::Ordering::Relaxed)));
        std::fs::create_dir(&dir).unwrap();
        let _cleanup=OutputStage(dir.clone());
        let source=dir.join("source.wav");
        let rate=48000u32;
        let mut wav=precision_header(rate,2,WavDepth::F64,u64::from(rate)*16);
        for i in 0..rate {
            for hz in [440.0,660.0] {
                let x=0.4*(2.0*std::f64::consts::PI*hz*i as f64/rate as f64).sin();
                wav.extend_from_slice(&x.to_le_bytes());
            }
        }
        std::fs::write(&source,wav).unwrap();
        for (format,ext) in [(OutputFormat::Aac,"aac"),(OutputFormat::M4a,"m4a")] {
            for (name,control) in [("bitrate",RateControl::TargetBitrate(128)),("quality",RateControl::QualityVbr(2))] {
                let target=dir.join(format!("{name}.{ext}"));
                let options=LossyOptions{format,sample_rate:rate,channels:2,bitrate_kbps:128,quality:ResampleQuality::Standard};
                assert!(encode_lossy_mode(source.to_str().unwrap(),&target,options,control,||true).is_ok(),"{ext} {name} encode failed");
                let info=probe(target.to_str().unwrap()).unwrap();
                assert_eq!(info.sample_rate,rate);
                assert_eq!(info.channels,2);
                let mut frames=0usize;
                let mut energy=[0.0;2];
                assert!(decode_f64(target.to_str().unwrap(),rate,2,|pcm|{
                    for pair in pcm.chunks_exact(2){frames+=1;energy[0]+=pair[0]*pair[0];energy[1]+=pair[1]*pair[1];}
                    true
                }).is_ok(),"{ext} {name} decode failed");
                assert!((46000..=52000).contains(&frames),"{ext} {name} unexpected duration");
                assert!(energy.iter().all(|e|*e/frames as f64>0.01),"{ext} {name} silent channel");
            }
        }
    }
}

#[cfg(test)]
mod ogg_roundtrip_tests {
    use super::*;
    #[test]
    fn ogg_and_opus_capability_matches_conversion() {
        let dir=std::env::temp_dir().join(format!("convertit-ogg-{}-{}",std::process::id(),NEXT_TASK_ID.fetch_add(1,std::sync::atomic::Ordering::Relaxed)));
        std::fs::create_dir(&dir).unwrap();
        let _cleanup=OutputStage(dir.clone());
        let source=dir.join("source.wav");
        let rate=48000u32;
        let mut wav=precision_header(rate,2,WavDepth::F64,u64::from(rate)*16);
        for i in 0..rate {
            for hz in [440.0,660.0] {
                let x=0.4*(2.0*std::f64::consts::PI*hz*i as f64/rate as f64).sin();
                wav.extend_from_slice(&x.to_le_bytes());
            }
        }
        std::fs::write(&source,wav).unwrap();
        for (format,ext) in [(OutputFormat::Ogg,"ogg"),(OutputFormat::Opus,"opus")] {
            let target=dir.join(format!("result.{ext}"));
            let options=LossyOptions{format,sample_rate:rate,channels:2,bitrate_kbps:128,quality:ResampleQuality::Standard};
            let control=RateControl::TargetBitrate(128);
            let supported=probe_lossy_mode(options,control).is_ok();
            let result=encode_lossy_mode(source.to_str().unwrap(),&target,options,control,||true);
            if !supported {
                eprintln!("{ext}: encoder unavailable in current build");
                assert!(result.is_err() && !target.exists());
                continue;
            }
            assert!(result.is_ok(),"{ext} encode failed");
            let info=probe(target.to_str().unwrap()).unwrap();
            assert_eq!(info.sample_rate,rate);
            assert_eq!(info.channels,2);
            let mut frames=0usize;
            let mut energy=0.0;
            assert!(decode_f64(target.to_str().unwrap(),rate,2,|pcm|{
                frames+=pcm.len()/2;energy+=pcm.iter().map(|x|x*x).sum::<f64>();true
            }).is_ok());
            assert!((46000..=52000).contains(&frames));
            assert!(energy/(frames*2) as f64>0.01);
        }
    }
}

#[cfg(test)]
mod amr_decoder_tests {
    use super::*;
    #[test]
    fn amr_storage_sid_frames_decode() {
        let dir=std::env::temp_dir().join(format!("convertit-amr-{}-{}",std::process::id(),NEXT_TASK_ID.fetch_add(1,std::sync::atomic::Ordering::Relaxed)));
        std::fs::create_dir(&dir).unwrap();
        let _cleanup=OutputStage(dir.clone());
        // AMR storage-format SID frames: FT=8 (NB), FT=9 (WB), Q=1.
        for (name,header,rate,ft,payload) in [
            ("nb",b"#!AMR\n".as_slice(),8000u32,8u8,5usize),
            ("wb",b"#!AMR-WB\n".as_slice(),16000u32,9u8,5usize)
        ] {
            let path=dir.join(format!("{name}.amr"));
            let mut data=header.to_vec();
            for _ in 0..20 {
                data.push((ft<<3)|4);
                data.extend(std::iter::repeat(0u8).take(payload));
            }
            std::fs::write(&path,data).unwrap();
            let info=probe(path.to_str().unwrap()).unwrap();
            assert_eq!(info.sample_rate,rate);
            assert_eq!(info.channels,1);
            let mut samples=0usize;
            assert!(decode_f64(path.to_str().unwrap(),rate,1,|pcm|{
                samples+=pcm.len();true
            }).is_ok(),"{name} decode failed");
            assert_eq!(samples,rate as usize*20/50);
        }
    }
}

#[cfg(test)]
mod metadata_roundtrip_tests {
    use super::*;
    #[test]
    fn unicode_tags_survive_mp3_and_flac() {
        let dir=std::env::temp_dir().join(format!("convertit-tags-{}-{}",std::process::id(),NEXT_TASK_ID.fetch_add(1,std::sync::atomic::Ordering::Relaxed)));
        std::fs::create_dir(&dir).unwrap();
        let _cleanup=OutputStage(dir.clone());
        let source=dir.join("source.wav");
        let rate=44100u32;
        let mut wav=precision_header(rate,1,WavDepth::I16,u64::from(rate)*2);
        for i in 0..rate {
            let x=(10000.0*(2.0*std::f64::consts::PI*440.0*i as f64/rate as f64).sin()) as i16;
            wav.extend_from_slice(&x.to_le_bytes());
        }
        std::fs::write(&source,wav).unwrap();
        let tags:Vec<MetadataTag>=[("title","测试歌曲"),("artist","测试艺术家"),("album","测试专辑"),("date","2026"),("track","3")]
            .into_iter().map(|(key,value)|MetadataTag{key:key.into(),value:value.into(),scope:MetadataScope::Container}).collect();
        let mp3=dir.join("tagged.mp3");
        let flac=dir.join("tagged.flac");
        assert!(encode_mp3_tagged(source.to_str().unwrap(),&mp3,rate,1,Mp3RateControl::Cbr(128),ResampleQuality::Standard,&tags,&[],||true).is_ok());
        assert!(encode_flac_tagged(mp3.to_str().unwrap(),&flac,FlacOptions{
            sample_rate:Some(rate),layout:ChannelLayout::standard(1),depth:Some(WavDepth::I16),
            compression:5,quality:ResampleQuality::Standard,dither:Dither::Off
        },&read_metadata(mp3.to_str().unwrap()).unwrap(),||true).is_ok());
        for path in [&mp3,&flac] {
            let actual=read_metadata(path.to_str().unwrap()).unwrap();
            for tag in &tags {
                assert!(actual.iter().any(|x|x.key.eq_ignore_ascii_case(&tag.key)&&x.value==tag.value),"missing {} in {:?}",tag.key,path);
            }
        }
    }
}


/// Stream normalized interleaved PCM in input order, with optional silence between clips.
/// The sink owns output finalization and cleanup; false cancels the operation.
pub fn concatenate_pcm(
    inputs: &[&str], rate: u32, layout: ChannelLayout, quality: ResampleQuality,
    gap_frames: u64, mut sink: impl FnMut(&[f64]) -> bool,
    mut keep_going: impl FnMut() -> bool,
) -> Result<u64, DecodeError> {
    if inputs.len() < 2 || inputs.iter().any(|p| p.is_empty() || p.contains('\0'))
        || !(8000..=768000).contains(&rate)
        || ChannelLayout::from_mask(u64::from(layout.mask)).is_none() {
        return Err(DecodeError::InvalidArgument);
    }
    let channels = layout.channels() as usize;
    let silence = vec![0.0; 4096 * channels];
    let mut total = 0u64;
    for (index, input) in inputs.iter().enumerate() {
        if !keep_going() { return Err(DecodeError::Interrupted); }
        if index != 0 {
            let mut remaining = gap_frames;
            while remaining > 0 {
                let frames = remaining.min(4096);
                let next = total.checked_add(frames).ok_or(DecodeError::InvalidArgument)?;
                if !keep_going() || !sink(&silence[..frames as usize * channels]) {
                    return Err(DecodeError::Interrupted);
                }
                total = next;
                record_progress_frames(frames,rate);
                remaining -= frames;
            }
        }
        let mut overflow = false;
        let result = decode_f64_quality(input, rate, layout, quality, |pcm| {
            if pcm.len() % channels != 0 { overflow = true; return false; }
            let Some(next) = total.checked_add((pcm.len() / channels) as u64) else {
                overflow = true; return false;
            };
            if !keep_going() || !sink(pcm) { return false; }
            total = next;
            true
        });
        if overflow { return Err(DecodeError::InvalidArgument); }
        result?;
    }
    Ok(total)
}

#[cfg(test)]
mod concatenate_tests {
    use super::*;
    #[test]
    fn validates_inputs_and_cancels_before_decode() {
        let layout = ChannelLayout::standard(2).unwrap();
        assert_eq!(concatenate_pcm(&["a"], 48000, layout, ResampleQuality::Standard, 0, |_| true, || true), Err(DecodeError::InvalidArgument));
        assert_eq!(concatenate_pcm(&["a", "b"], 48000, layout, ResampleQuality::Standard, 0, |_| true, || false), Err(DecodeError::Interrupted));
    }
    #[test]
    fn preserves_order_and_inserts_exact_silence() {
        use std::io::Write;
        let dir = std::env::temp_dir().join(format!("convertit-concat-{}", std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        struct Cleanup(std::path::PathBuf);
        impl Drop for Cleanup { fn drop(&mut self) { let _ = std::fs::remove_dir_all(&self.0); } }
        let _cleanup = Cleanup(dir.clone());
        let a = dir.join("a.wav");
        let b = dir.join("b.wav");
        for (path, value) in [(&a, 8192i16), (&b, -8192i16)] {
            let mut f = std::fs::File::create(path).unwrap();
            f.write_all(&wav_header(16000, 1, 640)).unwrap();
            for _ in 0..320 { f.write_all(&value.to_le_bytes()).unwrap(); }
        }
        let mut pcm = Vec::new();
        let frames = concatenate_pcm(&[a.to_str().unwrap(), b.to_str().unwrap()], 16000,
            ChannelLayout::standard(1).unwrap(), ResampleQuality::Standard, 80,
            |chunk| { pcm.extend_from_slice(chunk); true }, || true).unwrap();
        assert_eq!(frames, 720);
        assert_eq!(pcm.len(), 720);
        assert!(pcm[..320].iter().all(|x| (*x - 0.25).abs() < 1e-9));
        assert!(pcm[320..400].iter().all(|x| *x == 0.0));
        assert!(pcm[400..].iter().all(|x| (*x + 0.25).abs() < 1e-9));
    }
}


/// Write a single WAV/RF64 from normalized clips. Existing files are never overwritten.
/// Auto dither is conservative for mixed sources: apply TPDF to integer output.
pub fn concatenate_wav(
    inputs: &[&str], output: &std::path::Path, rate: u32, layout: ChannelLayout,
    depth: WavDepth, dither: Dither, quality: ResampleQuality, gap_frames: u64,
    mut keep_going: impl FnMut() -> bool,
) -> Result<u64, WavError> {
    use std::{fs::OpenOptions, io::{BufWriter, Write, Seek, SeekFrom}};
    if inputs.len() < 2 || !(8000..=768000).contains(&rate)
        || ChannelLayout::from_mask(u64::from(layout.mask)).is_none() {
        return Err(WavError::InvalidArgument);
    }
    if !keep_going() { return Err(WavError::Decode(DecodeError::Interrupted)); }
    let parent = output.parent().filter(|p| !p.as_os_str().is_empty()).unwrap_or(std::path::Path::new("."));
    check_space(parent, 128)?;
    let file = OpenOptions::new().write(true).create_new(true).open(output).map_err(WavError::Io)?;
    let result = (|| {
        let mut w = BufWriter::new(file);
        w.write_all(&precision_layout_header(rate, layout, depth, 0)).map_err(WavError::Io)?;
        let mut size = 0u64;
        let mut next_check = 0u64;
        let mut error = None;
        let mut bytes = Vec::with_capacity(32768);
        let mut noise = match dither {
            Dither::Tpdf { seed } | Dither::Auto { seed } if !depth.float() =>
                Some(Noise(if seed == 0 { 1 } else { seed })),
            _ => None,
        };
        let frames = concatenate_pcm(inputs, rate, layout, quality, gap_frames, |pcm| {
            for chunk in pcm.chunks(4096) {
                bytes.clear();
                for &x in chunk {
                    depth.append(if let Some(n) = noise.as_mut() { x + n.tpdf(depth.bits()) } else { x }, &mut bytes);
                }
                let Some(next) = size.checked_add(bytes.len() as u64).filter(|n| *n <= u64::MAX - 128) else {
                    error = Some(WavError::TooLarge); return false;
                };
                if size >= next_check {
                    if let Err(e) = check_space(parent, bytes.len() as u64 + 128) { error = Some(e); return false; }
                    next_check = size.saturating_add(1024 * 1024);
                }
                if let Err(e) = w.write_all(&bytes) { error = Some(WavError::Io(e)); return false; }
                size = next;
            }
            true
        }, &mut keep_going);
        if let Some(e) = error { return Err(e); }
        let frames = frames.map_err(WavError::Decode)?;
        if frames == 0 { return Err(WavError::InvalidArgument); }
        if !keep_going() { return Err(WavError::Decode(DecodeError::Interrupted)); }
        if size & 1 != 0 { w.write_all(&[0]).map_err(WavError::Io)?; }
        w.seek(SeekFrom::Start(0)).map_err(WavError::Io)?;
        w.write_all(&precision_layout_header(rate, layout, depth, size)).map_err(WavError::Io)?;
        w.flush().map_err(WavError::Io)?;
        Ok(frames)
    })();
    if result.is_err() { let _ = std::fs::remove_file(output); }
    result
}

#[cfg(test)]
mod concatenate_wav_tests {
    use super::*;
    #[test]
    fn exports_float_wav_and_cleans_failed_output() {
        use std::io::Write;
        let dir = std::env::temp_dir().join(format!("convertit-concat-wav-{}", std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        struct Cleanup(std::path::PathBuf);
        impl Drop for Cleanup { fn drop(&mut self) { let _ = std::fs::remove_dir_all(&self.0); } }
        let _cleanup = Cleanup(dir.clone());
        let a = dir.join("a.wav");
        let out = dir.join("out.wav");
        let bad = dir.join("bad.wav");
        let mut f = std::fs::File::create(&a).unwrap();
        f.write_all(&wav_header(16000, 1, 640)).unwrap();
        for _ in 0..320 { f.write_all(&8192i16.to_le_bytes()).unwrap(); }
        drop(f);
        let input = a.to_str().unwrap();
        let layout = ChannelLayout::standard(1).unwrap();
        assert_eq!(concatenate_wav(&[input,input], &out, 16000, layout, WavDepth::F64,
            Dither::Off, ResampleQuality::Standard, 80, || true).unwrap(), 720);
        let mut pcm = Vec::new();
        decode_f64_quality(out.to_str().unwrap(),16000,layout,ResampleQuality::Standard,
            |x| { pcm.extend_from_slice(x); true }).unwrap();
        assert_eq!(pcm.len(),720);
        assert!(pcm[..320].iter().all(|x| (*x-0.25).abs()<1e-9));
        assert!(pcm[320..400].iter().all(|x| *x==0.0));
        assert!(pcm[400..].iter().all(|x| (*x-0.25).abs()<1e-9));
        let original = std::fs::read(&out).unwrap();
        assert!(concatenate_wav(&[input,input], &out,16000,layout,WavDepth::I16,
            Dither::Off,ResampleQuality::Standard,0,||true).is_err());
        assert_eq!(std::fs::read(&out).unwrap(),original);
        assert!(concatenate_wav(&[input,dir.join("missing.wav").to_str().unwrap()], &bad,16000,layout,WavDepth::I16,
            Dither::Off,ResampleQuality::Standard,0,||true).is_err());
        assert!(!bad.exists());
    }
}

/// Stream multiple clips directly into one FLAC encoder. Output settings must be explicit.
pub fn concatenate_flac(inputs:&[&str],output:&std::path::Path,options:FlacOptions,tags:&[MetadataTag],covers:&[CoverArt],gap_frames:u64,
    mut keep_going:impl FnMut()->bool)->Result<u64,WavError>{
    let pictures=native_covers(covers)?;
    let native_tags=NativeTags::new(tags)?;
    if inputs.len()<2 {return Err(WavError::InvalidArgument);}
    if !keep_going(){return Err(WavError::Decode(DecodeError::Interrupted));}
    let rate=options.sample_rate.ok_or(WavError::InvalidArgument)?;
    let layout=options.layout.ok_or(WavError::InvalidArgument)?;
    let depth=options.depth.ok_or(WavError::InvalidArgument)?;
    if !matches!(depth,WavDepth::U8|WavDepth::I16|WavDepth::I24|WavDepth::I32) || !(8000..=655350).contains(&rate)
        || options.compression > 8 || ChannelLayout::from_mask(u64::from(layout.mask)).is_none() {
        return Err(WavError::InvalidArgument);
    }
    probe_flac_capability(rate,layout,depth,options.compression).map_err(WavError::Decode)?;
    let channels = layout.channels() as usize;
    let path = CString::new(output.to_str().ok_or(WavError::InvalidArgument)?).map_err(|_| WavError::InvalidArgument)?;
    let parent = output.parent().filter(|p| !p.as_os_str().is_empty()).unwrap_or(std::path::Path::new("."));
    check_space(parent,65536)?;
    // Reserve the destination exclusively before passing its path to the muxer.
    drop(std::fs::OpenOptions::new().write(true).create_new(true).open(output).map_err(WavError::Io)?);
    let result = (|| {
        let mut ptr = std::ptr::null_mut();
        let status = unsafe { convertit_flac_open_with_covers(&mut ptr,path.as_ptr(),rate as i32,channels as i32,
            depth.bits() as i32,u64::from(layout.mask),options.compression as i32,native_tags.keys.as_ptr(),native_tags.values.as_ptr(),native_tags.keys.len() as i32,pictures.as_ptr(),pictures.len() as i32) };
        if status < 0 { return Err(WavError::Decode(DecodeError::Native(status))); }
        if ptr.is_null() { return Err(WavError::InvalidArgument); }
        let encoder = FlacEncoder(ptr);
        let dither = match options.dither {
            Dither::Auto {seed} => Dither::Tpdf {seed},
            other => other,
        };
        let mut noise = match dither { Dither::Tpdf{seed} => Some(Noise(seed.max(1))), _ => None };
        let mut pcm = Vec::with_capacity(4096*channels);
        let mut error = None;
        let mut samples_since_check = 0usize;
        let decoded = concatenate_pcm(inputs,rate,layout,options.quality,gap_frames,|samples| {
            for chunk in samples.chunks(4096*channels) {
                if chunk.len()%channels != 0 { error=Some(WavError::InvalidArgument); return false; }
                if samples_since_check == 0 || samples_since_check >= 262144 {
                    if let Err(e)=check_space(parent,65536) {error=Some(e);return false;}
                    samples_since_check=0;
                }
                samples_since_check+=chunk.len();
                pcm.clear();
                pcm.extend(chunk.iter().map(|&x| {
                    let x = if let Some(n)=noise.as_mut() {x+n.tpdf(depth.bits())} else {x};
                    flac_quantize(x,depth.bits())
                }));
                let ret=unsafe {convertit_flac_write(encoder.0,pcm.as_ptr(),(pcm.len()/channels) as i32)};
                if ret<0 {error=Some(WavError::Decode(DecodeError::Native(ret)));return false;}
            }
            true
        }, &mut keep_going);
        if let Some(e)=error {return Err(e);}
        let frames=decoded.map_err(WavError::Decode)?;
        if frames==0 {return Err(WavError::InvalidArgument);}
        if !keep_going(){return Err(WavError::Decode(DecodeError::Interrupted));}
        let ret=unsafe {convertit_encoder_finish(encoder.0)};
        if ret<0 {return Err(WavError::Decode(DecodeError::Native(ret)));}
        Ok(frames)
    })();
    if result.is_err() {let _=std::fs::remove_file(output);}
    result
}

#[cfg(test)]
mod concatenate_codec_tests {
    use super::*;
    #[test]
    fn flac_and_mp3_concatenation() {
        use std::io::Write;
        let dir=std::env::temp_dir().join(format!("convertit-concat-codecs-{}",std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        struct Cleanup(std::path::PathBuf);
        impl Drop for Cleanup {fn drop(&mut self){let _=std::fs::remove_dir_all(&self.0);}}
        let _cleanup=Cleanup(dir.clone());
        let a=dir.join("a.wav");
        let mut f=std::fs::File::create(&a).unwrap();
        f.write_all(&wav_header(16000,1,6400)).unwrap();
        for _ in 0..3200 {f.write_all(&8192i16.to_le_bytes()).unwrap();}
        drop(f);
        let input=a.to_str().unwrap();
        let layout=ChannelLayout::standard(1).unwrap();
        let out=dir.join("out.flac");
        let options=FlacOptions{sample_rate:Some(16000),layout:Some(layout),depth:Some(WavDepth::I24),compression:5,quality:ResampleQuality::Standard,dither:Dither::Off};
        assert_eq!(concatenate_flac(&[input,input],&out,options,&[],&[],160,||true).unwrap(),6560);
        let mut pcm=Vec::new();
        decode_f64_quality(out.to_str().unwrap(),16000,layout,ResampleQuality::Standard,|x|{pcm.extend_from_slice(x);true}).unwrap();
        assert_eq!(pcm.len(),6560);
        assert!(pcm[..3200].iter().all(|x|(*x-0.25).abs()<1e-9));
        assert!(pcm[3200..3360].iter().all(|x|*x==0.0));
        assert!(pcm[3360..].iter().all(|x|(*x-0.25).abs()<1e-9));
        for (i,mode) in [Mp3RateControl::Cbr(64),Mp3RateControl::Vbr(4),Mp3RateControl::Abr(64)].into_iter().enumerate(){
            let out=dir.join(format!("{i}.mp3"));
            assert_eq!(concatenate_mp3(&[input,input],&out,16000,1,mode,ResampleQuality::Standard,&[],&[],160,||true).unwrap(),6560);
            let mut count=0;
            decode_f64_quality(out.to_str().unwrap(),16000,layout,ResampleQuality::Standard,|x|{count+=x.len();true}).unwrap();
            assert_eq!(count,6560);
        }
    }
}

/// Encode ordered clips through one lossy encoder session.
pub fn concatenate_lossy(inputs:&[&str],output:&std::path::Path,options:LossyOptions,control:RateControl,tags:&[MetadataTag],covers:&[CoverArt],gap_frames:u64,
    mut keep_going:impl FnMut()->bool)->Result<u64,WavError>{
    if inputs.len()<2{return Err(WavError::InvalidArgument);}
    if !keep_going(){return Err(WavError::Decode(DecodeError::Interrupted));}
    if !covers.is_empty() && options.format!=OutputFormat::M4a{return Err(WavError::InvalidArgument);}
    let pictures=native_covers(covers)?;
    if options.format==OutputFormat::Aac && !tags.is_empty(){return Err(WavError::InvalidArgument);}
    let native_tags=NativeTags::new(tags)?;
    let (format,bitrate,mode,quality)=rate_control_params(options,control).map_err(WavError::Decode)?;
    probe_lossy_mode(options,control).map_err(WavError::Decode)?;
    let layout=ChannelLayout::standard(options.channels).ok_or(WavError::InvalidArgument)?;
    let channels=options.channels as usize;
    let path=CString::new(output.to_str().ok_or(WavError::InvalidArgument)?).map_err(|_|WavError::InvalidArgument)?;
    let parent=output.parent().filter(|p|!p.as_os_str().is_empty()).unwrap_or(std::path::Path::new("."));
    check_space(parent,65536)?;
    drop(std::fs::OpenOptions::new().write(true).create_new(true).open(output).map_err(WavError::Io)?);
    let result=(|| {
        let mut ptr=std::ptr::null_mut();
        let ret=unsafe {if pictures.is_empty(){convertit_lossy_open_tagged(&mut ptr,path.as_ptr(),format,options.sample_rate as i32,channels as i32,bitrate,mode,quality,native_tags.keys.as_ptr(),native_tags.values.as_ptr(),native_tags.keys.len() as i32)}else{convertit_m4a_open_with_covers(&mut ptr,path.as_ptr(),options.sample_rate as i32,channels as i32,bitrate,mode,quality,native_tags.keys.as_ptr(),native_tags.values.as_ptr(),native_tags.keys.len() as i32,pictures.as_ptr(),pictures.len() as i32)}};
        if ret<0 {return Err(WavError::Decode(DecodeError::Native(ret)));}
        if ptr.is_null(){return Err(WavError::InvalidArgument);}
        let encoder=FlacEncoder(ptr);
        let mut error=None;
        let mut samples_since_check=262144usize;
        let mut wrote=false;
        let decoded=concatenate_pcm(inputs,options.sample_rate,layout,options.quality,gap_frames,|samples|{
            for chunk in samples.chunks(4096*channels) {
                if chunk.len()%channels!=0 {error=Some(WavError::InvalidArgument);return false;}
                if samples_since_check>=262144 {
                    if let Err(e)=check_space(parent,65536){error=Some(e);return false;}
                    samples_since_check=0;
                }
                samples_since_check+=chunk.len();
                let ret=unsafe {convertit_lossy_write_f64(encoder.0,chunk.as_ptr(),(chunk.len()/channels) as i32)};
                if ret<0 {error=Some(WavError::Decode(DecodeError::Native(ret)));return false;}
                wrote=true;
            }
            true
        }, &mut keep_going);
        if let Some(e)=error{return Err(e);}
        let frames=decoded.map_err(WavError::Decode)?;
        if !wrote{return Err(WavError::InvalidArgument);}
        if !keep_going(){return Err(WavError::Decode(DecodeError::Interrupted));}
        let ret=unsafe {convertit_encoder_finish(encoder.0)};
        if ret<0 {return Err(WavError::Decode(DecodeError::Native(ret)));}
        Ok(frames)
    })();
    if result.is_err(){let _=std::fs::remove_file(output);}
    result
}

#[cfg(test)]
mod concatenate_lossy_tests {
    use super::*;
    #[test]
    fn all_lossy_containers_export_and_decode() {
        use std::io::Write;
        let dir=std::env::temp_dir().join(format!("convertit-concat-lossy-{}",std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        struct Cleanup(std::path::PathBuf);
        impl Drop for Cleanup {fn drop(&mut self){let _=std::fs::remove_dir_all(&self.0);}}
        let _cleanup=Cleanup(dir.clone());
        let a=dir.join("a.wav");
        let mut f=std::fs::File::create(&a).unwrap();
        f.write_all(&wav_header(48000,1,48000)).unwrap();
        for i in 0..24000 {let x=(8192.0*(i as f64*0.057595865).sin()) as i16;f.write_all(&x.to_le_bytes()).unwrap();}
        drop(f);
        let input=a.to_str().unwrap();
        for (format,ext) in [(OutputFormat::Aac,"aac"),(OutputFormat::M4a,"m4a"),(OutputFormat::Ogg,"ogg"),(OutputFormat::Opus,"opus")] {
            let out=dir.join(format!("out.{ext}"));
            let options=LossyOptions{format,sample_rate:48000,channels:1,bitrate_kbps:64,quality:ResampleQuality::Standard};
            assert_eq!(concatenate_lossy(&[input,input],&out,options,RateControl::TargetBitrate(64),&[],&[],4800,||true).unwrap(),52800);
            let mut count=0usize;
            decode_f64_quality(out.to_str().unwrap(),48000,ChannelLayout::standard(1).unwrap(),ResampleQuality::Standard,|x|{count+=x.len();true}).unwrap();
            assert!(count.abs_diff(52800)<=4096,"{ext}: decoded {count} frames");
        }
    }
}


/// Unified staged concatenation. SILK clips are decoded into private temporary WAVs;
/// other inputs are streamed directly. Output is published only after success.
pub struct ConcatenationEngine;
impl ConcatenationEngine {
    pub fn concatenate(inputs:&[&str], output:&std::path::Path, target:ConversionTarget,
        gap_frames:u64, mut keep_going:impl FnMut()->bool)
        ->Result<(std::path::PathBuf,u64),ConversionError>{
        use std::io::Read;
        let io=|e|ConversionError::Audio(WavError::Io(e));
        let invalid=||ConversionError::Audio(WavError::InvalidArgument);
        let cancelled=||ConversionError::Audio(WavError::Decode(DecodeError::Interrupted));
        if inputs.len()<2{return Err(invalid());}
        if !keep_going(){return Err(cancelled());}
        ConversionEngine::check_target(&target,None)?;
        let stage=OutputStage::new(output).map_err(io)?;
        let mut prepared=Vec::with_capacity(inputs.len());
        for (index,input) in inputs.iter().enumerate(){
            if !keep_going(){return Err(cancelled());}
            let mut header=Vec::new();
            std::fs::File::open(input).map_err(io)?.take(16).read_to_end(&mut header).map_err(io)?;
            if matches!(crate::detect(&header),crate::Codec::Silk|crate::Codec::TencentSilk){
                #[cfg(feature="silk")]
                {
                    let wav=stage.0.join(format!("silk-{index}.wav"));
                    let source=std::fs::File::open(input).map_err(io)?;
                    let dest=std::fs::OpenOptions::new().write(true).create_new(true).open(&wav).map_err(io)?;
                    crate::silk::decode_wav_cancelable(std::io::BufReader::new(source),std::io::BufWriter::new(dest),&mut keep_going)
                        .map_err(|e|if e.kind()==std::io::ErrorKind::Interrupted{cancelled()}else{io(e)})?;
                    prepared.push(wav.to_str().ok_or_else(invalid)?.to_owned());
                }
                #[cfg(not(feature="silk"))]
                {let _=index;return Err(invalid());}
            }else{prepared.push((*input).to_owned());}
        }
        let paths:Vec<&str>=prepared.iter().map(String::as_str).collect();
        let temp=stage.0.join("merged-output").with_extension(output.extension().unwrap_or_default());
        let frames=match target{
            ConversionTarget::Wav(o)=>concatenate_wav(&paths,&temp,o.sample_rate.ok_or_else(invalid)?,
                o.layout.ok_or_else(invalid)?,o.depth.ok_or_else(invalid)?,o.dither,o.quality,gap_frames,&mut keep_going).map_err(ConversionError::Audio),
            ConversionTarget::Flac(o)=>concatenate_flac(&paths,&temp,o,&[],&[],gap_frames,&mut keep_going).map_err(ConversionError::Audio),
            ConversionTarget::Mp3{rate,channels,control,quality}=>concatenate_mp3(&paths,&temp,rate,channels,control,quality,&[],&[],gap_frames,&mut keep_going).map_err(ConversionError::Mp3),
            ConversionTarget::Lossy{options,control}=>concatenate_lossy(&paths,&temp,options,control,&[],&[],gap_frames,&mut keep_going).map_err(ConversionError::Audio),
        }?;
        if !keep_going(){return Err(cancelled());}
        let actual=publish_unique_output(&temp,output).map_err(io)?;
        Ok((actual,frames))
    }
}


impl ConcatenationEngine {
    pub fn concatenate_with_progress(inputs:&[&str],output:&std::path::Path,target:ConversionTarget,
        gap_frames:u64,mut keep_going:impl FnMut()->bool,mut notify:impl FnMut(ConversionProgress))
        ->Result<(std::path::PathBuf,u64),ConversionError>{
        let active=PROGRESS_COUNTER.with(|s|{let mut s=s.borrow_mut();if s.is_some(){true}else{*s=Some(ProgressCounter{frames:0,rate:0});false}});
        if active{return Err(ConversionError::Audio(WavError::InvalidArgument));}
        let _guard=ProgressGuard;
        let start=std::time::Instant::now();
        notify(progress_snapshot(ProgressPhase::Preparing,None,start.elapsed()));
        let rate=match &target{
            ConversionTarget::Wav(o)=>o.sample_rate,
            ConversionTarget::Flac(o)=>o.sample_rate,
            ConversionTarget::Mp3{rate,..}=>Some(*rate),
            ConversionTarget::Lossy{options,..}=>Some(options.sample_rate),
        };
        let total=rate.filter(|r|*r>0).and_then(|r|{
            let clips=inputs.iter().try_fold(0u64,|sum,path|sum.checked_add(probe_source(path).ok()?.audio.duration_us?))?;
            let gaps=u128::from(gap_frames)*(inputs.len().saturating_sub(1) as u128);
            let us=u64::try_from(gaps.checked_mul(1000000)?/u128::from(r)).ok()?;
            clips.checked_add(us)
        });
        let mut last=std::time::Instant::now();
        let mut cancelled=false;
        let result=Self::concatenate(inputs,output,target,gap_frames,||{
            if !keep_going(){cancelled=true;return false;}
            if last.elapsed()>=std::time::Duration::from_millis(100){
                notify(progress_snapshot(ProgressPhase::Processing,total,start.elapsed()));
                last=std::time::Instant::now();
            }
            true
        });
        notify(progress_snapshot(if result.is_ok(){ProgressPhase::Completed}else if cancelled{ProgressPhase::Cancelled}else{ProgressPhase::Failed},total,start.elapsed()));
        result
    }
}

#[cfg(test)]
mod concatenation_engine_tests {
    use super::*;
    #[test]
    fn mixed_layout_rate_unique_output_and_progress(){
        let dir=std::env::temp_dir().join(format!("convertit-concat-engine-{}",std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        let _cleanup=OutputStage(dir.clone());
        let a=dir.join("a.wav");
        let b=dir.join("b.wav");
        for (path,rate,channels,value) in [(&a,16000u32,1u32,8192i16),(&b,48000,2,-8192)]{
            let samples=rate/10*channels;
            let mut wav=wav_header(rate,channels,samples*2).to_vec();
            for _ in 0..samples{wav.extend_from_slice(&value.to_le_bytes());}
            std::fs::write(path,wav).unwrap();
        }
        let inputs=[a.to_str().unwrap(),b.to_str().unwrap()];
        let target=||ConversionTarget::Wav(PrecisionWavOptions{sample_rate:Some(48000),layout:ChannelLayout::standard(2),depth:Some(WavDepth::F64),quality:ResampleQuality::Standard,dither:Dither::Off});
        let out=dir.join("merged.wav");
        std::fs::write(&out,b"existing").unwrap();
        let mut progress=Vec::new();
        let (actual,frames)=ConcatenationEngine::concatenate_with_progress(&inputs,&out,target(),480,||true,|p|progress.push(p)).ok().unwrap();
        assert_ne!(actual,out);
        assert_eq!(std::fs::read(&out).unwrap(),b"existing");
        assert_eq!(frames,10080);
        assert_eq!(progress.first().unwrap().phase,ProgressPhase::Preparing);
        let last=progress.last().unwrap();
        assert_eq!(last.phase,ProgressPhase::Completed);
        assert_eq!(last.processed_us,210000);
        assert_eq!(last.percent,Some(100));
        let mut calls=0;
        let cancelled=dir.join("cancelled.wav");
        assert!(ConcatenationEngine::concatenate(&inputs,&cancelled,target(),480,||{calls+=1;calls<5}).is_err());
        assert!(!cancelled.exists());
        assert!(!std::fs::read_dir(&dir).unwrap().any(|e|e.unwrap().file_name().to_string_lossy().starts_with(".convertit-output-")));
    }
}
