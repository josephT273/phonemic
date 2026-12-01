//! Real-time Opus and PCM16 codec wrapper built on pure-Rust RFC 6716 (`opus1`).

use opus1::{Application, Bitrate, Channels, InbandFec, OpusDecoder, OpusEncoder, SampleRate};
use phonemic_protocol::AudioCodec;
use thiserror::Error;

#[derive(Debug, Error)]
pub enum CodecError {
    #[error("unsupported sample rate: {0} Hz")]
    UnsupportedSampleRate(u32),

    #[error("unsupported channel count: {0}")]
    UnsupportedChannels(u8),

    #[error("opus codec error: {0}")]
    Opus(#[from] opus1::Error),

    #[error("invalid PCM16 frame length ({0} bytes)")]
    InvalidPcmFrame(usize),
}

fn to_opus_rate(rate: u32) -> Result<SampleRate, CodecError> {
    match rate {
        8_000 => Ok(SampleRate::Hz8000),
        12_000 => Ok(SampleRate::Hz12000),
        16_000 => Ok(SampleRate::Hz16000),
        24_000 => Ok(SampleRate::Hz24000),
        48_000 => Ok(SampleRate::Hz48000),
        other => Err(CodecError::UnsupportedSampleRate(other)),
    }
}

fn to_opus_channels(channels: u8) -> Result<Channels, CodecError> {
    match channels {
        1 => Ok(Channels::Mono),
        2 => Ok(Channels::Stereo),
        other => Err(CodecError::UnsupportedChannels(other)),
    }
}

/// Real-time audio decoder supporting Opus (including PLC and in-band FEC) and PCM16.
pub struct AudioDecoder {
    codec: AudioCodec,
    sample_rate_hz: u32,
    channels: u8,
    opus: Option<OpusDecoder>,
}

impl AudioDecoder {
    pub fn new(codec: AudioCodec, sample_rate_hz: u32, channels: u8) -> Result<Self, CodecError> {
        let opus = match codec {
            AudioCodec::Opus => {
                let sr = to_opus_rate(sample_rate_hz)?;
                let ch = to_opus_channels(channels)?;
                Some(OpusDecoder::new(sr, ch)?)
            }
            AudioCodec::Pcm16 => {
                if channels == 0 || channels > 2 {
                    return Err(CodecError::UnsupportedChannels(channels));
                }
                None
            }
        };
        Ok(Self {
            codec,
            sample_rate_hz,
            channels,
            opus,
        })
    }

    pub fn sample_rate_hz(&self) -> u32 {
        self.sample_rate_hz
    }

    pub fn channels(&self) -> u8 {
        self.channels
    }

    /// Decode an encoded packet into interleaved `f32` PCM samples in `[-1.0, 1.0]`.
    pub fn decode(
        &mut self,
        packet: &[u8],
        frame_samples_per_channel: usize,
    ) -> Result<Vec<f32>, CodecError> {
        match self.codec {
            AudioCodec::Opus => {
                let dec = self.opus.as_mut().expect("opus initialized");
                let total_samples = frame_samples_per_channel * self.channels as usize;
                let mut out = vec![0.0f32; total_samples];
                let decoded_per_ch = dec.decode(packet, frame_samples_per_channel, &mut out)?;
                out.truncate(decoded_per_ch * self.channels as usize);
                Ok(out)
            }
            AudioCodec::Pcm16 => {
                if !packet.len().is_multiple_of(2) {
                    return Err(CodecError::InvalidPcmFrame(packet.len()));
                }
                let mut out = Vec::with_capacity(packet.len() / 2);
                for chunk in packet.as_chunks::<2>().0 {
                    let s = i16::from_le_bytes([chunk[0], chunk[1]]);
                    out.push(s as f32 / 32768.0);
                }
                Ok(out)
            }
        }
    }

    /// Conceal a lost packet using Opus PLC (or fade-out silence for PCM16).
    pub fn decode_plc(&mut self, frame_samples_per_channel: usize) -> Result<Vec<f32>, CodecError> {
        match self.codec {
            AudioCodec::Opus => {
                let dec = self.opus.as_mut().expect("opus initialized");
                let total = frame_samples_per_channel * self.channels as usize;
                let mut out = vec![0.0f32; total];
                let decoded = dec.decode(&[], frame_samples_per_channel, &mut out)?;
                out.truncate(decoded * self.channels as usize);
                Ok(out)
            }
            AudioCodec::Pcm16 => Ok(vec![
                0.0f32;
                frame_samples_per_channel * self.channels as usize
            ]),
        }
    }

