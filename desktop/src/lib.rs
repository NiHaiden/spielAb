//! Linux desktop capture (desktop portal, PipeWire, FFmpeg) and session worker.
pub mod backend;
pub mod capture;
pub mod media;
pub use spielab_core::{mirror, pairing, settings};
