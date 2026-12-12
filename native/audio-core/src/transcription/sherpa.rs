//! SenseVoice offline backend. Cancellation is cooperative between calls.
use super::{Language,RecognitionError,Segment};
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
    fn convertit_sherpa_last_error()->*const c_char;
    fn convertit_sherpa_run(p:*mut c_void,pcm:*const f32,n:i32,sink:extern "C" fn(*mut c_void,*const c_char,i32,*const *const c_char,*const f32,*const f32)->i32,opaque:*mut c_void)->i32;
}
fn native_error(default:&str)->RecognitionError{
    let p=unsafe{convertit_sherpa_last_error()};
    let detail=if p.is_null(){String::new()}else{unsafe{CStr::from_ptr(p)}.to_string_lossy().into_owned()};
    RecognitionError::Backend(if detail.is_empty(){default.to_owned()}else{format!("{default}: {detail}")})
}
pub struct Context(NonNull<c_void>);
impl Drop for Context{fn drop(&mut self){unsafe{convertit_sherpa_close(self.0.as_ptr())}}}
#[derive(Default,Debug)]
struct ResultData {text:String,tokens:Vec<TimedToken>}
#[derive(Debug)]
struct TimedToken {text:String,start:f32,duration:Option<f32>}
extern "C" fn collect(p:*mut c_void,text:*const c_char,count:i32,tokens:*const *const c_char,times:*const f32,durations:*const f32)->i32{
    if p.is_null()||text.is_null(){return -1;}
    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(||{
        let text=unsafe{CStr::from_ptr(text)}.to_str().map_err(|_|())?.to_owned();
        let mut result=ResultData{text,tokens:Vec::new()};
        // Borrow C API arrays only during the callback. Invalid timing never discards text.
        if (1..=100000).contains(&count)&&!tokens.is_null()&&!times.is_null(){
            for i in 0..count as usize {
                let ptr=unsafe{*tokens.add(i)};
                if ptr.is_null(){result.tokens.clear();break;}
                let Ok(token)=unsafe{CStr::from_ptr(ptr)}.to_str()else{result.tokens.clear();break;};
                let start=unsafe{*times.add(i)};
                let duration=if durations.is_null(){None}else{Some(unsafe{*durations.add(i)})};
                if !start.is_finite()||start<0.0||duration.is_some_and(|d|!d.is_finite()||d<0.0){
                    result.tokens.clear();break;
                }
                result.tokens.push(TimedToken{text:token.to_owned(),start,duration});
            }
        }
        unsafe{*p.cast::<ResultData>()=result;}
        Ok::<(),()>(())
    })){Ok(Ok(()))=>0,_=>-1}
}
/// Use token starts only when they are valid and the token text matches normalized output.
/// For ITN/homophone changes preserve the complete text and use a conservative single cue.
/// Without durations the end of the last token is unknown; retain the window end.
fn timed_segments(data:ResultData,offset:u64,window_ms:u64)->Vec<Segment>{
    let text=data.text.trim();
    if text.is_empty()||window_ms==0{return Vec::new();}
    let fallback=||vec![Segment{start_ms:offset,end_ms:offset.saturating_add(window_ms),text:text.to_owned()}];
    let t=&data.tokens;
    if t.is_empty(){return fallback();}
    let to_ms=|seconds:f32| (seconds as f64*1000.0).round() as u64;
    let starts:Vec<u64>=t.iter().map(|x|to_ms(x.start)).collect();
    if starts.iter().any(|&x|x>=window_ms)||starts.windows(2).any(|w|w[0]>w[1]){return fallback();}
    let last=t.last().unwrap();
    let end=last.duration.filter(|&d|d>0.0).map(|d|to_ms(last.start+d).min(window_ms)).unwrap_or(window_ms);
    if end<=starts[0]{return fallback();}
    let joined=t.iter().map(|x|x.text.as_str()).collect::<String>();
    if joined.trim()!=text{
        return vec![Segment{start_ms:offset.saturating_add(starts[0]),end_ms:offset.saturating_add(end),text:text.to_owned()}];
    }
    let mut out=Vec::new();
    let mut first=0usize;
    // Split at a real gap or punctuation; never interpolate individual word positions.
    for i in 1..=t.len(){
        let payload=t[first..i].iter().map(|x|x.text.as_str()).collect::<String>();
        let boundary=i==t.len() || (starts[i]>starts[first] &&
            (starts[i].saturating_sub(starts[i-1])>=700 ||
             (payload.chars().count()>=18 && payload.trim_end().ends_with(|c:char|matches!(c,'。'|'！'|'？'|'；'|'.'|'!'|'?'|';')))));
        if !boundary{continue;}
        let upper=if i==t.len(){end}else{starts[i]};
        let stop=t[i-1].duration.filter(|&d|d>0.0).map(|d|to_ms(t[i-1].start+d).min(upper)).unwrap_or(upper);
        if stop<=starts[first]{return fallback();}
        if !payload.trim().is_empty(){
            out.push(Segment{start_ms:offset.saturating_add(starts[first]),end_ms:offset.saturating_add(stop),text:payload.trim().to_owned()});
        }
        first=i;
    }
    if out.is_empty(){fallback()}else{out}
}
// Whisper timestamp-enabled decoder returns complete cues as token entries with durations.
fn whisper_segments(data:ResultData,offset:u64,window_ms:u64)->Vec<Segment>{
    let mut out=Vec::new();
    let mut previous=0u64;
    let valid=!data.tokens.is_empty() && data.tokens.iter().map(|t|t.text.as_str()).collect::<String>().trim()==data.text.trim();
    if valid {
        for token in &data.tokens {
            let Some(duration)=token.duration else{out.clear();break;};
            let start=(token.start as f64*1000.0).round() as u64;
            let end=((token.start+duration) as f64*1000.0).round() as u64;
            if duration<=0.0||start<previous||start>=window_ms||end<=start||end>window_ms+20{
                out.clear();break;
            }
            previous=end.min(window_ms);
            if !token.text.trim().is_empty(){out.push(Segment{start_ms:offset.saturating_add(start),end_ms:offset.saturating_add(previous),text:token.text.trim().to_owned()});}
        }
    }
    if !out.is_empty(){return out;}
    if data.text.trim().is_empty()||window_ms==0{Vec::new()}else{vec![Segment{start_ms:offset,end_ms:offset.saturating_add(window_ms),text:data.text.trim().to_owned()}]}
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
        NonNull::new(unsafe{convertit_sherpa_qnn_open(m.as_ptr(),t.as_ptr(),l.as_ptr(),threads as i32,backend,policy)}).map(Self).ok_or_else(||native_error("QNN model initialization failed; model or runtime may be incompatible"))
    }
    pub fn open(model:&str,tokens:&str,language:Language,threads:u32)->Result<Self,RecognitionError>{
        if !(1..=64).contains(&threads)||!std::path::Path::new(model).is_file()||!std::path::Path::new(tokens).is_file(){return Err(RecognitionError::InvalidArgument);}
        let m=CString::new(model).map_err(|_|RecognitionError::InvalidArgument)?;
        let t=CString::new(tokens).map_err(|_|RecognitionError::InvalidArgument)?;
        let l=CString::new(language.code()).unwrap();
        NonNull::new(unsafe{convertit_sherpa_open(m.as_ptr(),t.as_ptr(),l.as_ptr(),threads as i32)}).map(Self).ok_or_else(||native_error("SenseVoice model load failed"))
    }
    fn recognize_data(&mut self,pcm:&[f32],mut keep_going:impl FnMut()->bool)->Result<ResultData,RecognitionError>{
        if pcm.is_empty()||pcm.len()>480000||pcm.iter().any(|x|!x.is_finite()||x.abs()>1.0){return Err(RecognitionError::InvalidArgument);}
        if !keep_going(){return Err(RecognitionError::Cancelled);}
        let mut result=ResultData::default();
        let rc=unsafe{convertit_sherpa_run(self.0.as_ptr(),pcm.as_ptr(),pcm.len() as i32,collect,(&mut result as *mut ResultData).cast())};
        if !keep_going(){return Err(RecognitionError::Cancelled);}
        if rc!=0{return Err(native_error(&format!("Sherpa error {rc}")));}
        Ok(result)
    }
    pub fn recognize_text(&mut self,pcm:&[f32],keep_going:impl FnMut()->bool)->Result<String,RecognitionError>{
        self.recognize_data(pcm,keep_going).map(|result|result.text)
    }
    pub fn recognize_timed(&mut self,pcm:&[f32],offset:u64,keep_going:impl FnMut()->bool)->Result<Vec<Segment>,RecognitionError>{
        self.recognize_data(pcm,keep_going).map(|data|timed_segments(data,offset,pcm.len() as u64/16))
    }
}