    /// Recover a lost packet using in-band FEC carried in `next_packet`.
    pub fn decode_fec(
        &mut self,
        next_packet: &[u8],
        lost_samples_per_channel: usize,
    ) -> Result<Vec<f32>, CodecError> {
        match self.codec {
            AudioCodec::Opus => {
                let dec = self.opus.as_mut().expect("opus initialized");
                let total = lost_samples_per_channel * self.channels as usize;
                let mut out = vec![0.0f32; total];
                let decoded = dec.decode_fec(next_packet, lost_samples_per_channel, &mut out)?;
                out.truncate(decoded * self.channels as usize);
                Ok(out)
            }
            AudioCodec::Pcm16 => Ok(vec![
                0.0f32;
                lost_samples_per_channel * self.channels as usize
            ]),
        }
    }
}

/// Real-time Opus/PCM16 encoder used in diagnostics, loopback self-tests, and integration suites.
pub struct AudioEncoder {
    codec: AudioCodec,
    channels: u8,
    opus: Option<OpusEncoder>,
}

impl AudioEncoder {
    pub fn new(
        codec: AudioCodec,
        sample_rate_hz: u32,
        channels: u8,
        bitrate_bps: i32,
        inband_fec: bool,
    ) -> Result<Self, CodecError> {
        let opus = match codec {
            AudioCodec::Opus => {
                let sr = to_opus_rate(sample_rate_hz)?;
                let ch = to_opus_channels(channels)?;
                let mut enc = OpusEncoder::new(sr, ch, Application::Voip)?;
                if let Some(nz) = std::num::NonZeroU32::new(bitrate_bps.max(6000) as u32) {
                    enc.set_bitrate(Bitrate::BitsPerSecond(nz));
                }
                enc.set_inband_fec(if inband_fec {
                    InbandFec::On
                } else {
                    InbandFec::Off
                });
                enc.set_packet_loss_perc(10)?;
                Some(enc)
            }
            AudioCodec::Pcm16 => None,
        };
        Ok(Self {
            codec,
            channels,
            opus,
        })
    }

    pub fn encode(
        &mut self,
        pcm: &[f32],
        frame_samples_per_channel: usize,
    ) -> Result<Vec<u8>, CodecError> {
        match self.codec {
            AudioCodec::Opus => {
                let enc = self.opus.as_mut().expect("opus initialized");
                let mut packet = vec![0u8; 4000];
                let len = enc.encode(pcm, frame_samples_per_channel, &mut packet)?;
                packet.truncate(len);
                Ok(packet)
            }
            AudioCodec::Pcm16 => {
                let mut out = Vec::with_capacity(pcm.len() * 2);
                for &s in pcm
                    .iter()
                    .take(frame_samples_per_channel * self.channels as usize)
                {
                    let clamped = (s.clamp(-1.0, 1.0) * 32767.0) as i16;
                    out.extend_from_slice(&clamped.to_le_bytes());
                }
                Ok(out)
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn opus_encode_decode_and_plc_roundtrip() {
        let mut enc = AudioEncoder::new(AudioCodec::Opus, 48_000, 1, 48_000, true).unwrap();
        let mut dec = AudioDecoder::new(AudioCodec::Opus, 48_000, 1).unwrap();

        let pcm: Vec<f32> = (0..960)
            .map(|i| (i as f32 * 2.0 * std::f32::consts::PI * 440.0 / 48_000.0).sin() * 0.4)
            .collect();

        let encoded = enc.encode(&pcm, 960).unwrap();
        assert!(!encoded.is_empty());

        let decoded = dec.decode(&encoded, 960).unwrap();
        assert_eq!(decoded.len(), 960);

        let plc = dec.decode_plc(960).unwrap();
        assert_eq!(plc.len(), 960);
    }

    #[test]
    fn pcm16_encode_decode_roundtrip() {
        let mut enc = AudioEncoder::new(AudioCodec::Pcm16, 48_000, 2, 0, false).unwrap();
        let mut dec = AudioDecoder::new(AudioCodec::Pcm16, 48_000, 2).unwrap();

        let pcm = vec![0.25f32, -0.25f32, 0.5f32, -0.5f32];
        let encoded = enc.encode(&pcm, 2).unwrap();
        let decoded = dec.decode(&encoded, 2).unwrap();
        assert_eq!(decoded.len(), 4);
        assert!((decoded[0] - 0.25).abs() < 0.001);
        assert!((decoded[1] + 0.25).abs() < 0.001);
    }
}
