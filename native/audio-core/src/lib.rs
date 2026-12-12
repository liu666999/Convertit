#[cfg(feature = "ffmpeg")]
pub mod ffmpeg;

#[cfg(feature = "silk")]
pub mod silk;

#[repr(i32)]
#[derive(Debug, PartialEq, Eq, Clone, Copy)]
pub enum Codec {
    Unknown = 0,
    TencentSilk = 1,
    Silk = 2,
    AmrNb = 3,
    AmrWb = 4,
}

pub fn detect(header: &[u8]) -> Codec {
    if header.starts_with(b"\x02#!SILK_V3") || header.starts_with(b"#!AMR\n\x02#!SILK_V3") {
        Codec::TencentSilk
    } else if header.starts_with(b"#!SILK_V3") {
        Codec::Silk
    } else if header.starts_with(b"#!AMR-WB\n") {
        Codec::AmrWb
    } else if header.starts_with(b"#!AMR\n") {
        Codec::AmrNb
    } else {
        Codec::Unknown
    }
}

#[cfg(target_os = "android")]
mod android {
    use super::detect;
    use jni::{objects::{JByteArray, JClass}, sys::jint, JNIEnv};

    #[no_mangle]
    pub extern "system" fn Java_com_nasahacker_convertit_nativecore_AudioCore_detectHeader(
        env: JNIEnv, _class: JClass, header: JByteArray,
    ) -> jint {
        match env.convert_byte_array(header) {
            Ok(bytes) => detect(&bytes) as jint,
            Err(_) => -1,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn recognizes_headers() {
        for (bytes, expected) in [
            (&b"\x02#!SILK_V3\x00"[..], Codec::TencentSilk),
            (&b"#!SILK_V3"[..], Codec::Silk),
            (&b"#!AMR\n"[..], Codec::AmrNb),
            (&b"#!AMR-WB\n"[..], Codec::AmrWb),
        ] {
            assert_eq!(detect(bytes), expected);
        }
    }
    #[test]
    fn rejects_partial_or_unrelated_headers() {
        for bytes in [&b""[..], &b"#!SILK"[..], &b"#!AMR"[..], &b"ID3"[..], &b"RIFF"[..]] {
            assert_eq!(detect(bytes), Codec::Unknown);
        }
    }
}

#[cfg(all(target_os = "android", feature = "silk"))]
#[no_mangle]
pub extern "system" fn Java_com_nasahacker_convertit_nativecore_AudioCore_decodeSilkNative(
    mut env: jni::JNIEnv, _class: jni::objects::JClass,
    input: jni::objects::JString, output: jni::objects::JString,
) -> jni::sys::jint {
    use std::{fs::{File, OpenOptions}, io::{BufReader, BufWriter}};
    let input: String = match env.get_string(&input) { Ok(s) => s.into(), Err(_) => return -1 };
    let output: String = match env.get_string(&output) { Ok(s) => s.into(), Err(_) => return -1 };
    let source = match File::open(input) { Ok(f) => f, Err(_) => return -2 };
    let target = match OpenOptions::new().write(true).create_new(true).open(&output) {
        Ok(f) => f, Err(_) => return -3,
    };
    match silk::decode_wav(BufReader::new(source), BufWriter::new(target)) {
        Ok(()) => 0,
        Err(_) => { let _ = std::fs::remove_file(output); -4 }
    }
}

pub mod transcription;

#[cfg(all(target_os="android",feature="ffmpeg"))]
#[no_mangle]
pub extern "system" fn Java_com_nasahacker_convertit_nativecore_AudioCore_concatenateNative(
    mut env:jni::JNIEnv,_class:jni::objects::JClass,
    inputs:jni::objects::JObjectArray,output:jni::objects::JString,
    rate:jni::sys::jint,channels:jni::sys::jint,depth:jni::sys::jint,gap_ms:jni::sys::jint,
    format:jni::sys::jint,bitrate:jni::sys::jint,compression:jni::sys::jint,
    quality_id:jni::sys::jint,mp3_mode:jni::sys::jint,vbr:jni::sys::jint,aac_quality:jni::sys::jint,
    callback:jni::objects::JObject
)->jni::sys::jstring{
    use ffmpeg::*;
    use jni::{objects::JString,objects::JValue};
    let result=std::panic::catch_unwind(std::panic::AssertUnwindSafe(||->Result<String,String>{
        let n=env.get_array_length(&inputs).map_err(|e|e.to_string())?;
        if !(2..=1000).contains(&n)||!(8000..=768000).contains(&rate)||!(1..=8).contains(&channels)||!(0..=60000).contains(&gap_ms){return Err("Invalid concatenation parameters".into());}
        let mut paths=Vec::with_capacity(n as usize);
        for i in 0..n{
            let obj=env.get_object_array_element(&inputs,i).map_err(|e|e.to_string())?;
            let value=JString::from(obj);
            let path:String=env.get_string(&value).map_err(|e|e.to_string())?.into();
            env.delete_local_ref(value).map_err(|e|e.to_string())?;
            paths.push(path);
        }
        let output:String=env.get_string(&output).map_err(|e|e.to_string())?.into();
        let depth=match depth{16=>WavDepth::I16,24=>WavDepth::I24,32=>WavDepth::I32,132=>WavDepth::F32,164=>WavDepth::F64,_=>return Err("Invalid WAV depth".into())};
        let layout=ChannelLayout::standard(channels as u32).ok_or("Invalid channel layout")?;
        let quality=match quality_id{0=>ResampleQuality::Fast,1=>ResampleQuality::Standard,2=>ResampleQuality::High,3=>ResampleQuality::Ultra,_=>return Err("Invalid resampling quality".into())};
        let mp3_control=match mp3_mode{0=>Mp3RateControl::Cbr(bitrate as u32),1 if (0..=9).contains(&vbr)=>Mp3RateControl::Vbr(vbr as u8),2=>Mp3RateControl::Abr(bitrate as u32),_=>return Err("Invalid MP3 mode".into())};
        if !(0..=5).contains(&aac_quality)||(aac_quality!=0&&!matches!(format,3|4)){return Err("Invalid AAC quality".into());}
        let dither=Dither::Auto{seed:0x123456789abcdef};
        if !(1..=1000).contains(&bitrate)||!(0..=8).contains(&compression){return Err("Invalid encoder options".into());}
        let target=match format{
            0=>ConversionTarget::Wav(PrecisionWavOptions{sample_rate:Some(rate as u32),layout:Some(layout),depth:Some(depth),quality,dither}),
            1=>ConversionTarget::Flac(FlacOptions{sample_rate:Some(rate as u32),layout:Some(layout),depth:Some(depth),compression:compression as u8,quality,dither}),
            2=>ConversionTarget::Mp3{rate:rate as u32,channels:channels as u32,control:mp3_control,quality},
            3..=6=>ConversionTarget::Lossy{options:LossyOptions{format:match format{3=>OutputFormat::Aac,4=>OutputFormat::M4a,5=>OutputFormat::Ogg,_=>OutputFormat::Opus},sample_rate:rate as u32,channels:channels as u32,bitrate_kbps:bitrate as u32,quality},control:if aac_quality==0{RateControl::TargetBitrate(bitrate as u32)}else{RateControl::QualityVbr(aac_quality as u8)}},
            _=>return Err("Invalid output format".into()),
        };
        let refs:Vec<&str>=paths.iter().map(String::as_str).collect();
        let shared=std::cell::RefCell::new(&mut env);
        let (path,_)=ConcatenationEngine::concatenate_with_progress(&refs,std::path::Path::new(&output),target,(rate as u64)*(gap_ms as u64)/1000,
            ||shared.borrow_mut().call_method(&callback,"keepGoing","()Z",&[]).and_then(|v|v.z()).unwrap_or(false),
            |p|{let _=shared.borrow_mut().call_method(&callback,"onProgress","(I)V",&[JValue::Int(p.percent.map(i32::from).unwrap_or(-1))]);}
        ).map_err(|e|format!("Audio concatenation failed: {e:?}"))?;
        path.into_os_string().into_string().map_err(|_|"Invalid output path".into())
    }));
    if env.exception_check().unwrap_or(true){return std::ptr::null_mut();}
    match result{
        Ok(Ok(path))=>env.new_string(path).map(|s|s.into_raw()).unwrap_or(std::ptr::null_mut()),
        other=>{let msg=match other{Ok(Err(e))=>e,_=>"Native concatenation panic".into()};let _=env.throw_new("java/lang/IllegalStateException",msg);std::ptr::null_mut()}
    }
}

#[cfg(all(target_os="android",feature="ffmpeg"))]
#[no_mangle]
pub extern "system" fn Java_com_nasahacker_convertit_nativecore_AudioCore_convertNative(
    mut env:jni::JNIEnv,_class:jni::objects::JClass,
    inputs:jni::objects::JObjectArray,output:jni::objects::JString,
    rate:jni::sys::jint,channels:jni::sys::jint,depth:jni::sys::jint,gap_ms:jni::sys::jint,
    format:jni::sys::jint,bitrate:jni::sys::jint,compression:jni::sys::jint,
    quality_id:jni::sys::jint,mp3_mode:jni::sys::jint,vbr:jni::sys::jint,metadata:jni::sys::jboolean,covers:jni::sys::jboolean,aac_quality:jni::sys::jint,
    tags:jni::objects::JObjectArray,cover:jni::objects::JByteArray,cover_codec:jni::objects::JString,cover_width:jni::sys::jint,cover_height:jni::sys::jint,
    callback:jni::objects::JObject
)->jni::sys::jstring{
    use ffmpeg::*;
    use jni::{objects::JString,objects::JValue};
    let result=std::panic::catch_unwind(std::panic::AssertUnwindSafe(||->Result<String,String>{
        let n=env.get_array_length(&inputs).map_err(|e|e.to_string())?;
        if n!=1||(rate!=0 && !(8000..=768000).contains(&rate))||(channels!=0 && !(1..=8).contains(&channels))||!(0..=60000).contains(&gap_ms){return Err("Invalid conversion parameters".into());}
        let mut paths=Vec::with_capacity(n as usize);
        for i in 0..n{
            let obj=env.get_object_array_element(&inputs,i).map_err(|e|e.to_string())?;
            let value=JString::from(obj);
            let path:String=env.get_string(&value).map_err(|e|e.to_string())?.into();
            env.delete_local_ref(value).map_err(|e|e.to_string())?;
            paths.push(path);
        }
        let output:String=env.get_string(&output).map_err(|e|e.to_string())?.into();
        let source=if rate==0 || channels==0 || depth==0 {Some(probe_source(&paths[0]).map_err(|e|format!("Cannot probe original audio: {e}"))?)}else{None};
        let rate=if rate==0{source.as_ref().unwrap().audio.sample_rate as i32}else{rate};
        let preserve_layout=channels==0;
        let channels=if channels==0{source.as_ref().unwrap().audio.channels as i32}else{channels};
        let depth=match depth{0=>source.as_ref().and_then(|s|s.depth).ok_or("Source has no known PCM depth; choose an explicit depth")?,16=>WavDepth::I16,24=>WavDepth::I24,32=>WavDepth::I32,132=>WavDepth::F32,164=>WavDepth::F64,_=>return Err("Invalid WAV depth".into())};
        let layout=if preserve_layout && matches!(format,0|1) {
            source.as_ref().and_then(ChannelLayout::preserve).or_else(||ChannelLayout::standard(channels as u32))
        }else{ChannelLayout::standard(channels as u32)}.ok_or("Invalid channel layout")?;
        let quality=match quality_id{0=>ResampleQuality::Fast,1=>ResampleQuality::Standard,2=>ResampleQuality::High,3=>ResampleQuality::Ultra,_=>return Err("Invalid resampling quality".into())};
        let mp3_control=match mp3_mode{0=>Mp3RateControl::Cbr(bitrate as u32),1 if (0..=9).contains(&vbr)=>Mp3RateControl::Vbr(vbr as u8),2=>Mp3RateControl::Abr(bitrate as u32),_=>return Err("Invalid MP3 mode".into())};
        let dither=Dither::Auto{seed:0x123456789abcdef};
        if !(1..=1000).contains(&bitrate)||!(0..=8).contains(&compression){return Err("Invalid encoder options".into());}
        if !(0..=5).contains(&aac_quality) || (aac_quality!=0 && !matches!(format,3|4)){return Err("Invalid AAC quality".into());}
        let target=match format{
            0=>ConversionTarget::Wav(PrecisionWavOptions{sample_rate:Some(rate as u32),layout:Some(layout),depth:Some(depth),quality,dither}),
            1=>ConversionTarget::Flac(FlacOptions{sample_rate:Some(rate as u32),layout:Some(layout),depth:Some(depth),compression:compression as u8,quality,dither}),
            2=>ConversionTarget::Mp3{rate:rate as u32,channels:channels as u32,control:mp3_control,quality},
            3..=6=>ConversionTarget::Lossy{options:LossyOptions{format:match format{3=>OutputFormat::Aac,4=>OutputFormat::M4a,5=>OutputFormat::Ogg,_=>OutputFormat::Opus},sample_rate:rate as u32,channels:channels as u32,bitrate_kbps:bitrate as u32,quality},control:if aac_quality==0{RateControl::TargetBitrate(bitrate as u32)}else{RateControl::QualityVbr(aac_quality as u8)}},
            _=>return Err("Invalid output format".into()),
        };
        ConversionEngine::check_target(&target,None).map_err(|e|format!("Unsupported encoder configuration: {e:?}"))?;
        let refs:Vec<&str>=paths.iter().map(String::as_str).collect();
        let count=env.get_array_length(&tags).map_err(|e|e.to_string())?;
        if count>64 || count%2!=0{return Err("Invalid metadata array".into());}
        let mut edits=Vec::new();
        for index in (0..count).step_by(2){
            let key=JString::from(env.get_object_array_element(&tags,index).map_err(|e|e.to_string())?);
            let value=JString::from(env.get_object_array_element(&tags,index+1).map_err(|e|e.to_string())?);
            let k:String=env.get_string(&key).map_err(|e|e.to_string())?.into();
            let v:String=env.get_string(&value).map_err(|e|e.to_string())?.into();
            env.delete_local_ref(key).map_err(|e|e.to_string())?;
            env.delete_local_ref(value).map_err(|e|e.to_string())?;
            if k.len()>64||v.len()>8192{return Err("Metadata too long".into());}
            edits.push(MetadataTag{key:k,value:v,scope:MetadataScope::Container});
        }
        let n=env.get_array_length(&cover).map_err(|e|e.to_string())?;
        if n>16*1024*1024{return Err("Cover exceeds 16 MiB".into());}
        let pictures=if n>0{
            let data=env.convert_byte_array(&cover).map_err(|e|e.to_string())?;
            let codec:String=env.get_string(&cover_codec).map_err(|e|e.to_string())?.into();
            if !matches!(codec.as_str(),"mjpeg"|"png")||cover_width<=0||cover_height<=0{return Err("Invalid cover image".into());}
            CoverPolicy::Replace(vec![CoverArt{data,codec,width:Some(cover_width as u32),height:Some(cover_height as u32)}])
        }else if covers!=0{CoverPolicy::Preserve}else{CoverPolicy::Clear};
        let policy=MetadataPolicy{tags:if edits.is_empty(){if metadata!=0{TagPolicy::Preserve}else{TagPolicy::Clear}}else if metadata!=0{TagPolicy::Edit{remove:Vec::new(),set:edits}}else{TagPolicy::Replace(edits)},covers:pictures};
        let shared=std::cell::RefCell::new(&mut env);
        let path=ConversionEngine::convert_unique_with_progress(refs[0],std::path::Path::new(&output),target,&policy,
            ||shared.borrow_mut().call_method(&callback,"keepGoing","()Z",&[]).and_then(|v|v.z()).unwrap_or(false),
            |p|{let _=shared.borrow_mut().call_method(&callback,"onProgress","(I)V",&[JValue::Int(p.percent.map(i32::from).unwrap_or(-1))]);}
        ).map_err(|e|format!("Audio conversion failed: {e:?}"))?;
        path.into_os_string().into_string().map_err(|_|"Invalid output path".into())
    }));
    if env.exception_check().unwrap_or(true){return std::ptr::null_mut();}
    match result{
        Ok(Ok(path))=>env.new_string(path).map(|s|s.into_raw()).unwrap_or(std::ptr::null_mut()),
        other=>{let msg=match other{Ok(Err(e))=>e,_=>"Native conversion panic".into()};let _=env.throw_new("java/lang/IllegalStateException",msg);std::ptr::null_mut()}
    }
}

#[cfg(all(target_os="android",feature="ffmpeg"))]
#[no_mangle]
pub extern "system" fn Java_com_nasahacker_convertit_nativecore_AudioCore_inspectNative(
    mut env:jni::JNIEnv,_class:jni::objects::JClass,input:jni::objects::JString
)->jni::sys::jstring{
    let result=std::panic::catch_unwind(std::panic::AssertUnwindSafe(||->Result<String,String>{
        use ffmpeg::*;
        let input:String=env.get_string(&input).map_err(|e|e.to_string())?.into();
        let source=probe_source(&input).map_err(|e|format!("Probe failed: {e}"))?;
        let mut text=format!("采样率: {} Hz\n声道数: {}\n位深: {}\n时长: {}\n",source.audio.sample_rate,source.audio.channels,
            source.depth.map(|d|format!("{d:?}")).unwrap_or_else(||"未知".into()),
            source.audio.duration_us.map(|us|format!("{:.3} s",us as f64/1e6)).unwrap_or_else(||"未知".into()));
        if let Some(mask)=source.channel_mask{ text.push_str(&format!("声道布局: 0x{mask:x}\n")); }
        match read_metadata(&input){Ok(tags)=>for tag in tags{ text.push_str(&format!("{}: {}\n",tag.key,tag.value)); },Err(e)=>text.push_str(&format!("标签读取失败: {e:?}\n"))}
        match read_covers(&input){Ok(covers)=>text.push_str(&format!("封面: {}\n",covers.len())),Err(e)=>text.push_str(&format!("封面读取失败: {e:?}\n"))}
        Ok(text)
    }));
    match result{
        Ok(Ok(value))=>env.new_string(value).map(|s|s.into_raw()).unwrap_or(std::ptr::null_mut()),
        other=>{let msg=match other{Ok(Err(e))=>e,_=>"Native probe panic".into()};let _=env.throw_new("java/lang/IllegalStateException",msg);std::ptr::null_mut()}
    }
}
