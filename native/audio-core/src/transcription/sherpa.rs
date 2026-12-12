//! SenseVoice offline backend. Cancellation is cooperative between calls.
use super::{Language,RecognitionError};
use std::ffi::{c_char,c_void,CStr,CString};
use std::ptr::NonNull;
extern "C" {
    fn convertit_sherpa_open(model:*const c_char,tokens:*const c_char,language:*const c_char,threads:i32)->*mut c_void;
    #[cfg(feature="sherpa-qnn")]
    fn convertit_sherpa_qnn_flags()->i32;
    #[cfg(feature="sherpa-qnn")]
    fn convertit_sherpa_qnn_open(model:*const c_char,tokens:*const c_char,language:*const c_char,threads:i32,backend:i32,policy:i32)->*mut c_void;
    fn convertit_sherpa_whisper_open(encoder:*const c_char,decoder:*const c_char,tokens:*const c_char,language:*const c_char,threads:i32)->*mut c_void;
    #[cfg(feature="sherpa-qnn")]
    fn convertit_sherpa_whisper_qnn_open(encoder:*const c_char,decoder:*const c_char,tokens:*const c_char,language:*const c_char,threads:i32,backend:i32,policy:i32)->*mut c_void;
    fn convertit_sherpa_close(p:*mut c_void);
    fn convertit_sherpa_run(p:*mut c_void,pcm:*const f32,n:i32,sink:extern "C" fn(*mut c_void,*const c_char)->i32,opaque:*mut c_void)->i32;
}
pub struct Context(NonNull<c_void>);
impl Drop for Context{fn drop(&mut self){unsafe{convertit_sherpa_close(self.0.as_ptr())}}}
extern "C" fn collect(p:*mut c_void,text:*const c_char)->i32{
    if p.is_null()||text.is_null(){return -1;}
    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(||{
        let text=unsafe{CStr::from_ptr(text)}.to_str().map_err(|_|())?;
        unsafe{*p.cast::<String>()=text.to_owned();}
        Ok::<(),()>(())
    })){Ok(Ok(()))=>0,_=>-1}
}
pub fn qnn_flags()->i32{
    #[cfg(feature="sherpa-qnn")]
    {unsafe{convertit_sherpa_qnn_flags()}}
    #[cfg(not(feature="sherpa-qnn"))]
    {0}
}
impl Context{
    #[cfg(feature="sherpa-qnn")]
    pub fn open_qnn(model:&str,tokens:&str,language:Language,threads:u32,backend:i32,policy:i32)->Result<Self,RecognitionError>{
        let flag=match backend{1=>1,2=>2,_=>return Err(RecognitionError::InvalidArgument)};
        if qnn_flags()&flag==0{return Err(RecognitionError::BackendUnavailable);}
        if !(1..=64).contains(&threads)||!std::path::Path::new(model).is_file()||!std::path::Path::new(tokens).is_file(){return Err(RecognitionError::InvalidArgument);}
        let m=CString::new(model).map_err(|_|RecognitionError::InvalidArgument)?;
        let t=CString::new(tokens).map_err(|_|RecognitionError::InvalidArgument)?;
        let l=CString::new(language.code()).unwrap();
        NonNull::new(unsafe{convertit_sherpa_qnn_open(m.as_ptr(),t.as_ptr(),l.as_ptr(),threads as i32,backend,policy)}).map(Self).ok_or_else(||RecognitionError::Backend("QNN model initialization failed; model or runtime may be incompatible".into()))
    }
    pub fn open(model:&str,tokens:&str,language:Language,threads:u32)->Result<Self,RecognitionError>{
        if !(1..=64).contains(&threads)||!std::path::Path::new(model).is_file()||!std::path::Path::new(tokens).is_file(){return Err(RecognitionError::InvalidArgument);}
        let m=CString::new(model).map_err(|_|RecognitionError::InvalidArgument)?;
        let t=CString::new(tokens).map_err(|_|RecognitionError::InvalidArgument)?;
        let l=CString::new(language.code()).unwrap();
        NonNull::new(unsafe{convertit_sherpa_open(m.as_ptr(),t.as_ptr(),l.as_ptr(),threads as i32)}).map(Self).ok_or_else(||RecognitionError::Backend("SenseVoice model load failed".into()))
    }
    /// Text-only until model timestamp semantics are validated.
    pub fn recognize_text(&mut self,pcm:&[f32],mut keep_going:impl FnMut()->bool)->Result<String,RecognitionError>{
        if pcm.is_empty()||pcm.len()>480000||pcm.iter().any(|x|!x.is_finite()||x.abs()>1.0){return Err(RecognitionError::InvalidArgument);}
        if !keep_going(){return Err(RecognitionError::Cancelled);}
        let mut text=String::new();
        let rc=unsafe{convertit_sherpa_run(self.0.as_ptr(),pcm.as_ptr(),pcm.len() as i32,collect,(&mut text as *mut String).cast())};
        if !keep_going(){return Err(RecognitionError::Cancelled);}
        if rc!=0{return Err(RecognitionError::Backend(format!("Sherpa error {rc}")));}
        Ok(text)
    }
}

