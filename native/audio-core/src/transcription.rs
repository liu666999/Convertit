//! Backend-independent offline transcription results and subtitle export.
#[derive(Clone,Debug,PartialEq,Eq)]
pub struct Segment {
    pub start_ms:u64,
    pub end_ms:u64,
    pub text:String,
}
#[derive(Clone,Copy,Debug,PartialEq,Eq)]
pub enum TranscriptFormat { Txt, Srt, Vtt }
#[derive(Clone,Copy,Debug,PartialEq,Eq)]
pub enum TranscriptError { InvalidTimeline, InvalidText }
fn timestamp(ms:u64,separator:char)->String {
    format!("{:02}:{:02}:{:02}{}{:03}",ms/3600000,ms/60000%60,ms/1000%60,separator,ms%1000)
}
pub fn render(segments:&[Segment],format:TranscriptFormat)->Result<String,TranscriptError>{
    use std::fmt::Write;
    let mut output=String::new();
    if format==TranscriptFormat::Vtt{output.push_str("WEBVTT\n\n");}
    let mut previous=0;
    for (index,s) in segments.iter().enumerate(){
        if s.start_ms<previous || s.end_ms<=s.start_ms{return Err(TranscriptError::InvalidTimeline);}
        previous=s.end_ms;
        if s.text.contains('\0'){return Err(TranscriptError::InvalidText);}
        let text=s.text.split_whitespace().collect::<Vec<_>>().join(" ");
        if text.is_empty(){return Err(TranscriptError::InvalidText);}
        match format{
            TranscriptFormat::Txt=>{writeln!(output,"{text}").unwrap();}
            TranscriptFormat::Srt=>{writeln!(output,"{}\n{} --> {}\n{}\n",index+1,timestamp(s.start_ms,','),timestamp(s.end_ms,','),text).unwrap();}
            TranscriptFormat::Vtt=>{
                let text=text.replace('&',"&amp;").replace('<',"&lt;").replace('>',"&gt;");
                writeln!(output,"{} --> {}\n{}\n",timestamp(s.start_ms,'.'),timestamp(s.end_ms,'.'),text).unwrap();
            }
        }
    }
    Ok(output)
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn multilingual_subtitles(){
        let s=[Segment{start_ms:1234,end_ms:3661001,text:"你好 & hello".into()}];
        assert_eq!(render(&s,TranscriptFormat::Txt).unwrap(),"你好 & hello\n");
        assert_eq!(render(&s,TranscriptFormat::Srt).unwrap(),"1\n00:00:01,234 --> 01:01:01,001\n你好 & hello\n\n");
        assert_eq!(render(&s,TranscriptFormat::Vtt).unwrap(),"WEBVTT\n\n00:00:01.234 --> 01:01:01.001\n你好 &amp; hello\n\n");
    }
    #[test]
    fn rejects_invalid_segments(){
        let s=Segment{start_ms:10,end_ms:10,text:"test".into()};
        assert_eq!(render(&[s],TranscriptFormat::Srt),Err(TranscriptError::InvalidTimeline));
        let s=Segment{start_ms:0,end_ms:10,text:"\0".into()};
        assert_eq!(render(&[s],TranscriptFormat::Vtt),Err(TranscriptError::InvalidText));
    }
}

