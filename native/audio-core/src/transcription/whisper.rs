//! Optional CPU whisper.cpp backend. One context per worker.
use super::Segment;
use std::ffi::{c_char,c_void,CString,CStr};
use std::ptr::NonNull;
extern "C" {
    fn convertit_whisper_open(model:*const c_char)->*mut c_void;
    fn convertit_whisper_vulkan_devices()->i32;
    fn convertit_whisper_open_device(model:*const c_char,device:i32)->*mut c_void;
    fn convertit_whisper_close(ctx:*mut c_void);
    fn convertit_whisper_last_error()->*const c_char;
    #[cfg(feature="whisper-vulkan")]
    fn convertit_ggml_dispatch_stats(cpu:*mut u64,gpu:*mut u64,other:*mut u64,cpu_ns:*mut u64,gpu_ns:*mut u64,other_ns:*mut u64);
    fn convertit_whisper_run(ctx:*mut c_void,pcm:*const f32,count:i32,language:*const c_char,threads:i32,
        sink:extern "C" fn(*mut c_void,i64,i64,*const c_char)->i32,
        cancel:extern "C" fn(*mut c_void)->i32,progress:extern "C" fn(*mut c_void,i32),opaque:*mut c_void)->i32;
}
#[derive(Debug,PartialEq,Eq)]
pub enum Error { InvalidArgument, ModelLoad, Native(i32), Detail(String), Cancelled, InvalidSegment }
fn detailed(fallback:Error)->Error {
    let p=unsafe{convertit_whisper_last_error()};
    if p.is_null(){return fallback;}
    let message=unsafe{CStr::from_ptr(p)}.to_string_lossy();
    if message.is_empty(){fallback}else{Error::Detail(format!("{fallback:?}: {message}"))}
}
pub struct Context(NonNull<c_void>);
impl Drop for Context{fn drop(&mut self){unsafe{convertit_whisper_close(self.0.as_ptr())}}}
struct State<'a>{segments:Vec<Segment>,cancel:&'a mut dyn FnMut()->bool,progress:&'a mut dyn FnMut(u32),error:Option<Error>,offset:u64}
extern "C" fn cancelled(p:*mut c_void)->i32{
    let s=unsafe{&mut *p.cast::<State<'_>>()};
    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(||(s.cancel)())){
        Ok(true)=>0,_=>{s.error=Some(Error::Cancelled);1}
    }
}
extern "C" fn report_progress(p:*mut c_void,percent:i32){
    let s=unsafe{&mut *p.cast::<State<'_>>()};
    if std::panic::catch_unwind(std::panic::AssertUnwindSafe(||(s.progress)(percent.clamp(0,100) as u32))).is_err(){
        s.error=Some(Error::Cancelled);
    }
}
extern "C" fn collect(p:*mut c_void,start:i64,end:i64,text:*const c_char)->i32{
    let s=unsafe{&mut *p.cast::<State<'_>>()};
    let result=std::panic::catch_unwind(std::panic::AssertUnwindSafe(||{
        if start<0||end<=start||text.is_null(){return None;}
        let start_ms=s.offset.checked_add((start as u64).checked_mul(10)?)?;
        let end_ms=s.offset.checked_add((end as u64).checked_mul(10)?)?;
        let text=unsafe{CStr::from_ptr(text)}.to_str().ok()?.trim().to_owned();
        if !text.is_empty(){s.segments.push(Segment{start_ms,end_ms,text});}
        Some(())
    }));
    if matches!(result,Ok(Some(()))){0}else{s.error=Some(Error::InvalidSegment);1}
}
#[cfg(feature="whisper-vulkan")]
pub fn take_dispatch_stats()->(u64,u64,u64,u64,u64,u64){
    let (mut cpu,mut gpu,mut other,mut cpu_ns,mut gpu_ns,mut other_ns)=(0,0,0,0,0,0);
    unsafe{convertit_ggml_dispatch_stats(&mut cpu,&mut gpu,&mut other,&mut cpu_ns,&mut gpu_ns,&mut other_ns)};
    (cpu,gpu,other,cpu_ns,gpu_ns,other_ns)
}
pub fn vulkan_device_count()->u32{unsafe{convertit_whisper_vulkan_devices()}.max(0) as u32}
impl Context{
    pub fn open_vulkan(model:&str,device:u32)->Result<Self,Error>{
        if device>i32::MAX as u32{return Err(Error::InvalidArgument);}
        let path=CString::new(model).map_err(|_|Error::InvalidArgument)?;
        NonNull::new(unsafe{convertit_whisper_open_device(path.as_ptr(),device as i32)}).map(Self).ok_or_else(||detailed(Error::ModelLoad))
    }
    pub fn open(model:&str)->Result<Self,Error>{
        let path=CString::new(model).map_err(|_|Error::InvalidArgument)?;
        NonNull::new(unsafe{convertit_whisper_open(path.as_ptr())}).map(Self).ok_or_else(||detailed(Error::ModelLoad))
    }
    pub fn recognize(&mut self,pcm:&[f32],offset_ms:u64,language:&str,threads:u32,keep_going:impl FnMut()->bool)->Result<Vec<Segment>,Error>{
        self.recognize_with_progress(pcm,offset_ms,language,threads,keep_going,|_|{})
    }
    pub fn recognize_with_progress(&mut self,pcm:&[f32],offset_ms:u64,language:&str,threads:u32,mut keep_going:impl FnMut()->bool,mut progress:impl FnMut(u32))->Result<Vec<Segment>,Error>{
        if pcm.is_empty()||pcm.len()>super::MAX_FULL_WHISPER_SAMPLES||!(1..=64).contains(&threads)||!matches!(language,"auto"|"zh"|"en"|"ja"|"ko"|"fr"|"de"|"es"|"ru"|"it"|"pt"|"th"|"vi"|"id"|"ar"|"hi"|"tr")||pcm.iter().any(|x|!x.is_finite()||x.abs()>1.0){return Err(Error::InvalidArgument);}
        let lang=CString::new(language).map_err(|_|Error::InvalidArgument)?;
        let mut state=State{segments:Vec::new(),cancel:&mut keep_going,progress:&mut progress,error:None,offset:offset_ms};
        let ptr=(&mut state as *mut State<'_>).cast();
        if cancelled(ptr)!=0{return Err(Error::Cancelled);}
        let ret=unsafe{convertit_whisper_run(self.0.as_ptr(),pcm.as_ptr(),pcm.len() as i32,lang.as_ptr(),threads as i32,collect,cancelled,report_progress,ptr)};
        if let Some(e)=state.error{return Err(e);}
        if ret!=0{return Err(detailed(Error::Native(ret)));}
        Ok(state.segments)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn missing_model_is_rejected(){
        assert!(matches!(Context::open(""),Err(Error::ModelLoad|Error::Detail(_))));
    }
    #[test]
    #[ignore = "requires explicitly supplied model and speech fixture"]
    fn real_model_transcribes_fixture(){
        let model=std::env::var("WHISPER_TEST_MODEL").unwrap();
        let pcm=std::fs::read(std::env::var("WHISPER_TEST_PCM").unwrap()).unwrap();
        assert_eq!(pcm.len()%2,0);
        let samples:Vec<f32>=pcm.chunks_exact(2).map(|x|i16::from_le_bytes([x[0],x[1]]) as f32/32768.0).collect();
        let mut context=Context::open(&model).unwrap();
        let segments=context.recognize(&samples,0,"en",2,||true).unwrap();
        let text=segments.iter().map(|s|s.text.as_str()).collect::<Vec<_>>().join(" ").to_lowercase();
        assert!(text.contains("country"),"unexpected transcription: {text}");
        assert!(segments.iter().all(|s|s.end_ms>s.start_ms));
        assert_eq!(context.recognize(&samples,0,"en",2,||false),Err(Error::Cancelled));
    }
}

#[cfg(all(target_os="android",feature="whisper-vulkan"))]
#[no_mangle]
pub extern "system" fn Java_com_convertit_asr_NativeSmoke_vulkanDeviceCount(_env:jni::JNIEnv,_class:jni::objects::JClass)->jni::sys::jint{vulkan_device_count() as i32}

#[cfg(all(target_os="android",feature="whisper-vulkan"))]
#[no_mangle]
pub extern "system" fn Java_com_convertit_asr_NativeSmoke_transcribeVulkan(
    mut env:jni::JNIEnv,_class:jni::objects::JClass,
    model:jni::objects::JString,pcm:jni::objects::JFloatArray,device:jni::sys::jint
)->jni::sys::jstring{
    let result=std::panic::catch_unwind(std::panic::AssertUnwindSafe(||->Result<String,String>{
        let model:String=env.get_string(&model).map_err(|e|e.to_string())?.into();
        let n=env.get_array_length(&pcm).map_err(|e|e.to_string())?;
        if device<0||!(1..=480000).contains(&n){return Err("Invalid device or PCM length".into());}
        let mut samples=vec![0f32;n as usize];
        env.get_float_array_region(&pcm,0,&mut samples).map_err(|e|e.to_string())?;
        let mut context=Context::open_vulkan(&model,device as u32).map_err(|e|format!("{e:?}"))?;
        let segments=context.recognize(&samples,0,"auto",2,||true).map_err(|e|format!("{e:?}"))?;
        Ok(segments.into_iter().map(|s|s.text).collect::<Vec<_>>().join(" "))
    }));
    match result{
        Ok(Ok(text))=>env.new_string(text).map(|s|s.into_raw()).unwrap_or(std::ptr::null_mut()),
        other=>{let message=match other{Ok(Err(e))=>e,_=>"Native Vulkan ASR panic".into()};let _=env.throw_new("java/lang/IllegalStateException",message);std::ptr::null_mut()}
    }
}
