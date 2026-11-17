#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

fn main() {
    if std::env::args().any(|arg| arg == "--mcp-headless") {
        if let Err(error) = shipyard_workbench_lib::run_mcp_headless() {
            eprintln!("{error}");
            std::process::exit(1);
        }
    } else {
        shipyard_workbench_lib::run();
    }
}
