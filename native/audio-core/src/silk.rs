use std::{ffi::c_void, io::{self, Read, Write, Seek, SeekFrom}, ptr::NonNull};

extern "C" {
    fn convertit_silk_create() -> *mut c_void;
    fn convertit_silk_destroy(state: *mut c_void);
    fn convertit_silk_packet(state: *mut c_void, data: *const u8, len: i32, out: *mut i16, capacity: i32) -> i32;
}
struct Decoder(NonNull<c_void>);
impl Drop for Decoder {
    fn drop(&mut self) { unsafe { convertit_silk_destroy(self.0.as_ptr()) } }
}
fn invalid(msg: &str) -> io::Error { io::Error::new(io::ErrorKind::InvalidData, msg) }

pub fn decode_wav(input: impl Read, output: impl Write + Seek) -> io::Result<()> {
    decode_wav_cancelable(input,output,||true)
}
pub fn decode_wav_cancelable(mut input: impl Read, mut output: impl Write + Seek, mut keep_going: impl FnMut()->bool) -> io::Result<()> {
    let mut first = [0; 1];
    input.read_exact(&mut first)?;
    if first[0] == b'#' {
        let mut prefix = [0;5];
        input.read_exact(&mut prefix)?;
        if &prefix == b"!AMR\n" {
            input.read_exact(&mut first)?;
            if first[0] != 2 { return Err(invalid("Invalid wrapped SILK header")); }
        } else if &prefix == b"!SILK" {
            let mut tail = [0;3];
            input.read_exact(&mut tail)?;
            if &tail != b"_V3" { return Err(invalid("Invalid SILK header")); }
            first[0] = 0;
        } else { return Err(invalid("Invalid SILK header")); }
    }
    let expected: &[u8] = match first[0] {
        2 => b"#!SILK_V3",
        0 => b"",
        _ => return Err(invalid("Invalid SILK header")),
    };
    let mut rest = vec![0; expected.len()];
    input.read_exact(&mut rest)?;
    if rest != expected { return Err(invalid("Invalid SILK header")); }
    let decoder = Decoder(NonNull::new(unsafe { convertit_silk_create() }).ok_or_else(|| invalid("Decoder init failed"))?);
    output.write_all(&[0;44])?;
    let mut size = 0u32;
    let mut packet = [0u8;1024];
    let mut pcm = [0i16;2400];
    loop {
        if !keep_going(){return Err(io::Error::new(io::ErrorKind::Interrupted,"SILK conversion cancelled"));}
        if input.read(&mut first)? == 0 { break; }
        let mut second = [0;1];
        input.read_exact(&mut second)?;
        let len = i16::from_le_bytes([first[0],second[0]]);
        if len == -1 { break; }
        if len <= 0 || len as usize > packet.len() { return Err(invalid("Unsupported packet length")); }
        input.read_exact(&mut packet[..len as usize])?;
        let n = unsafe { convertit_silk_packet(decoder.0.as_ptr(), packet.as_ptr(), len as i32, pcm.as_mut_ptr(), pcm.len() as i32) };
        if n <= 0 || n as usize > pcm.len() { return Err(invalid("SILK decode failed")); }
        size = size.checked_add(n as u32 * 2).filter(|n| *n <= u32::MAX - 36).ok_or_else(|| invalid("WAV too large"))?;
        for sample in &pcm[..n as usize] { output.write_all(&sample.to_le_bytes())?; }
    }
    if size == 0 { return Err(invalid("Empty audio")); }
    output.seek(SeekFrom::Start(0))?;
    output.write_all(b"RIFF")?;
    output.write_all(&(size+36).to_le_bytes())?;
    output.write_all(b"WAVEfmt ")?;
    output.write_all(&16u32.to_le_bytes())?;
    output.write_all(&1u16.to_le_bytes())?;
    output.write_all(&1u16.to_le_bytes())?;
    output.write_all(&24000u32.to_le_bytes())?;
    output.write_all(&48000u32.to_le_bytes())?;
    output.write_all(&2u16.to_le_bytes())?;
    output.write_all(&16u16.to_le_bytes())?;
    output.write_all(b"data")?;
    output.write_all(&size.to_le_bytes())?;
    output.flush()
}
