//! Streaming integrity verification for locally imported model files.
use sha2::{Digest,Sha256};
use std::{io::{self,Read},path::Path};
#[derive(Debug)]
pub enum VerifyError{Io(io::Error),InvalidDigest,SizeMismatch,DigestMismatch,Cancelled}
impl From<io::Error> for VerifyError{fn from(e:io::Error)->Self{Self::Io(e)}}
pub fn verify(path:&Path,expected_size:u64,expected_sha256:&str,mut keep_going:impl FnMut()->bool,mut progress:impl FnMut(u64,u64))->Result<(),VerifyError>{
    if expected_size==0||expected_sha256.len()!=64||!expected_sha256.bytes().all(|b|b.is_ascii_hexdigit()){return Err(VerifyError::InvalidDigest);}
    if !keep_going(){return Err(VerifyError::Cancelled);}
    let mut file=std::fs::File::open(path)?;
    let meta=file.metadata()?;
    if !meta.is_file()||meta.len()!=expected_size{return Err(VerifyError::SizeMismatch);}
    let mut hash=Sha256::new();
    let mut buffer=vec![0u8;65536];
    let mut total=0u64;
    loop{
        if !keep_going(){return Err(VerifyError::Cancelled);}
        let n=file.read(&mut buffer)?;
        if n==0{break;}
        total=total.checked_add(n as u64).ok_or(VerifyError::SizeMismatch)?;
        if total>expected_size{return Err(VerifyError::SizeMismatch);}
        hash.update(&buffer[..n]);
        progress(total,expected_size);
    }
    if !keep_going(){return Err(VerifyError::Cancelled);}
    if total!=expected_size{return Err(VerifyError::SizeMismatch);}
    if !format!("{:x}",hash.finalize()).eq_ignore_ascii_case(expected_sha256){return Err(VerifyError::DigestMismatch);}
    Ok(())
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn verifies_size_digest_and_cancellation(){
        let path=std::env::temp_dir().join(format!("convertit-model-check-{}",std::process::id()));
        let mut f=std::fs::OpenOptions::new().write(true).create_new(true).open(&path).unwrap();
        struct Cleanup(std::path::PathBuf);
        impl Drop for Cleanup{fn drop(&mut self){let _=std::fs::remove_file(&self.0);}}
        let _cleanup=Cleanup(path.clone());
        use std::io::Write;
        f.write_all(b"abc").unwrap();drop(f);
        let digest="ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        let mut done=0;
        verify(&path,3,digest,||true,|n,_|done=n).unwrap();
        assert_eq!(done,3);
        assert!(matches!(verify(&path,4,digest,||true,|_,_|{}),Err(VerifyError::SizeMismatch)));
        assert!(matches!(verify(&path,3,&"0".repeat(64),||true,|_,_|{}),Err(VerifyError::DigestMismatch)));
        assert!(matches!(verify(&path,3,digest,||false,|_,_|{}),Err(VerifyError::Cancelled)));
    }
}