#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn whisper_cue_durations_preserve_gaps(){
        let tokens=vec![TimedToken{text:"hello".into(),start:0.5,duration:Some(0.5)},TimedToken{text:" world".into(),start:2.0,duration:Some(0.5)}];
        let cues=whisper_segments(ResultData{text:"hello world".into(),tokens},10000,5000);
        assert_eq!(cues.len(),2);
        assert_eq!((cues[0].start_ms,cues[0].end_ms),(10500,11000));
        assert_eq!((cues[1].start_ms,cues[1].end_ms),(12000,12500));
        let bad=whisper_segments(ResultData{text:"hello".into(),tokens:vec![TimedToken{text:"hello".into(),start:6.0,duration:Some(1.0)}]},0,5000);
        assert_eq!((bad[0].start_ms,bad[0].end_ms),(0,5000));
    }
    #[test]
    fn native_token_timing_and_fallback(){
        let token=|text:&str,start:f32|TimedToken{text:text.into(),start,duration:None};
        let result=timed_segments(ResultData{text:"你好世界".into(),tokens:vec![token("你好",0.5),token("世界",2.0)]},10000,5000);
        assert_eq!(result.len(),2);
        assert_eq!((result[0].start_ms,result[0].end_ms),(10500,12000));
        assert_eq!((result[1].start_ms,result[1].end_ms),(12000,15000));
        let normalized=timed_segments(ResultData{text:"2026".into(),tokens:vec![token("二零二六",1.0)]},0,5000);
        assert_eq!(normalized[0].text,"2026");
        assert_eq!(normalized[0].start_ms,1000);
        let invalid=timed_segments(ResultData{text:"hello".into(),tokens:vec![token("hello",6.0)]},0,5000);
        assert_eq!(invalid[0].start_ms,0);
        assert_eq!(invalid[0].end_ms,5000);
    }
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
        NonNull::new(pointer).map(|p|Self(Context(p))).ok_or_else(||native_error("Whisper-ONNX initialization failed; verify model pair and provider compatibility"))
    }
    pub fn recognize_text(&mut self,pcm:&[f32],keep_going:impl FnMut()->bool)->Result<String,RecognitionError>{
        self.0.recognize_text(pcm,keep_going)
    }
    pub fn recognize_timed(&mut self,pcm:&[f32],offset:u64,keep_going:impl FnMut()->bool)->Result<Vec<Segment>,RecognitionError>{
        self.0.recognize_data(pcm,keep_going).map(|data|whisper_segments(data,offset,pcm.len() as u64/16))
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
