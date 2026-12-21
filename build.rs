use std::env;
use std::path::PathBuf;
use std::process::Command;

fn main() {
    println!("cargo:rerun-if-changed=assets/logo.ico");
    println!("cargo:rerun-if-changed=assets/webview2_shim.c");
    println!("cargo:rerun-if-changed=assets/WebView2Loader_x64.dll");
    println!("cargo:rerun-if-changed=assets/icon_64.rgba");
    println!("cargo:rerun-if-changed=assets/icon_32.rgba");

    if cfg!(target_os = "windows") {
        let out_dir = PathBuf::from(env::var("OUT_DIR").unwrap());
        let ico_path = "assets/logo.ico";

        let rc_content = format!(
            r#"#pragma code_page(65001)
1 ICON "{ico_path}"
1 VERSIONINFO
FILEVERSION 4,7,0,0
PRODUCTVERSION 4,7,0,0
FILEOS 0x40004
FILETYPE 0x1
{{
  BLOCK "StringFileInfo"
  {{
    BLOCK "040904B0"
    {{
      VALUE "CompanyName", "Moshclusive"
      VALUE "FileDescription", "DropLane - Fast Portable Phone & PC File Transfer"
      VALUE "FileVersion", "4.7.0.0"
      VALUE "ProductName", "DropLane"
      VALUE "ProductVersion", "4.7.0.0"
    }}
  }}
  BLOCK "VarFileInfo"
  {{
    VALUE "Translation", 0x0409, 0x04B0
  }}
}}
"#
        );
        let rc_path = out_dir.join("ss_res.rc");
        std::fs::write(&rc_path, &rc_content).expect("Failed writing ss_res.rc");

        let target = env::var("TARGET").unwrap_or_default();
        if target.contains("msvc") {
            let mut res = winres::WindowsResource::new();
            res.set_icon(ico_path);
            res.set("CompanyName", "Moshclusive");
            res.set("FileDescription", "DropLane - Fast Portable Phone & PC File Transfer");
            res.set("FileVersion", "4.7.0.0");
            res.set("ProductName", "DropLane");
            res.set("ProductVersion", "4.7.0.0");
            res.compile().expect("winres compile failed");

            let obj_path = out_dir.join("webview2_shim.obj");
            let lib_path = out_dir.join("webview2loader.lib");

            let cc_status = Command::new("cl.exe")
                .args(["/nologo", "/O2", "/c", "assets/webview2_shim.c"])
                .arg(format!("/Fo:{}", obj_path.display()))
                .status()
                .expect("cl.exe is required");
            assert!(cc_status.success(), "cl.exe failed");

            let lib_status = Command::new("lib.exe")
                .arg("/NOLOGO")
                .arg(format!("/OUT:{}", lib_path.display()))
                .arg(&obj_path)
                .status()
                .expect("lib.exe is required");
            assert!(lib_status.success(), "lib.exe failed");

            println!("cargo:rustc-link-search=native={}", out_dir.display());
            println!("cargo:rustc-link-lib=static=webview2loader");
        } else {
            let res_obj = out_dir.join("ss_res.o");
            let wr_status = Command::new("windres")
                .args(["-i"])
                .arg(&rc_path)
                .args(["-o"])
                .arg(&res_obj)
                .args(["-O", "coff"])
                .status()
                .expect("windres is required");
            assert!(wr_status.success(), "windres failed");
            println!("cargo:rustc-link-arg={}", res_obj.display());

            let obj_path = out_dir.join("webview2_shim.o");
            let lib_path = out_dir.join("libwebview2loader.a");

            let cc_status = Command::new("gcc")
                .args(["-O2", "-c", "assets/webview2_shim.c", "-o"])
                .arg(&obj_path)
                .status()
                .expect("gcc is required");
            assert!(cc_status.success(), "gcc failed");

            let ar_status = Command::new("ar")
                .args(["rcs"])
                .arg(&lib_path)
                .arg(&obj_path)
                .status()
                .expect("ar is required");
            assert!(ar_status.success(), "ar failed");

            println!("cargo:rustc-link-search=native={}", out_dir.display());
            println!("cargo:rustc-link-lib=static=webview2loader");
        }
    }
}
