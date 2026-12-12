//! Explicit acceleration policy; availability must come from successful runtime probes.
use super::EngineKind;
#[derive(Clone,Copy,Debug,PartialEq,Eq)]
pub enum Preference { Auto, QnnHtp, QnnGpu, Vulkan, Cpu }
#[derive(Clone,Copy,Debug,PartialEq,Eq)]
pub enum Backend { QnnHtp, QnnGpu, Vulkan, Cpu }
#[derive(Clone,Copy,Debug,Default)]
pub struct Capabilities {
    pub qnn_htp:bool, pub qnn_gpu:bool, pub vulkan:bool, pub cpu:bool,
}
#[derive(Clone,Copy,Debug,PartialEq,Eq)]
pub enum SelectionError { Unavailable }
pub fn select(engine:EngineKind,preference:Preference,c:Capabilities)->Result<Backend,SelectionError>{
    let supported=|b|match (engine,b){
        (_,Backend::Cpu)=>c.cpu,
        (EngineKind::SherpaOnnx|EngineKind::WhisperOnnx,Backend::QnnHtp)=>c.qnn_htp,
        (EngineKind::SherpaOnnx|EngineKind::WhisperOnnx,Backend::QnnGpu)=>c.qnn_gpu,
        (EngineKind::Whisper,Backend::Vulkan)=>c.vulkan,
        _=>false,
    };
    let order=[Backend::QnnHtp,Backend::QnnGpu,Backend::Vulkan,Backend::Cpu];
    let explicit=match preference{
        Preference::Auto=>None,Preference::QnnHtp=>Some(Backend::QnnHtp),
        Preference::QnnGpu=>Some(Backend::QnnGpu),Preference::Vulkan=>Some(Backend::Vulkan),
        Preference::Cpu=>Some(Backend::Cpu),
    };
    if let Some(b)=explicit{return if supported(b){Ok(b)}else{Err(SelectionError::Unavailable)};}
    order.into_iter().find(|b|supported(*b)).ok_or(SelectionError::Unavailable)
}
// Current native bridges implement CPU only. Never advertise planned providers.
pub fn current_capabilities(engine:EngineKind)->Capabilities{
    Capabilities{cpu:super::compiled_backend(engine),..Capabilities::default()}
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn auto_selects_only_engine_compatible_probed_backends(){
        let c=Capabilities{qnn_htp:true,qnn_gpu:true,vulkan:true,cpu:true};
        assert_eq!(select(EngineKind::SherpaOnnx,Preference::Auto,c),Ok(Backend::QnnHtp));
        assert_eq!(select(EngineKind::Whisper,Preference::Auto,c),Ok(Backend::Vulkan));
        assert_eq!(select(EngineKind::WhisperOnnx,Preference::QnnHtp,c),Ok(Backend::QnnHtp));
        assert_eq!(select(EngineKind::Whisper,Preference::QnnHtp,c),Err(SelectionError::Unavailable));
    }
    #[test]
    fn explicit_unavailable_is_not_silent_cpu_fallback(){
        let c=Capabilities{cpu:true,..Capabilities::default()};
        assert_eq!(select(EngineKind::SherpaOnnx,Preference::QnnGpu,c),Err(SelectionError::Unavailable));
        assert_eq!(select(EngineKind::SherpaOnnx,Preference::Auto,c),Ok(Backend::Cpu));
        assert!(!current_capabilities(EngineKind::Whisper).vulkan);
        assert!(!current_capabilities(EngineKind::SherpaOnnx).qnn_htp);
    }
}