#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn rejects_missing_model(){
        assert!(matches!(Context::open("","",Language::Chinese,2),Err(RecognitionError::InvalidArgument)));
    }
    #[test]
    #[ignore = "requires SenseVoice model and speech fixture"]
    fn real_sensevoice_inference(){
        let model=std::env::var("SHERPA_TEST_MODEL").unwrap();
        let tokens=std::env::var("SHERPA_TEST_TOKENS").unwrap();
        let bytes=std::fs::read(std::env::var("SHERPA_TEST_PCM").unwrap()).unwrap();
        assert_eq!(bytes.len()%2,0);
        let pcm:Vec<f32>=bytes.chunks_exact(2).map(|x|i16::from_le_bytes([x[0],x[1]]) as f32/32768.0).collect();
        let mut context=Context::open(&model,&tokens,Language::English,2).unwrap();
        let text=context.recognize_text(&pcm,||true).unwrap();
        assert!(text.to_lowercase().contains("country"),"unexpected transcript: {text}");
        assert_eq!(context.recognize_text(&pcm,||false),Err(RecognitionError::Cancelled));
    }
}

pub struct WhisperContext(Context);
impl WhisperContext {
    pub fn open(encoder:&str,decoder:&str,tokens:&str,language:Language,threads:u32,backend:i32)->Result<Self,RecognitionError>{
        Self::open_with_policy(encoder,decoder,tokens,language,threads,backend,1)
    }
    pub fn open_with_policy(encoder:&str,decoder:&str,tokens:&str,language:Language,threads:u32,backend:i32,policy:i32)->Result<Self,RecognitionError>{
        let _=policy;
        if !(1..=64).contains(&threads)||![encoder,decoder,tokens].iter().all(|p|std::path::Path::new(p).is_file()){return Err(RecognitionError::InvalidArgument);}
        let e=CString::new(encoder).map_err(|_|RecognitionError::InvalidArgument)?;
        let d=CString::new(decoder).map_err(|_|RecognitionError::InvalidArgument)?;
        let t=CString::new(tokens).map_err(|_|RecognitionError::InvalidArgument)?;
        let l=CString::new(language.code()).unwrap();
        let pointer=match backend{
            0|4=>unsafe{convertit_sherpa_whisper_open(e.as_ptr(),d.as_ptr(),t.as_ptr(),l.as_ptr(),threads as i32)},
            1|2=>{
                #[cfg(feature="sherpa-qnn")]
                {if qnn_flags()&(1<<(backend-1))==0{return Err(RecognitionError::BackendUnavailable);}
                 unsafe{convertit_sherpa_whisper_qnn_open(e.as_ptr(),d.as_ptr(),t.as_ptr(),l.as_ptr(),threads as i32,backend,policy)}}
                #[cfg(not(feature="sherpa-qnn"))]
                {return Err(RecognitionError::BackendUnavailable);}
            }
            _=>return Err(RecognitionError::InvalidArgument),
        };
        NonNull::new(pointer).map(|p|Self(Context(p))).ok_or_else(||RecognitionError::Backend("Whisper-ONNX initialization failed; verify model pair and provider compatibility".into()))
    }
    pub fn recognize_text(&mut self,pcm:&[f32],keep_going:impl FnMut()->bool)->Result<String,RecognitionError>{
        self.0.recognize_text(pcm,keep_going)
    }
}
#[cfg(test)]
mod whisper_tests{
    use super::*;
    #[test]
    fn missing_files_rejected(){assert!(matches!(WhisperContext::open("","","",Language::Auto,4,4),Err(RecognitionError::InvalidArgument)));}
    #[test]
    #[ignore="requires Sherpa Whisper encoder/decoder/tokens and PCM fixture"]
    fn real_whisper_onnx_inference(){
        let e=std::env::var("SHERPA_WHISPER_ENCODER").unwrap();
        let d=std::env::var("SHERPA_WHISPER_DECODER").unwrap();
        let t=std::env::var("SHERPA_WHISPER_TOKENS").unwrap();
        let bytes=std::fs::read(std::env::var("SHERPA_TEST_PCM").unwrap()).unwrap();
        let pcm:Vec<f32>=bytes.chunks_exact(2).map(|x|i16::from_le_bytes([x[0],x[1]]) as f32/32768.0).collect();
        let mut c=WhisperContext::open(&e,&d,&t,Language::English,2,4).unwrap();
        let result=c.recognize_text(&pcm,||true).unwrap();
        assert!(result.to_lowercase().contains("country"),"unexpected result: {result}");
        assert_eq!(c.recognize_text(&pcm,||false),Err(RecognitionError::Cancelled));
    }
}
