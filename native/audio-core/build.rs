use std::{env, fs, path::PathBuf};
fn main() {
    println!("cargo:rerun-if-env-changed=SILK_SDK_DIR");
    println!("cargo:rerun-if-changed=silk_bridge.c");
    println!("cargo:rerun-if-env-changed=FFMPEG_PREFIX");
    if env::var_os("CARGO_FEATURE_FFMPEG").is_some() {
        let prefix = PathBuf::from(env::var_os("FFMPEG_PREFIX").expect("Set FFMPEG_PREFIX to target-specific installed libraries"));
        println!("cargo:rerun-if-changed=../ffmpeg/probe.c");
        println!("cargo:rerun-if-changed=../ffmpeg/decode.c");
        println!("cargo:rerun-if-changed=../ffmpeg/encode.c");
        cc::Build::new().include(prefix.join("include")).file("../ffmpeg/probe.c").file("../ffmpeg/decode.c").file("../ffmpeg/encode.c").compile("convertit_ffmpeg_probe");
        println!("cargo:rustc-link-search=native={}", prefix.join("lib").display());
        for lib in ["avformat", "avcodec", "swresample", "avutil", "mp3lame", "vorbisenc", "vorbis", "ogg", "opus", "opencore-amrnb", "opencore-amrwb"] {
            println!("cargo:rustc-link-lib=static={lib}");
        }
        println!("cargo:rustc-link-lib=m");
        if env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("android") {
            println!("cargo:rustc-link-lib=log");
            println!("cargo:rustc-link-lib=z");
        }
    }
    println!("cargo:rerun-if-env-changed=WHISPER_PREFIX");
    if env::var_os("CARGO_FEATURE_WHISPER").is_some() {
        let prefix=PathBuf::from(env::var_os("WHISPER_PREFIX").expect("Set WHISPER_PREFIX to target-specific whisper.cpp installation"));
        println!("cargo:rerun-if-changed=whisper_bridge.cpp");
        let mut bridge=cc::Build::new();
        bridge.cpp(true).std("c++17").include(prefix.join("include")).file("whisper_bridge.cpp");
        let vulkan=env::var_os("CARGO_FEATURE_WHISPER_VULKAN").is_some();
        if vulkan {bridge.define("CONVERTIT_VULKAN",None);}
        bridge.compile("convertit_whisper_bridge");
        println!("cargo:rustc-link-search=native={}",prefix.join("lib").display());
        for lib in ["whisper","ggml","ggml-cpu","ggml-base"] {
            println!("cargo:rerun-if-changed={}",prefix.join("lib").join(format!("lib{lib}.a")).display());
        }
        if vulkan {println!("cargo:rerun-if-changed={}",prefix.join("lib/libggml-vulkan.a").display());}
        for lib in ["whisper","ggml","ggml-cpu"] {println!("cargo:rustc-link-lib=static={lib}");}
        if vulkan {println!("cargo:rustc-link-lib=static=ggml-vulkan");}
        println!("cargo:rustc-link-lib=static=ggml-base");
        if vulkan {println!("cargo:rustc-link-lib=vulkan");}
        if env::var("CARGO_CFG_TARGET_OS").as_deref()==Ok("android"){println!("cargo:rustc-link-lib=log");}
        println!("cargo:rustc-link-lib=m");
    }
    println!("cargo:rerun-if-env-changed=SHERPA_PREFIX");
    if env::var_os("CARGO_FEATURE_SHERPA").is_some() {
        let prefix=PathBuf::from(env::var_os("SHERPA_PREFIX").expect("Set SHERPA_PREFIX to target-specific shared Sherpa-ONNX installation"));
        println!("cargo:rerun-if-changed=sherpa_bridge.c");
        println!("cargo:rerun-if-changed=sherpa_qnn_bridge.cpp");
        for lib in ["libsherpa-onnx-c-api.so","libonnxruntime.so"] {
            println!("cargo:rerun-if-changed={}",prefix.join("lib").join(lib).display());
        }
        if env::var_os("CARGO_FEATURE_SHERPA_QNN").is_some(){
            cc::Build::new().cpp(true).std("c++17").include(prefix.join("include")).include(prefix.join("include/onnxruntime")).file("sherpa_qnn_bridge.cpp").compile("convertit_sherpa_bridge");
            println!("cargo:rustc-link-lib=dylib=onnxruntime");
            println!("cargo:rustc-link-lib=dl");
        }else{
            cc::Build::new().include(prefix.join("include")).file("sherpa_bridge.c").compile("convertit_sherpa_bridge");
        }
        println!("cargo:rustc-link-search=native={}",prefix.join("lib").display());
        println!("cargo:rustc-link-lib=dylib=sherpa-onnx-c-api");
    }
    if env::var_os("CARGO_FEATURE_SILK").is_none() { return; }
    let root = PathBuf::from(env::var_os("SILK_SDK_DIR").expect("Set SILK_SDK_DIR to the pinned SDK silk directory"));
    let mut build = cc::Build::new();
    build.include(root.join("interface")).include(root.join("src"))
        .file("silk_bridge.c").flag_if_supported("-fwrapv");
    let mut sources: Vec<_> = fs::read_dir(root.join("src")).unwrap()
        .map(|e| e.unwrap().path()).filter(|p| p.extension().and_then(|s| s.to_str()) == Some("c")).collect();
    sources.sort();
    for source in sources { println!("cargo:rerun-if-changed={}", source.display()); build.file(source); }
    build.compile("convertit_silk");
}
