//! Platform-independent AirPlay 2 screen mirroring. Platforms supply encoded
//! H.264 access units and 44.1 kHz stereo PCM through [`media::MediaSource`].
pub mod media;
pub mod mirror;
pub mod pairing;
pub mod settings;
