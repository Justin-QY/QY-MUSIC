use std::path::PathBuf;

/// WebView2 的导入库在运行时需要 WebView2Loader.dll。
/// 构建后把 DLL 放到可执行文件旁边，保证双击 exe 即可启动网页登录。
fn main() {
    // Windows exe 图标：用 windres 编译 assets/icon.ico，并把目标文件直接交给链接器。
    // （winres 在 GNU 工具链下走静态库，资源段会因为没被引用而被丢掉，所以这里手动调用）
    #[cfg(windows)]
    {
        use std::path::PathBuf;
        use std::process::Command;

        println!("cargo:rerun-if-changed=assets/icon.ico");
        let manifest = PathBuf::from(std::env::var("CARGO_MANIFEST_DIR").unwrap());
        let icon = manifest.join("assets").join("icon.ico");
        let out = PathBuf::from(std::env::var("OUT_DIR").unwrap());
        let rc = out.join("icon.rc");
        let obj = out.join("icon-resource.o");
        let rc_text = format!(
            "1 ICON \"{}\"\n",
            icon.display().to_string().replace('\\', "/")
        );
        if std::fs::write(&rc, rc_text).is_ok() {
            match Command::new("windres")
                .arg(&rc)
                .arg("-O")
                .arg("coff")
                .arg("-o")
                .arg(&obj)
                .status()
            {
                Ok(status) if status.success() => {
                    println!("cargo:rustc-link-arg={}", obj.display());
                }
                Ok(status) => println!("cargo:warning=windres 退出码 {status}，exe 图标未注入"),
                Err(err) => println!("cargo:warning=找不到 windres（{err}），exe 图标未注入"),
            }
        }
    }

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
