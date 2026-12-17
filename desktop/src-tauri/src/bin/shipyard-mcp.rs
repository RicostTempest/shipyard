fn main() {
    if let Err(error) = shipyard_workbench_lib::run_mcp_stdio() {
        eprintln!("{error}");
        std::process::exit(1);
    }
}
