//! Media handed to a mirroring session by a platform's capture pipeline.
use anyhow::{Context, Result, ensure};
use std::{future::Future, ops::Range, time::Duration};

/// PCM bytes per audio packet: 352 stereo frames of signed 16-bit little endian.
pub const AUDIO_PACKET_BYTES: usize = 352 * 2 * 2;

/// A source of encoded video frames ([`VideoFrame`]) or audio packets
/// (`Vec<u8>` of exactly [`AUDIO_PACKET_BYTES`]). An error ends the session.
pub trait MediaSource<T>: Send + 'static {
    fn next(&mut self) -> impl Future<Output = Result<T>> + Send;
}

/// Receives frames pushed from another thread, e.g. a platform encoder callback.
impl<T: Send + 'static> MediaSource<T> for tokio::sync::mpsc::Receiver<T> {
    async fn next(&mut self) -> Result<T> {
        self.recv().await.context("Capture stopped")
    }
}

/// Real-time silence, for platforms or sessions without system audio capture.
pub struct Silence(tokio::time::Interval);

impl Silence {
    pub fn new() -> Self {
        let mut interval = tokio::time::interval(Duration::from_nanos(352 * 1_000_000_000 / 44100));
        interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Burst);
        Self(interval)
    }
}

impl Default for Silence {
    fn default() -> Self {
        Self::new()
    }
}

impl MediaSource<Vec<u8>> for Silence {
    async fn next(&mut self) -> Result<Vec<u8>> {
        self.0.tick().await;
        Ok(vec![0; AUDIO_PACKET_BYTES])
    }
}

/// Keep the encoder packet intact while exposing its NAL units without copying.
pub struct VideoFrame {
    packet: Vec<u8>,
    nals: Vec<Range<usize>>,
}

impl VideoFrame {
    /// Split one Annex-B access unit (or codec config) into NAL units.
    pub fn from_packet(packet: Vec<u8>) -> Result<Self> {
        let mut cursor = start_code(&packet, 0).context("Encoder returned non-Annex-B video")?;
        ensure!(cursor.0 == 0, "Unexpected data before H.264 start code");
        let mut nals = Vec::new();
        loop {
            let begin = cursor.0 + cursor.1;
            let next = start_code(&packet, begin);
            let end = next.map_or(packet.len(), |(offset, _)| offset);
            ensure!(end > begin, "Empty H.264 NAL unit");
            if packet[begin] & 31 != 9 {
                nals.push(begin..end);
            }
            match next {
                Some(next) => cursor = next,
                None => break,
            }
        }
        ensure!(!nals.is_empty(), "Encoded packet has no video NAL units");
        Ok(Self { packet, nals })
    }

    pub fn iter(&self) -> impl ExactSizeIterator<Item = &[u8]> {
        self.nals.iter().map(|range| &self.packet[range.clone()])
    }
}

fn start_code(data: &[u8], from: usize) -> Option<(usize, usize)> {
    (from..data.len().saturating_sub(2)).find_map(|index| {
        if data.get(index..index + 4) == Some(&[0, 0, 0, 1]) {
            Some((index, 4))
        } else if data.get(index..index + 3) == Some(&[0, 0, 1]) {
            Some((index, 3))
        } else {
            None
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn video_frame_borrows_nals_from_the_original_packet_and_skips_aud() {
        let packet = vec![
            0, 0, 0, 1, 0x09, 0xf0, 0, 0, 1, 0x67, 5, 0, 0, 0, 1, 0x68, 8, 0, 0, 1, 0x65, 0, 0, 3,
            1, 42,
        ];
        let original = packet.as_ptr();
        let frame = VideoFrame::from_packet(packet).unwrap();
        assert_eq!(frame.packet.as_ptr(), original);
        assert_eq!(
            frame.iter().collect::<Vec<_>>(),
            vec![&[0x67, 5][..], &[0x68, 8][..], &[0x65, 0, 0, 3, 1, 42][..]]
        );
        assert_eq!(
            frame.iter().next().unwrap().as_ptr(),
            frame.packet[9..].as_ptr()
        );
    }

    #[test]
    fn video_frame_rejects_missing_start_codes_and_empty_nals() {
        for packet in [
            vec![],
            vec![0x65, 1, 2],
            vec![1, 0, 0, 1, 0x65],
            vec![0, 0, 1],
            vec![0, 0, 1, 0, 0, 1, 0x65],
            vec![0, 0, 1, 0x09, 0xf0],
            vec![0, 0, 1, 0x65, 0, 0, 1],
        ] {
            assert!(VideoFrame::from_packet(packet).is_err());
        }
    }

    #[test]
    fn annex_b_supports_both_prefix_lengths() {
        let data = [0, 0, 0, 1, 0x67, 5, 0, 0, 1, 0x68];
        assert_eq!(start_code(&data, 0), Some((0, 4)));
        assert_eq!(start_code(&data, 4), Some((6, 3)));
        assert_eq!(start_code(&data[..3], 0), None);
    }

    #[tokio::test(start_paused = true)]
    async fn silence_is_paced_at_the_audio_packet_rate() {
        let mut silence = Silence::new();
        let started = tokio::time::Instant::now();
        for _ in 0..126 {
            assert_eq!(silence.next().await.unwrap().len(), AUDIO_PACKET_BYTES);
        }
        // 125 intervals of 352 frames at 44.1 kHz (997.7 ms); the first tick is
        // immediate and tokio's timer wheel has millisecond resolution.
        assert!((997..=998).contains(&started.elapsed().as_millis()));
    }
}
