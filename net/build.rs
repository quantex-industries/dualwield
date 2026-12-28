fn main() {
    println!("cargo:rerun-if-changed=build.rs");
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("android") {
        // 16 KB pages; relative relocations packed (Android 9 and later)
        for a in ["-z,max-page-size=16384", "-soname,libdwnet.so", "--pack-dyn-relocs=relr"] {
            println!("cargo:rustc-link-arg-cdylib=-Wl,{a}");
        }
    }
}
