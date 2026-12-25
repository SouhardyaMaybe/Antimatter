uniffi::setup_scaffolding!();

/// Returns a greeting from the Rust core.
#[uniffi::export]
fn hello() -> String {
    "Hello from Antimatter".to_string()
}
