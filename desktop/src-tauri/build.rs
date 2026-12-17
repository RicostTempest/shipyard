fn main() {
    tauri_build::build();
    // Tauri embeds the Windows manifest in both binaries. Library tests also
    // link its common-controls imports and need their own version 6 manifest.
    if std::env::var("CARGO_CFG_TARGET_ENV").as_deref() == Ok("msvc") {
        println!("cargo:rustc-link-arg=/MANIFEST:EMBED");
        println!("cargo:rustc-link-arg-bin=shipyard-workbench=/MANIFEST:NO");
        println!("cargo:rustc-link-arg-bin=shipyard-mcp=/MANIFEST:NO");
        println!("cargo:rustc-link-arg=/MANIFESTDEPENDENCY:type='win32' name='Microsoft.Windows.Common-Controls' version='6.0.0.0' processorArchitecture='*' publicKeyToken='6595b64144ccf1df' language='*'");
    }
}
