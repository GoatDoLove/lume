fn main() {
    if std::env::var("CARGO_CFG_WINDOWS").is_ok() {
        winresource::WindowsResource::new().set_icon("../../installer/lume.ico").set("ProductName", "Lume").set("FileDescription", "Lume (gravador)").compile().unwrap();
    }
}
