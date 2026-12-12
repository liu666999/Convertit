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

#[cfg(all(test,not(target_os="android")))]
mod packet_tests {
    use super::*;
    use std::io::Cursor;
    extern "C" {fn convertit_silk_test_packet(pcm:*const i16,out:*mut u8,capacity:i32)->i32;}
    fn packet()->Vec<u8>{
        let pcm:Vec<i16>=(0..480).map(|i|(12000.0*(2.0*std::f64::consts::PI*440.0*i as f64/24000.0).sin()) as i16).collect();
        let mut out=vec![0u8;1024];
        let n=unsafe{convertit_silk_test_packet(pcm.as_ptr(),out.as_mut_ptr(),1024)};
        assert!((1..=1024).contains(&n));
        out.truncate(n as usize);out
    }
    #[test]
    fn encoded_silk_framing_roundtrip(){
        let p=packet();
        let mut baseline=None;
        for header in [b"#!SILK_V3".as_slice(),b"\x02#!SILK_V3".as_slice(),b"#!AMR\n\x02#!SILK_V3".as_slice()] {
            let mut input=header.to_vec();
            for _ in 0..10{input.extend_from_slice(&(p.len() as i16).to_le_bytes());input.extend_from_slice(&p);}
            let mut output=Cursor::new(Vec::new());
            decode_wav(input.as_slice(),&mut output).unwrap();
            let wav=output.into_inner();
            assert_eq!(&wav[..4],b"RIFF");
            assert_eq!(wav.len(),44+480*2*10);
            assert!(wav[44..].iter().any(|&x|x!=0));
            if let Some(ref expected)=baseline{assert_eq!(&wav,expected);}else{baseline=Some(wav);}
            let mut output=Cursor::new(Vec::new());
            assert_eq!(decode_wav_cancelable(input.as_slice(),&mut output,||false).unwrap_err().kind(),io::ErrorKind::Interrupted);
            input.pop();
            assert!(decode_wav(input.as_slice(),Cursor::new(Vec::new())).is_err());
        }
    }
}
