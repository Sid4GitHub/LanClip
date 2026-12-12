use std::env;
use std::path::PathBuf;
use std::process::Command;

fn find_rc_exe() -> Option<PathBuf> {
    if let Ok(sdk_dir) = env::var("WindowsSdkDir") {
        if let Ok(ver) = env::var("WindowsSDKVersion") {
            let p = PathBuf::from(&sdk_dir)
                .join("bin")
                .join(ver.trim_end_matches('\\'))
                .join("x64")
                .join("rc.exe");
            if p.exists() {
                return Some(p);
            }
        }
    }
    let kits_bin = PathBuf::from(r"C:\Program Files (x86)\Windows Kits\10\bin");
    if let Ok(entries) = std::fs::read_dir(&kits_bin) {
        let mut versions: Vec<PathBuf> = entries
            .filter_map(|e| e.ok().map(|x| x.path()))
            .filter(|p| p.is_dir())
            .collect();
        versions.sort();
        versions.reverse();
        for dir in versions {
            let candidate = dir.join("x64").join("rc.exe");
            if candidate.exists() {
                return Some(candidate);
            }
        }
    }
    None
}

fn main() {
    println!("cargo:rerun-if-changed=assets/lanclip.rc");
    println!("cargo:rerun-if-changed=assets/lanclip.ico");
    println!("cargo:rerun-if-changed=assets/lanclip_tray.png");
    println!("cargo:rerun-if-changed=assets/lanclip_icon_256.png");

    if env::var("CARGO_CFG_TARGET_OS").as_deref() != Ok("windows") {
        return;
    }

    let Some(rc_exe) = find_rc_exe() else {
        println!("cargo:warning=rc.exe not found; skipping .exe icon resource embedding");
        return;
    };

    let out_dir = PathBuf::from(env::var("OUT_DIR").expect("OUT_DIR missing"));
    let res_path = out_dir.join("lanclip.res");

    let status = Command::new(&rc_exe)
        .args(["/nologo", "/fo"])
        .arg(&res_path)
        .arg("assets/lanclip.rc")
        .status();

    match status {
        Ok(s) if s.success() => {
            println!("cargo:rustc-link-arg-bins={}", res_path.display());
        }
        Ok(s) => {
            println!("cargo:warning=rc.exe exited with {s}; skipping .exe icon resource");
        }
        Err(e) => {
            println!("cargo:warning=Failed to run rc.exe ({e}); skipping .exe icon resource");
        }
    }
}
