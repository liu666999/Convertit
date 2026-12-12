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
