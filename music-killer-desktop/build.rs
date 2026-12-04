use std::path::PathBuf;

/// WebView2 的导入库在运行时需要 WebView2Loader.dll。
/// 构建后把 DLL 放到可执行文件旁边，保证双击 exe 即可启动网页登录。
fn main() {
    println!("cargo:rerun-if-changed=native/WebView2Loader.dll");
    if std::env::var("CARGO_CFG_TARGET_OS").ok().as_deref() != Some("windows") {
        return;
    }
    let Ok(out_dir) = std::env::var("OUT_DIR") else {
        return;
    };
    let out_dir = PathBuf::from(out_dir);
    // OUT_DIR = <target>/<profile>/build/<pkg>-<hash>/out
    let Some(profile_dir) = out_dir
        .ancestors()
        .find(|path| path.file_name().and_then(|name| name.to_str()) == Some("build"))
        .and_then(|path| path.parent())
    else {
        return;
    };
    let Ok(manifest_dir) = std::env::var("CARGO_MANIFEST_DIR") else {
        return;
    };
    let source = PathBuf::from(manifest_dir).join("native/WebView2Loader.dll");
    let target = profile_dir.join("WebView2Loader.dll");
    if source.exists() {
        let _ = std::fs::copy(source, target);
    }
}
