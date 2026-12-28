//! Antimatter core library.

pub mod terminal;

uniffi::setup_scaffolding!();

/// Returns the greeting shown by the Antimatter app.
#[uniffi::export]
pub fn hello() -> String {
    "Hello from Antimatter".to_string()
}

#[cfg(test)]
mod tests {
    use super::hello;

    #[test]
    fn hello_returns_expected_greeting() {
        assert_eq!(hello(), "Hello from Antimatter");
    }
}