pub const SPEECH_SAMPLE_RATE:u32=16000;
/// Explicit bounded input for mobile memory safety. Never truncate or split silently.
pub const MAX_FULL_WHISPER_SAMPLES:usize=30*60*16000;
/// Bounded PCM chunks with absolute sample offsets. A backend must manage
/// recognition context across chunks; these are not independent utterances.
#[cfg(feature="ffmpeg")]
pub fn stream_speech_pcm(input:&str,chunk_frames:usize,
    mut sink:impl FnMut(u64,&[f32])->bool,mut keep_going:impl FnMut()->bool)
    ->Result<u64,crate::ffmpeg::DecodeError>{
    use crate::ffmpeg::{DecodeError,ChannelLayout,ResampleQuality,decode_f64_quality};
    if !(1600..=480000).contains(&chunk_frames){return Err(DecodeError::InvalidArgument);}
    if !keep_going(){return Err(DecodeError::Interrupted);}
    let mut chunk=Vec::with_capacity(chunk_frames);
    let mut offset=0u64;
    decode_f64_quality(input,SPEECH_SAMPLE_RATE,ChannelLayout::standard(1).ok_or(DecodeError::InvalidArgument)?,ResampleQuality::Standard,|samples|{
        for &sample in samples{
            chunk.push(if sample.is_finite(){sample.clamp(-1.0,1.0) as f32}else{0.0});
            if chunk.len()==chunk_frames{
                if !keep_going()||!sink(offset,&chunk){return false;}
                let Some(next)=offset.checked_add(chunk.len() as u64) else{return false;};
                offset=next;
                chunk.clear();
            }
        }
        keep_going()
    })?;
    if !chunk.is_empty(){
        if !keep_going()||!sink(offset,&chunk){return Err(DecodeError::Interrupted);}
        offset=offset.checked_add(chunk.len() as u64).ok_or(DecodeError::InvalidArgument)?;
    }
    Ok(offset)
}
#[cfg(all(test,feature="ffmpeg"))]
mod pcm_tests{
    use super::*;
    #[test]
    fn speech_pcm_chunks_and_offsets(){
        let dir=std::env::temp_dir().join(format!("convertit-speech-pcm-{}",std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        struct Cleanup(std::path::PathBuf);
        impl Drop for Cleanup{fn drop(&mut self){let _=std::fs::remove_dir_all(&self.0);}}
        let _cleanup=Cleanup(dir.clone());
        let path=dir.join("input.wav");
        let bytes=16000u32*2;
        let mut wav=Vec::new();
        wav.extend_from_slice(b"RIFF");wav.extend_from_slice(&(36+bytes).to_le_bytes());
        wav.extend_from_slice(b"WAVEfmt ");wav.extend_from_slice(&16u32.to_le_bytes());
        wav.extend_from_slice(&1u16.to_le_bytes());wav.extend_from_slice(&1u16.to_le_bytes());
        wav.extend_from_slice(&16000u32.to_le_bytes());wav.extend_from_slice(&32000u32.to_le_bytes());
        wav.extend_from_slice(&2u16.to_le_bytes());wav.extend_from_slice(&16u16.to_le_bytes());
        wav.extend_from_slice(b"data");wav.extend_from_slice(&bytes.to_le_bytes());
        for _ in 0..16000{wav.extend_from_slice(&8192i16.to_le_bytes());}
        std::fs::write(&path,wav).unwrap();
        let mut chunks=Vec::new();
        let total=stream_speech_pcm(path.to_str().unwrap(),3000,|offset,pcm|{
            assert!(pcm.iter().all(|&x|(x-0.25).abs()<1e-6));
            chunks.push((offset,pcm.len()));true
        },||true).unwrap();
        assert_eq!(total,16000);
        assert_eq!(chunks,vec![(0,3000),(3000,3000),(6000,3000),(9000,3000),(12000,3000),(15000,1000)]);
        assert!(stream_speech_pcm(path.to_str().unwrap(),3000,|_,_|false,||true).is_err());
    }
}

#[cfg(feature="whisper")]
pub mod whisper;

#[derive(Clone,Copy,Debug,PartialEq,Eq)]
pub enum EngineKind { Whisper, SherpaOnnx, WhisperOnnx }
#[derive(Clone,Copy,Debug,PartialEq,Eq)]
pub enum Language { Auto, Chinese, English, Japanese, Korean, Cantonese, French, German, Spanish, Russian, Italian, Portuguese, Thai, Vietnamese, Indonesian, Arabic, Hindi, Turkish }
impl Language {
    pub fn code(self)->&'static str{match self{Self::Auto=>"auto",Self::Chinese=>"zh",Self::English=>"en",Self::Japanese=>"ja",Self::Korean=>"ko",Self::Cantonese=>"yue",Self::French=>"fr",Self::German=>"de",Self::Spanish=>"es",Self::Russian=>"ru",Self::Italian=>"it",Self::Portuguese=>"pt",Self::Thai=>"th",Self::Vietnamese=>"vi",Self::Indonesian=>"id",Self::Arabic=>"ar",Self::Hindi=>"hi",Self::Turkish=>"tr"}}
}
#[derive(Debug,PartialEq,Eq)]
pub enum RecognitionError { InvalidArgument, Cancelled, BackendUnavailable, Backend(String), InvalidTimeline }
/// Offline recognizers consume normalized 16 kHz mono PCM. Implementations
/// own model resources and must not retain the borrowed input or callback.
pub trait Recognizer {
    fn kind(&self)->EngineKind;
    fn recognize_chunk(&mut self,pcm:&[f32],offset_ms:u64,language:Language,
        threads:u32,keep_going:&mut dyn FnMut()->bool)->Result<Vec<Segment>,RecognitionError>;
    fn recognize_chunk_with_progress(&mut self,pcm:&[f32],offset_ms:u64,language:Language,
        threads:u32,keep_going:&mut dyn FnMut()->bool,_progress:&mut dyn FnMut(u32))->Result<Vec<Segment>,RecognitionError>{
        self.recognize_chunk(pcm,offset_ms,language,threads,keep_going)
    }
}
#[cfg(feature="whisper")]
impl Recognizer for whisper::Context {
    fn kind(&self)->EngineKind{EngineKind::Whisper}
    fn recognize_chunk(&mut self,pcm:&[f32],offset_ms:u64,language:Language,
        threads:u32,keep_going:&mut dyn FnMut()->bool)->Result<Vec<Segment>,RecognitionError>{
        self.recognize_chunk_with_progress(pcm,offset_ms,language,threads,keep_going,&mut |_|{})
    }
    fn recognize_chunk_with_progress(&mut self,pcm:&[f32],offset_ms:u64,language:Language,
        threads:u32,keep_going:&mut dyn FnMut()->bool,progress:&mut dyn FnMut(u32))->Result<Vec<Segment>,RecognitionError>{
        self.recognize_with_progress(pcm,offset_ms,language.code(),threads,keep_going,progress).map_err(|e|match e{
            whisper::Error::Cancelled=>RecognitionError::Cancelled,
            whisper::Error::InvalidArgument=>RecognitionError::InvalidArgument,
            other=>RecognitionError::Backend(format!("{other:?}")),
        })
    }
}
/// Explicit capability reporting: a planned backend is never reported as available.
pub fn compiled_backend(kind:EngineKind)->bool{
    match kind{EngineKind::Whisper=>cfg!(feature="whisper"),EngineKind::SherpaOnnx|EngineKind::WhisperOnnx=>cfg!(feature="sherpa")}
}
#[cfg(test)]
mod backend_tests {
    use super::*;
    #[test]
    fn reports_compiled_backends(){
        assert_eq!(compiled_backend(EngineKind::Whisper),cfg!(feature="whisper"));
        assert_eq!(compiled_backend(EngineKind::SherpaOnnx),cfg!(feature="sherpa"));
        assert_eq!(Language::Chinese.code(),"zh");
    }
}

#[cfg(feature="sherpa")]
pub mod sherpa;

// Android JNI entry points keep both native inference paths reachable in the cdylib.
// These are internal smoke interfaces, not the final task API.
#[cfg(all(target_os="android",feature="whisper",feature="sherpa"))]
#[no_mangle]
pub extern "system" fn Java_com_convertit_asr_NativeSmoke_transcribe(
    mut env:jni::JNIEnv, _class:jni::objects::JClass,
    engine:jni::sys::jint, model:jni::objects::JString, tokens:jni::objects::JString,
    pcm:jni::objects::JFloatArray
)->jni::sys::jstring{
    let result=std::panic::catch_unwind(std::panic::AssertUnwindSafe(||->Result<String,String>{
        let model:String=env.get_string(&model).map_err(|e|e.to_string())?.into();
        let tokens:String=env.get_string(&tokens).map_err(|e|e.to_string())?.into();
        let n=env.get_array_length(&pcm).map_err(|e|e.to_string())?;
        if !(1..=480000).contains(&n){return Err("Invalid PCM length".into());}
        let mut samples=vec![0f32;n as usize];
        env.get_float_array_region(&pcm,0,&mut samples).map_err(|e|e.to_string())?;
        match engine{
            0=>whisper::Context::open(&model).and_then(|mut c|c.recognize(&samples,0,"auto",2,||true)).map(|s|s.into_iter().map(|x|x.text).collect::<Vec<_>>().join(" ")).map_err(|e|format!("{e:?}")),
            1=>sherpa::Context::open(&model,&tokens,Language::Auto,2).and_then(|mut c|c.recognize_text(&samples,||true)).map_err(|e|format!("{e:?}")),
            _=>Err("Unknown engine".into())
        }
    }));
    match result{
        Ok(Ok(text))=>env.new_string(text).map(|s|s.into_raw()).unwrap_or(std::ptr::null_mut()),
        other=>{let message=match other{Ok(Err(e))=>e,_=>"Native ASR panic".into()};let _=env.throw_new("java/lang/IllegalStateException",message);std::ptr::null_mut()}
    }
}

pub mod models;

pub mod acceleration;

#[cfg(feature="ffmpeg")]
pub fn recognize_file(input:&str, recognizer:&mut dyn Recognizer, language:Language,
    threads:u32, mut keep_going:impl FnMut()->bool, mut progress:impl FnMut(u64))
    ->Result<Vec<Segment>,RecognitionError>{
    recognize_file_with_options(input,recognizer,language,threads,30,false,&mut keep_going,&mut progress)
}
/// Each decoded window must preserve text even if a backend returns unusable timing.
/// Fall back to one cue for that window; do not invent word-level timestamps.
fn append_window(segments:&mut Vec<Segment>,items:Vec<Segment>,start:u64,end:u64)->bool {
    let mut normalized=Vec::new();
    let mut previous=segments.last().map_or(start,|s|s.end_ms).max(start);
    let mut invalid=false;
    let mut texts=Vec::new();
    for item in items {
        if item.text.trim().is_empty(){continue;}
        texts.push(item.text.trim().to_owned());
        let t0=item.start_ms.max(previous).max(start);
        let t1=item.end_ms.min(end);
        if t1<=t0 {invalid=true;continue;}
        normalized.push(Segment{start_ms:t0,end_ms:t1,text:item.text});
        previous=t1;
    }
    if invalid && !texts.is_empty() {
        let t0=segments.last().map_or(start,|s|s.end_ms).max(start);
        if end>t0 {segments.push(Segment{start_ms:t0,end_ms:end,text:texts.join(" ")});}
    } else {segments.extend(normalized);}
    invalid
}

#[derive(Default,Debug)]
struct WindowStats {
    windows:u64, recognized:u64, empty:u64, quiet:u64, timing_fallback:u64,
    decoded_ms:u64, last_text_ms:u64,
    // Only bounded diagnostics; do not retain transcript content.
    empty_ranges:Vec<(u64,u64)>,
}
impl WindowStats {
    fn summary(&self)->String {
        let ranges=self.empty_ranges.iter().map(|(a,b)|format!("{:.2}–{:.2}s",*a as f64/1000.0,*b as f64/1000.0)).collect::<Vec<_>>().join(", ");
        format!("分段 {} · 有文本 {} · 空结果 {} · 静音跳过 {} · 时间戳降级 {} · 实际解码 {:.2}s · 最后文本结束 {:.2}s{}",
            self.windows,self.recognized,self.empty,self.quiet,self.timing_fallback,self.decoded_ms as f64/1000.0,self.last_text_ms as f64/1000.0,
            if ranges.is_empty(){String::new()}else{format!(" · 空结果区间（最多8段） {ranges}")})
    }
}
/// Fixed windows preserve the absolute sample timeline. Quiet-window skipping is opt-in,
/// not speech activity detection; do not use it for quiet or heavily mixed vocals.
#[cfg(feature="ffmpeg")]
pub fn recognize_file_with_options(input:&str, recognizer:&mut dyn Recognizer, language:Language,
    threads:u32, chunk_seconds:u32, skip_quiet:bool, mut keep_going:impl FnMut()->bool, mut progress:impl FnMut(u64))
    ->Result<Vec<Segment>,RecognitionError>{
    recognize_file_with_stats(input,recognizer,language,threads,chunk_seconds,skip_quiet,0,None,false,&mut keep_going,&mut progress)
        .map(|(segments,_)|segments)
}
#[cfg(feature="ffmpeg")]
fn recognize_file_with_stats(input:&str,recognizer:&mut dyn Recognizer,language:Language,
    threads:u32,chunk_seconds:u32,skip_quiet:bool,range_start_ms:u64,range_end_ms:Option<u64>,native_full:bool,
    mut keep_going:impl FnMut()->bool,mut progress:impl FnMut(u64))
    ->Result<(Vec<Segment>,WindowStats),RecognitionError>{
    if !(1..=64).contains(&threads)||!(5..=30).contains(&chunk_seconds){return Err(RecognitionError::InvalidArgument);}
    let mut stats=WindowStats::default();
    let active=std::cell::RefCell::new(&mut keep_going);
    let mut segments:Vec<Segment>=Vec::new();
    let mut failure=None;
    // Pinned Sherpa Whisper truncates at 2950 feature frames. Bound windows to 29s, not 30s.
    let whole=native_full && recognizer.kind()==EngineKind::Whisper;
    let chunk_seconds=if recognizer.kind()==EngineKind::WhisperOnnx{chunk_seconds.min(29)}else{chunk_seconds};
    let first=range_start_ms.checked_mul(16).ok_or(RecognitionError::InvalidArgument)?;
    let limit=range_end_ms.map(|x|x.checked_mul(16).ok_or(RecognitionError::InvalidArgument)).transpose()?;
    if limit.is_some_and(|x|x<=first){return Err(RecognitionError::InvalidArgument);}
    let mut selected=0u64;
    let mut full_pcm=Vec::new();
    let mut reached_end=false;
    let mut process=|offset:u64,pcm:&[f32]|->Result<(),RecognitionError>{
        let start=offset/16;
        let end=offset.saturating_add(pcm.len() as u64)/16;
        stats.windows+=1;
        if skip_quiet && pcm.iter().all(|x|x.abs()<=0.001){
            stats.quiet+=1;progress(end.saturating_sub(range_start_ms));return Ok(());
        }
        let items=recognizer.recognize_chunk_with_progress(pcm,start,language,threads,&mut ||(active.borrow_mut())(),
            &mut |percent|progress(start.saturating_sub(range_start_ms)+(end-start)*u64::from(percent.min(100))/100))?;
        let before=segments.len();
        if append_window(&mut segments,items,start,end){stats.timing_fallback+=1;}
        if segments.len()>before {
            stats.recognized+=1;
            stats.last_text_ms=segments.last().map_or(0,|s|s.end_ms);
        } else {
            stats.empty+=1;
            if stats.empty_ranges.len()<8 {stats.empty_ranges.push((start,end));}
        }
        progress(end.saturating_sub(range_start_ms));
        Ok(())
    };
    let decoded=stream_speech_pcm(input,chunk_seconds as usize*16000,|offset,pcm|{
        let frame_end=offset.saturating_add(pcm.len() as u64);
        let a=offset.max(first);
        let z=frame_end.min(limit.unwrap_or(u64::MAX));
        if z>a {
            let part=&pcm[(a-offset) as usize..(z-offset) as usize];
            selected+=part.len() as u64;
            let result=if whole {
                if full_pcm.len().saturating_add(part.len())>MAX_FULL_WHISPER_SAMPLES {
                    Err(RecognitionError::Backend("Whisper.cpp 完整输入超过30分钟安全上限，请指定识别区间；没有截断或自动切分".into()))
                } else if full_pcm.try_reserve(part.len()).is_err() {
                    Err(RecognitionError::Backend("完整识别内存不足，请指定较短区间".into()))
                } else { full_pcm.extend_from_slice(part); Ok(()) }
            } else {process(a,part)};
            if let Err(e)=result {failure=Some(e);return false;}
        }
        if limit.is_some_and(|x|frame_end>=x) {reached_end=true;return false;}
        true
    },||(active.borrow_mut())());
    if let Some(e)=failure{return Err(e);}
    if !(active.borrow_mut())(){return Err(RecognitionError::Cancelled);}
    match decoded {
        Ok(_)=>{},
        Err(crate::ffmpeg::DecodeError::Interrupted) if reached_end=>{},
        Err(e)=>return Err(RecognitionError::Backend(format!("{e:?}"))),
    }
    if selected==0 {return Err(RecognitionError::Backend("所选识别范围没有音频样本，请检查开始时间".into()));}
    if whole {process(first,&full_pcm)?;}
    drop(process);
    stats.decoded_ms=selected/16;
    Ok((segments,stats))
}

#[cfg(feature="sherpa")]
impl Recognizer for sherpa::Context{
    fn kind(&self)->EngineKind{EngineKind::SherpaOnnx}
    // SenseVoice returns native token starts; missing/invalid timing falls back to the window.
    fn recognize_chunk(&mut self,pcm:&[f32],offset_ms:u64,_language:Language,
        _threads:u32,keep_going:&mut dyn FnMut()->bool)->Result<Vec<Segment>,RecognitionError>{
        self.recognize_timed(pcm,offset_ms,keep_going)
    }
}

#[cfg(all(target_os="android",feature="ffmpeg",any(feature="whisper",feature="sherpa")))]
mod session_cache {
    use super::Recognizer;
    use std::cell::RefCell;
    use std::os::unix::fs::MetadataExt;
    #[derive(PartialEq,Eq,Debug)]
    pub struct FileKey {
        path: String, device:u64, inode:u64, size:u64, mtime:i64, mtime_ns:i64, ctime:i64, ctime_ns:i64,
    }
    impl FileKey {
        pub fn new(path:&str)->Result<Self,String>{
            let meta=std::fs::metadata(path).map_err(|e|format!("Model metadata: {e}"))?;
            if !meta.is_file(){return Err("Model is not a file".into());}
            Ok(Self{path:path.to_owned(),device:meta.dev(),inode:meta.ino(),size:meta.size(),mtime:meta.mtime(),mtime_ns:meta.mtime_nsec(),ctime:meta.ctime(),ctime_ns:meta.ctime_nsec()})
        }
    }
    #[derive(PartialEq,Eq)]
    pub struct Key {pub files:Vec<FileKey>,pub engine:i32,pub language:i32,pub threads:i32,pub preference:i32,pub policy:i32,pub cache_dir:String,pub whisper_timestamps:bool}
    pub struct Entry {pub key:Key,pub backend:Box<dyn Recognizer>,pub selected:i32}
    thread_local!{static CACHE:RefCell<Option<Entry>>=RefCell::new(None);}
    pub fn take(key:&Key)->Option<Entry>{
        CACHE.with(|cache|cache.borrow_mut().take().filter(|entry| &entry.key==key))
    }
    pub fn clear(){CACHE.with(|cache|drop(cache.borrow_mut().take()));}
    pub fn put(entry:Entry){CACHE.with(|cache|*cache.borrow_mut()=Some(entry));}
}
#[cfg(all(target_os="android",feature="ffmpeg",any(feature="whisper",feature="sherpa")))]
#[no_mangle]
pub extern "system" fn Java_com_nasahacker_convertit_nativecore_SpeechCore_releaseSessionNative(_env:jni::JNIEnv,_class:jni::objects::JClass){
    let _=std::panic::catch_unwind(session_cache::clear);
}
#[cfg(all(target_os="android",feature="ffmpeg",any(feature="whisper",feature="sherpa")))]
#[no_mangle]
pub extern "system" fn Java_com_nasahacker_convertit_nativecore_SpeechCore_transcribeNative(
    mut env:jni::JNIEnv,_class:jni::objects::JClass,input:jni::objects::JString,
    model:jni::objects::JString,tokens:jni::objects::JString,engine:jni::sys::jint,
    language:jni::sys::jint,threads:jni::sys::jint,format:jni::sys::jint,preference:jni::sys::jint,policy:jni::sys::jint,chunk_seconds:jni::sys::jint,skip_quiet:jni::sys::jboolean,reuse_session:jni::sys::jboolean,whisper_timestamps:jni::sys::jboolean,range_start_ms:jni::sys::jlong,range_end_ms:jni::sys::jlong,cache_dir:jni::objects::JString,profile_dir:jni::objects::JString,
    callback:jni::objects::JObject
)->jni::sys::jstring{
    use jni::objects::JValue;
    let result=std::panic::catch_unwind(std::panic::AssertUnwindSafe(||->Result<String,String>{
        let input:String=env.get_string(&input).map_err(|e|e.to_string())?.into();
        let cache_dir:String=env.get_string(&cache_dir).map_err(|e|e.to_string())?.into();
        let profile_dir:String=env.get_string(&profile_dir).map_err(|e|e.to_string())?.into();
        // Production JNI runs on a serialized native worker. Restore previous values on exit.
        struct ArtifactEnv(Vec<(&'static str,Option<std::ffi::OsString>)>);
        impl Drop for ArtifactEnv {fn drop(&mut self){for (key,old) in self.0.drain(..){
            if let Some(value)=old{std::env::set_var(key,value);}else{std::env::remove_var(key);}
        }}}
        let mut artifacts=ArtifactEnv(Vec::new());
        for (key,value) in [("CONVERTIT_QNN_CACHE_DIR",&cache_dir),("CONVERTIT_QNN_PROFILE_DIR",&profile_dir)]{
            if value.contains('\0') || (!value.is_empty() && !std::path::Path::new(value).is_dir()){return Err("Invalid artifact directory".into());}
            artifacts.0.push((key,std::env::var_os(key)));
            if value.is_empty(){std::env::remove_var(key);}else{std::env::set_var(key,value);}
        }
        let whisper_timestamps=whisper_timestamps!=0 && engine==2 && cfg!(feature="sherpa-qnn");
        let timestamp_key="CONVERTIT_WHISPER_TIMESTAMPS";
        artifacts.0.push((timestamp_key,std::env::var_os(timestamp_key)));
        std::env::set_var(timestamp_key,if whisper_timestamps{"1"}else{"0"});
        let reuse_session=if profile_dir.is_empty() && preference!=3{reuse_session}else{0};
        let model:String=env.get_string(&model).map_err(|e|e.to_string())?.into();
        let tokens:String=env.get_string(&tokens).map_err(|e|e.to_string())?.into();
        let language=match language{0=>Language::Auto,1=>Language::Chinese,2=>Language::English,3=>Language::Japanese,4=>Language::Korean,5=>Language::Cantonese,6=>Language::French,7=>Language::German,8=>Language::Spanish,9=>Language::Russian,10=>Language::Italian,11=>Language::Portuguese,12=>Language::Thai,13=>Language::Vietnamese,14=>Language::Indonesian,15=>Language::Arabic,16=>Language::Hindi,17=>Language::Turkish,_=>return Err("Invalid language".into())};
        if engine==1 && !matches!(language,Language::Auto|Language::Chinese|Language::English|Language::Japanese|Language::Korean|Language::Cantonese){return Err("Language not supported by SenseVoice".into());}
        if engine!=1 && language==Language::Cantonese{return Err("Cantonese selection requires SenseVoice".into());}
        let format=match format{0=>TranscriptFormat::Txt,1=>TranscriptFormat::Srt,2=>TranscriptFormat::Vtt,_=>return Err("Invalid format".into())};
        if !(1..=64).contains(&threads){return Err("Invalid threads".into());}
        if !(5..=30).contains(&chunk_seconds){return Err("Invalid chunk duration".into());}
        if range_start_ms<0 || (range_end_ms == -1 && range_start_ms!=0) ||
            (range_end_ms!=-1 && range_end_ms<=range_start_ms) {return Err("Invalid recognition interval".into());}
        let end=if range_end_ms==-1 {None}else{Some(range_end_ms as u64)};
        if !(0..=4).contains(&preference){return Err("Invalid acceleration preference".into());}
        if policy<0 || policy>>3>4 || (policy & 6)==6 || (preference!=1 && (policy& !1)!=0) {return Err("Invalid QNN policy".into());}
        if matches!(preference,1|2) && !matches!(engine,1|2) {return Err("QNN requires an ONNX engine".into());}
        if preference==3 && engine!=0{return Err("Vulkan requires Whisper".into());}
        let init_clock=std::time::Instant::now();
        let mut files=vec![session_cache::FileKey::new(&model)?];
        if engine==1 || engine==2 {files.push(session_cache::FileKey::new(&tokens)?);}
        if engine==2{
            let decoder=std::path::Path::new(&model).with_file_name("decoder.onnx");
            files.push(session_cache::FileKey::new(decoder.to_str().ok_or("Invalid decoder path")?)?);
        }
        let key=session_cache::Key{files,engine,language:language as i32,threads,preference,policy,cache_dir:cache_dir.clone(),whisper_timestamps};
        let reused=if reuse_session!=0{session_cache::take(&key)}else{session_cache::clear();None};
        let mut selected=4i32;
        let was_reused=reused.is_some();
        let mut backend:Box<dyn Recognizer>=if let Some(entry)=reused{
            selected=entry.selected;
            entry.backend
        }else{match engine{
            #[cfg(feature="whisper")]
            0=>{
                #[cfg(feature="whisper-vulkan")]
                // GPU enumeration does not establish reliable inference. Auto uses CPU
                // until device verification; explicit Vulkan remains available.
                let context=if preference==3 {
                    whisper::Context::open_vulkan(&model,0).map(|c|{selected=3;c})
                }else{whisper::Context::open(&model)};
                #[cfg(not(feature="whisper-vulkan"))]
                let context=if preference==3{return Err("Vulkan not compiled".into());}else{whisper::Context::open(&model)};
                Box::new(context.map_err(|e|format!("{e:?}"))?)
            },
            #[cfg(feature="sherpa")]
            1=>{
                if matches!(preference,1|2){
                    #[cfg(feature="sherpa-qnn")]
                    {let c=sherpa::Context::open_qnn(&model,&tokens,language,threads as u32,preference,policy).map_err(|e|format!("{e:?}"))?;selected=preference;Box::new(c)}
                    #[cfg(not(feature="sherpa-qnn"))]
                    {return Err("QNN runtime not compiled".into());}
                }else{Box::new(sherpa::Context::open(&model,&tokens,language,threads as u32).map_err(|e|format!("{e:?}"))?)}
            },
            #[cfg(feature="sherpa")]
            2=>{
                let decoder=std::path::Path::new(&model).with_file_name("decoder.onnx");
                let c=sherpa::WhisperContext::open_with_policy(&model,decoder.to_str().ok_or("Invalid decoder path")?,&tokens,language,threads as u32,preference,policy).map_err(|e|format!("{e:?}"))?;
                if matches!(preference,1|2){selected=preference;}
                Box::new(c)
            },
            _=>return Err("Backend unavailable".into()),
        }};
        let init_ms=init_clock.elapsed().as_millis().min(i64::MAX as u128) as i64;
        env.call_method(&callback,"onSessionReused","(Z)V",&[JValue::Bool(if was_reused{1}else{0})]).map_err(|e|e.to_string())?;
        env.call_method(&callback,"onBackend","(I)V",&[JValue::Int(selected)]).map_err(|e|e.to_string())?;
        #[cfg(feature="whisper-vulkan")]
        if engine==0 { let _=whisper::take_dispatch_stats(); }
        let recognition_clock=std::time::Instant::now();
        let shared=std::cell::RefCell::new(&mut env);
        let (segments,window_stats)=recognize_file_with_stats(&input,backend.as_mut(),language,threads as u32,chunk_seconds as u32,skip_quiet!=0,range_start_ms as u64,end,true,
            ||shared.borrow_mut().call_method(&callback,"keepGoing","()Z",&[]).and_then(|v|v.z()).unwrap_or(false),
            |ms|{let _=shared.borrow_mut().call_method(&callback,"onProgress","(J)V",&[JValue::Long(ms.min(i64::MAX as u64) as i64)]);}
        ).map_err(|e|format!("{e:?}"))?;
        drop(shared);
        let recognition_ms=recognition_clock.elapsed().as_millis().min(i64::MAX as u128) as i64;
        let mut description=window_stats.summary();
        if range_end_ms!=-1 {
            description.push_str(&format!(" · 原音频区间 {:.3}–{:.3}s",range_start_ms as f64/1000.0,range_start_ms as f64/1000.0+window_stats.decoded_ms as f64/1000.0));
        }
        if range_end_ms==-1 { if let Ok(info)=crate::ffmpeg::probe(&input) {
            if let Some(us)=info.duration_us {
                let estimated=us/1000;
                if estimated>window_stats.decoded_ms.saturating_add(2000) {
                    description.push_str(&format!(" · 容器标称时长 {:.2}s，超过实际解码时长；请检查音频源或解码",estimated as f64/1000.0));
                }
            }
        }
        }
        #[cfg(feature="whisper-vulkan")]
        if engine==0 {
            let (cpu,gpu,other,cpu_ns,gpu_ns,other_ns)=whisper::take_dispatch_stats();
            description.push_str(&format!(" · GGML 提交节点 CPU {cpu} / GPU {gpu} / 其他 {other}；后端调用墙钟耗时 CPU {:.2}ms / GPU {:.2}ms / 其他 {:.2}ms（非 GPU 独占时间）",cpu_ns as f64/1e6,gpu_ns as f64/1e6,other_ns as f64/1e6));
        }
        let jstr=env.new_string(description).map_err(|e|e.to_string())?;
        env.call_method(&callback,"onDiagnostics","(Ljava/lang/String;)V",&[JValue::Object(jstr.as_ref())]).map_err(|e|e.to_string())?;
        let render_clock=std::time::Instant::now();
        let text=render(&segments,format).map_err(|e|format!("{e:?}"))?;
        let render_ms=render_clock.elapsed().as_millis().min(i64::MAX as u128) as i64;
        env.call_method(&callback,"onNativeTimings","(JJJ)V",&[JValue::Long(init_ms),JValue::Long(recognition_ms),JValue::Long(render_ms)]).map_err(|e|e.to_string())?;
        if reuse_session!=0 {session_cache::put(session_cache::Entry{key,backend,selected});}
        Ok(text)
    }));
    if env.exception_check().unwrap_or(true){return std::ptr::null_mut();}
    match result{
        Ok(Ok(value))=>env.new_string(value).map(|s|s.into_raw()).unwrap_or(std::ptr::null_mut()),
        other=>{let msg=match other{Ok(Err(e))=>e,_=>"Native ASR panic".into()};let _=env.throw_new("java/lang/IllegalStateException",msg);std::ptr::null_mut()}
    }
}

#[cfg(all(target_os="android",feature="ffmpeg",any(feature="whisper",feature="sherpa")))]
#[no_mangle]
pub extern "system" fn Java_com_nasahacker_convertit_nativecore_SpeechCore_capabilitiesNative(_env:jni::JNIEnv,_class:jni::objects::JClass,engine:jni::sys::jint)->jni::sys::jint{
    let mut flags=0;
    if (engine==0 && cfg!(feature="whisper")) || (matches!(engine,1|2) && cfg!(feature="sherpa")) {flags|=1;}
    #[cfg(feature="whisper-vulkan")]
    if engine==0 && std::panic::catch_unwind(whisper::vulkan_device_count).unwrap_or(0)>0 {flags|=2;}
    #[cfg(feature="sherpa-qnn")]
    if matches!(engine,1|2){flags|=sherpa::qnn_flags()<<2;}
    if engine==2 && cfg!(feature="sherpa-qnn"){flags|=16;}
    flags
}

#[cfg(all(target_os="android",feature="sherpa-qnn"))]
#[no_mangle]
pub extern "system" fn Java_com_nasahacker_convertit_nativecore_SpeechCore_configureQnnNative(mut env:jni::JNIEnv,_class:jni::objects::JClass,path:jni::objects::JString)->jni::sys::jboolean{
    extern "C" {fn convertit_sherpa_qnn_configure(path:*const std::ffi::c_char)->i32;}
    let path:String=match env.get_string(&path){Ok(v)=>v.into(),Err(_)=>return 0};
    let path=match std::ffi::CString::new(path){Ok(v)=>v,Err(_)=>return 0};
    (unsafe{convertit_sherpa_qnn_configure(path.as_ptr())}==0) as u8
}

#[cfg(feature="sherpa")]
impl Recognizer for sherpa::WhisperContext{
    fn kind(&self)->EngineKind{EngineKind::WhisperOnnx}
    fn recognize_chunk(&mut self,pcm:&[f32],offset_ms:u64,_language:Language,
        _threads:u32,keep_going:&mut dyn FnMut()->bool)->Result<Vec<Segment>,RecognitionError>{
        self.recognize_timed(pcm,offset_ms,keep_going)
    }
}

#[cfg(all(test,feature="ffmpeg"))]
mod long_audio_tests {
    use super::*;
    struct Fake {calls:Vec<(u64,usize)>,kind:EngineKind}
    impl Recognizer for Fake {
        fn kind(&self)->EngineKind{self.kind}
        fn recognize_chunk(&mut self,pcm:&[f32],offset_ms:u64,_:Language,_:u32,_:&mut dyn FnMut()->bool)->Result<Vec<Segment>,RecognitionError>{
            self.calls.push((offset_ms,pcm.len()));
            Ok(vec![Segment{start_ms:offset_ms,end_ms:offset_ms+pcm.len() as u64/16,text:format!("window-{}",self.calls.len())}])
        }
    }
    #[test]
    fn full_65_second_audio_reaches_every_window() {
        let dir=std::env::temp_dir().join(format!("convertit-long-speech-{}",std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path=dir.join("65s.wav");
        let frames=65*16000u32;
        let bytes=frames*2;
        let mut wav=Vec::new();
        wav.extend_from_slice(b"RIFF");wav.extend_from_slice(&(36+bytes).to_le_bytes());
        wav.extend_from_slice(b"WAVEfmt ");wav.extend_from_slice(&16u32.to_le_bytes());
        wav.extend_from_slice(&1u16.to_le_bytes());wav.extend_from_slice(&1u16.to_le_bytes());
        wav.extend_from_slice(&16000u32.to_le_bytes());wav.extend_from_slice(&32000u32.to_le_bytes());
        wav.extend_from_slice(&2u16.to_le_bytes());wav.extend_from_slice(&16u16.to_le_bytes());
        wav.extend_from_slice(b"data");wav.extend_from_slice(&bytes.to_le_bytes());
        for _ in 0..frames {wav.extend_from_slice(&8192i16.to_le_bytes());}
        std::fs::write(&path,wav).unwrap();
        for (kind,expected) in [(EngineKind::Whisper,vec![(0,480000),(30000,480000),(60000,80000)]),
            (EngineKind::SherpaOnnx,vec![(0,480000),(30000,480000),(60000,80000)]),
            (EngineKind::WhisperOnnx,vec![(0,464000),(29000,464000),(58000,112000)])] {
            let mut backend=Fake{calls:vec![],kind};
            let mut progress=0;
            let (segments,stats)=recognize_file_with_stats(path.to_str().unwrap(),&mut backend,Language::English,2,30,false,0,None,false,||true,|ms|progress=ms).unwrap();
            assert_eq!(backend.calls,expected);
            assert_eq!(progress,65000);
            assert_eq!(stats.decoded_ms,65000);
            assert_eq!(stats.recognized,3);
            assert_eq!(segments.last().unwrap().end_ms,65000);
            assert!(render(&segments,TranscriptFormat::Txt).unwrap().contains("window-3"));
            assert!(render(&segments,TranscriptFormat::Srt).unwrap().contains("00:01:05,000"));
        }
        let mut full=Fake{calls:vec![],kind:EngineKind::Whisper};
        let (segments,stats)=recognize_file_with_stats(path.to_str().unwrap(),&mut full,Language::English,2,30,false,0,None,true,||true,|_|{}).unwrap();
        assert_eq!(full.calls,vec![(0,1040000)]);
        assert_eq!(stats.decoded_ms,65000);
        assert_eq!(segments[0].end_ms,65000);
        full.calls.clear();
        let mut progress=0;
        let (segments,stats)=recognize_file_with_stats(path.to_str().unwrap(),&mut full,Language::English,2,30,false,35000,Some(62000),true,||true,|ms|progress=ms).unwrap();
        assert_eq!(full.calls,vec![(35000,432000)]);
        assert_eq!(stats.decoded_ms,27000);
        assert_eq!(progress,27000);
        assert_eq!(segments[0].start_ms,35000);
        assert_eq!(segments[0].end_ms,62000);
        let _=std::fs::remove_dir_all(dir);
    }
    #[test]
    fn bad_timestamps_do_not_drop_later_window_text() {
        let mut segments=vec![Segment{start_ms:0,end_ms:30000,text:"first".into()}];
        assert!(append_window(&mut segments,vec![Segment{start_ms:0,end_ms:5000,text:"second".into()}],30000,45000));
        assert_eq!(segments[1],Segment{start_ms:30000,end_ms:45000,text:"second".into()});
    }
}
