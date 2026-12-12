use std::{env, fs, path::PathBuf};
fn main() {
    println!("cargo:rerun-if-env-changed=SILK_SDK_DIR");
    println!("cargo:rerun-if-changed=silk_bridge.c");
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
