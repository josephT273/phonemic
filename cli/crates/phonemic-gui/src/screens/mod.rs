//! One module per sidebar destination. Screens read state and send intents only.

pub mod audio;
pub mod connection;
pub mod dashboard;
pub mod devices;
pub mod diagnostics;
pub mod settings;

pub use dashboard::overview;
