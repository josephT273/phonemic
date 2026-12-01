//! Modular audio receiving & processing engine for PhoneMic Desktop.
//!
//! Completely decoupled from operating-system virtual microphone drivers and
//! network transports. Handles:
//! - Jitter buffering & out-of-order reassembly
//! - Packet loss concealment (Opus PLC + in-band FEC)
//! - Sample-rate conversion & clock drift compensation
//! - Channel conversion (mono <-> stereo)
//! - Volume gain ramping & mute
//! - Peak / RMS dBFS level monitoring & clipping detection
//! - Stream recovery state machine

use phonemic_codec::{AudioDecoder, CodecError};
use phonemic_protocol::{AudioCodec, AudioPacket};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::Arc;
use thiserror::Error;

#[derive(Debug, Error)]
pub enum AudioEngineError {
    #[error("codec error: {0}")]
    Codec(#[from] CodecError),

    #[error("invalid audio configuration: {0}")]
    InvalidConfig(String),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum StreamRecoveryState {
    Idle,
    Buffering,
    Active,
    Concealing,
    Recovering,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AudioEngineConfig {
    pub output_sample_rate_hz: u32,
    pub output_channels: u8,
    pub frame_duration_ms: u16,
    pub min_jitter_ms: u16,
    pub target_jitter_ms: u16,
    pub max_jitter_ms: u16,
    pub initial_volume: f32,
    pub initial_muted: bool,
}

impl Default for AudioEngineConfig {
    fn default() -> Self {
        Self {
            output_sample_rate_hz: 48_000,
            output_channels: 1,
            frame_duration_ms: 20,
            min_jitter_ms: 10,
            target_jitter_ms: 20,
            max_jitter_ms: 120,
            initial_volume: 1.0,
            initial_muted: false,
        }
    }
}

/// Lock-free atomic audio metrics snapshot readable by CLI/diagnostics at any time.
#[derive(Debug, Default)]
pub struct AudioMetrics {
    pub packets_enqueued: AtomicU64,
    pub packets_decoded: AtomicU64,
    pub packets_lost: AtomicU64,
    pub packets_fec_recovered: AtomicU64,
    pub packets_late_dropped: AtomicU64,
    pub underruns: AtomicU64,
    pub clipping_events: AtomicU64,
    peak_bits: AtomicU32,
    rms_bits: AtomicU32,
    jitter_ms_bits: AtomicU32,
    pub muted: AtomicBool,
    volume_bits: AtomicU32,
}

impl AudioMetrics {
    pub fn new(initial_volume: f32, initial_muted: bool) -> Self {
        Self {
            muted: AtomicBool::new(initial_muted),
            volume_bits: AtomicU32::new(initial_volume.to_bits()),
            ..Default::default()
        }
    }

    pub fn set_levels(&self, peak: f32, rms: f32) {
        self.peak_bits.store(peak.to_bits(), Ordering::Relaxed);
        self.rms_bits.store(rms.to_bits(), Ordering::Relaxed);
    }

    pub fn set_jitter_ms(&self, jitter_ms: f32) {
        self.jitter_ms_bits
            .store(jitter_ms.to_bits(), Ordering::Relaxed);
    }

    pub fn snapshot(
        &self,
        buffered_frames: usize,
        state: StreamRecoveryState,
    ) -> AudioMetricsSnapshot {
        let peak = f32::from_bits(self.peak_bits.load(Ordering::Relaxed));
        let rms = f32::from_bits(self.rms_bits.load(Ordering::Relaxed));
        let peak_dbfs = if peak > 1e-6 {
            20.0 * peak.log10()
        } else {
            -120.0
        };
        let rms_dbfs = if rms > 1e-6 {
            20.0 * rms.log10()
        } else {
            -120.0
        };
        AudioMetricsSnapshot {
            packets_enqueued: self.packets_enqueued.load(Ordering::Relaxed),
            packets_decoded: self.packets_decoded.load(Ordering::Relaxed),
            packets_lost: self.packets_lost.load(Ordering::Relaxed),
            packets_fec_recovered: self.packets_fec_recovered.load(Ordering::Relaxed),
            packets_late_dropped: self.packets_late_dropped.load(Ordering::Relaxed),
            underruns: self.underruns.load(Ordering::Relaxed),
            clipping_events: self.clipping_events.load(Ordering::Relaxed),
            peak_linear: peak,
            rms_linear: rms,
            peak_dbfs,
            rms_dbfs,
            jitter_ms: f32::from_bits(self.jitter_ms_bits.load(Ordering::Relaxed)),
            buffered_frames,
            muted: self.muted.load(Ordering::Relaxed),
            volume: f32::from_bits(self.volume_bits.load(Ordering::Relaxed)),
            state,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AudioMetricsSnapshot {
    pub packets_enqueued: u64,
    pub packets_decoded: u64,
    pub packets_lost: u64,
    pub packets_fec_recovered: u64,
    pub packets_late_dropped: u64,
    pub underruns: u64,
    pub clipping_events: u64,
    pub peak_linear: f32,
    pub rms_linear: f32,
    pub peak_dbfs: f32,
    pub rms_dbfs: f32,
    pub jitter_ms: f32,
    pub buffered_frames: usize,
    pub muted: bool,
    pub volume: f32,
    pub state: StreamRecoveryState,
}

/// Ordered jitter buffer keyed by packet sequence number.
pub struct JitterBuffer {
    queue: BTreeMap<u64, AudioPacket>,
    next_expected_seq: Option<u64>,
    max_frames: usize,
    target_frames: usize,
    primed: bool,
    last_arrival_delta_ms: f32,
    expected_frame_ms: f32,
    last_arrival: Option<std::time::Instant>,
}

impl JitterBuffer {
    pub fn new(target_ms: u16, max_ms: u16, frame_duration_ms: u16) -> Self {
        let fd = frame_duration_ms.max(5) as usize;
        let target_frames = (target_ms as usize).div_ceil(fd);
        let max_frames = (max_ms as usize).div_ceil(fd).max(target_frames + 2);
        Self {
            queue: BTreeMap::new(),
            next_expected_seq: None,
            max_frames,
            target_frames: target_frames.max(1),
            primed: false,
            last_arrival_delta_ms: 0.0,
            expected_frame_ms: fd as f32,
            last_arrival: None,
        }
    }

    pub fn push(&mut self, packet: AudioPacket) -> bool {
        if let Some(expected) = self.next_expected_seq {
            if packet.sequence < expected {
                return false;
            }
        }
        let now = std::time::Instant::now();
        if let Some(prev) = self.last_arrival {
            let elapsed_ms = now.saturating_duration_since(prev).as_secs_f32() * 1000.0;
            self.update_jitter_estimate(elapsed_ms - self.expected_frame_ms);
        }
        self.last_arrival = Some(now);
        self.queue.insert(packet.sequence, packet);
        while self.queue.len() > self.max_frames {
            if let Some((&oldest_seq, _)) = self.queue.iter().next() {
                self.queue.remove(&oldest_seq);
                if let Some(exp) = self.next_expected_seq {
                    if oldest_seq >= exp {
                        self.next_expected_seq = Some(oldest_seq + 1);
                    }
                }
            }
        }
        if !self.primed && self.queue.len() >= self.target_frames {
            self.primed = true;
        }
        true
    }

    pub fn is_primed(&self) -> bool {
        self.primed
    }

    pub fn len(&self) -> usize {
        self.queue.len()
    }

    pub fn is_empty(&self) -> bool {
        self.queue.is_empty()
    }

    pub fn reset(&mut self) {
        self.queue.clear();
        self.next_expected_seq = None;
        self.primed = false;
        self.last_arrival = None;
        self.last_arrival_delta_ms = 0.0;
    }

    pub fn update_jitter_estimate(&mut self, delta_ms: f32) {
        self.last_arrival_delta_ms = 0.875 * self.last_arrival_delta_ms + 0.125 * delta_ms.abs();
    }

    pub fn jitter_estimate_ms(&self) -> f32 {
        self.last_arrival_delta_ms
    }

    /// Pop the next frame in sequence order, returning `PopOutcome::Missing` when
    /// a gap exists (with optional lookahead packet for in-band FEC).
    pub fn pop_next(&mut self) -> PopOutcome {
        if !self.primed {
            return PopOutcome::Buffering;
        }
        let expected = match self.next_expected_seq {
            Some(s) => s,
            None => {
                if let Some(&first) = self.queue.keys().next() {
                    self.next_expected_seq = Some(first);
                    first
                } else {
                    self.primed = false;
                    return PopOutcome::Underrun;
                }
            }
        };

        if let Some(pkt) = self.queue.remove(&expected) {
            self.next_expected_seq = Some(expected + 1);
            PopOutcome::Packet(pkt)
        } else if let Some(next_pkt) = self.queue.get(&(expected + 1)).cloned() {
            self.next_expected_seq = Some(expected + 1);
            PopOutcome::MissingWithLookahead(next_pkt)
        } else if let Some((&future_seq, _)) = self.queue.iter().next() {
            if future_seq - expected > self.max_frames as u64 {
                self.next_expected_seq = Some(future_seq);
                if let Some(pkt) = self.queue.remove(&future_seq) {
                    self.next_expected_seq = Some(future_seq + 1);
                    return PopOutcome::Packet(pkt);
                }
            }
            self.next_expected_seq = Some(expected + 1);
            PopOutcome::Missing
        } else {
            self.primed = false;
            self.next_expected_seq = None;
            PopOutcome::Underrun
        }
    }
}

pub enum PopOutcome {
    Buffering,
    Packet(AudioPacket),
    MissingWithLookahead(AudioPacket),
    Missing,
    Underrun,
}

/// Convert interleaved PCM between mono and stereo.
pub fn convert_channels(samples: &[f32], in_ch: u8, out_ch: u8) -> Vec<f32> {
    if in_ch == out_ch {
        return samples.to_vec();
    }
    match (in_ch, out_ch) {
        (1, 2) => {
            let mut out = Vec::with_capacity(samples.len() * 2);
            for &s in samples {
                out.push(s);
                out.push(s);
            }
            out
        }
        (2, 1) => {
            let mut out = Vec::with_capacity(samples.len() / 2);
            for frame in samples.as_chunks::<2>().0 {
                out.push(0.5 * (frame[0] + frame[1]));
            }
            out
        }
        _ => samples.to_vec(),
    }
}

/// Linear / clock-drift-aware resampler for interleaved PCM frames.
pub fn resample_interleaved(
    input: &[f32],
    channels: u8,
    in_rate: u32,
    out_rate: u32,
    drift_ratio: f64,
) -> Vec<f32> {
    let ch = channels.max(1) as usize;
    let in_frames = input.len() / ch;
    if in_frames == 0 {
        return Vec::new();
    }
    let effective_ratio = (in_rate as f64 / out_rate as f64) * drift_ratio;
    if (effective_ratio - 1.0).abs() < 1e-6 {
        return input.to_vec();
    }

    let out_frames = ((in_frames as f64) / effective_ratio).round().max(1.0) as usize;
    let mut out = Vec::with_capacity(out_frames * ch);

    for i in 0..out_frames {
        let src_pos = (i as f64) * effective_ratio;
        let idx0 = (src_pos.floor() as usize).min(in_frames - 1);
        let idx1 = (idx0 + 1).min(in_frames - 1);
        let frac = (src_pos - idx0 as f64) as f32;

        for c in 0..ch {
            let s0 = input[idx0 * ch + c];
            let s1 = input[idx1 * ch + c];
            out.push(s0 + (s1 - s0) * frac);
        }
    }
    out
}

/// Stateful linear resampler preserving phase and boundary samples across frames.
#[derive(Debug, Clone)]
pub struct StatefulResampler {
    channels: usize,
    prev_tail: Vec<f32>,
    phase: f64,
}

impl StatefulResampler {
    pub fn new(channels: u8) -> Self {
        let ch = channels.max(1) as usize;
        Self {
            channels: ch,
            prev_tail: vec![0.0; ch],
            phase: 0.0,
        }
    }

    pub fn reset(&mut self, channels: u8) {
        let ch = channels.max(1) as usize;
        self.channels = ch;
        self.prev_tail = vec![0.0; ch];
        self.phase = 0.0;
    }

    pub fn process(
        &mut self,
        input: &[f32],
        in_rate: u32,
        out_rate: u32,
        drift_ratio: f64,
    ) -> Vec<f32> {
        let ch = self.channels;
        let in_frames = input.len() / ch;
        if in_frames == 0 {
            return Vec::new();
        }
        let effective_ratio = (in_rate as f64 / out_rate as f64) * drift_ratio;
        if (effective_ratio - 1.0).abs() < 1e-6 && self.phase.abs() < 1e-6 {
            let last_start = (in_frames - 1) * ch;
            self.prev_tail
                .copy_from_slice(&input[last_start..last_start + ch]);
            return input.to_vec();
        }

        let mut pos = self.phase;
        let max_pos = (in_frames as f64) - 1.0;
        let est_out = (((in_frames as f64) / effective_ratio).ceil() as usize + 2) * ch;
        let mut out = Vec::with_capacity(est_out);

        while pos <= max_pos {
            let s0_idx = pos.floor() as isize;
            let frac = (pos - s0_idx as f64) as f32;
            let s1_idx = s0_idx + 1;

            for c in 0..ch {
                let s0 = if s0_idx < 0 {
                    self.prev_tail[c]
                } else {
                    input[s0_idx as usize * ch + c]
                };
                let s1 = if s1_idx < 0 {
                    self.prev_tail[c]
                } else if (s1_idx as usize) >= in_frames {
                    input[(in_frames - 1) * ch + c]
                } else {
                    input[s1_idx as usize * ch + c]
                };
                out.push(s0 + (s1 - s0) * frac);
            }
            pos += effective_ratio;
        }

        self.phase = pos - (in_frames as f64);
        let last_start = (in_frames - 1) * ch;
        self.prev_tail
            .copy_from_slice(&input[last_start..last_start + ch]);
        out
    }
}

/// Complete real-time audio processing pipeline producing fixed-rate output PCM
/// ready for a native platform virtual microphone sink.
pub struct AudioEngine {
    config: AudioEngineConfig,
    decoder: Option<AudioDecoder>,
    active_codec: AudioCodec,
    active_in_rate: u32,
    active_in_channels: u8,
    jitter: JitterBuffer,
    resampler: StatefulResampler,
    state: StreamRecoveryState,
    current_gain: f32,
    target_volume: f32,
    muted: bool,
    clock_drift_ratio: f64,
    consecutive_losses: u32,
    pub metrics: Arc<AudioMetrics>,
}

impl AudioEngine {
    pub fn new(config: AudioEngineConfig) -> Result<Self, AudioEngineError> {
        if config.output_channels == 0 || config.output_channels > 2 {
            return Err(AudioEngineError::InvalidConfig(
                "output_channels must be 1 or 2".into(),
            ));
        }
        let target_volume = config.initial_volume.clamp(0.0, 2.0);
        let current_gain = if config.initial_muted {
            0.0
        } else {
            target_volume
        };
        let metrics = Arc::new(AudioMetrics::new(target_volume, config.initial_muted));
        let jitter = JitterBuffer::new(
            config.target_jitter_ms,
            config.max_jitter_ms,
            config.frame_duration_ms,
        );
        let resampler = StatefulResampler::new(config.output_channels);
        Ok(Self {
            muted: config.initial_muted,
            config,
            decoder: None,
            active_codec: AudioCodec::Opus,
            active_in_rate: 48_000,
            active_in_channels: 1,
            jitter,
            resampler,
            state: StreamRecoveryState::Idle,
            current_gain,
            target_volume,
            clock_drift_ratio: 1.0,
            consecutive_losses: 0,
            metrics,
        })
    }

    pub fn set_volume(&mut self, volume: f32) {
        let clamped = volume.clamp(0.0, 2.0);
        self.target_volume = clamped;
        self.metrics
            .volume_bits
            .store(clamped.to_bits(), Ordering::Relaxed);
    }

    pub fn set_muted(&mut self, muted: bool) {
        self.muted = muted;
        self.metrics.muted.store(muted, Ordering::Relaxed);
    }

    pub fn set_clock_drift_ppm(&mut self, ppm: f64) {
        let clamped = ppm.clamp(-500.0, 500.0);
        self.clock_drift_ratio = 1.0 + (clamped / 1_000_000.0);
    }

    pub fn push_packet(&mut self, packet: AudioPacket) {
        self.metrics
            .packets_enqueued
            .fetch_add(1, Ordering::Relaxed);
        if self.state == StreamRecoveryState::Idle {
            self.state = StreamRecoveryState::Buffering;
        }
        if !self.jitter.push(packet) {
            self.metrics
                .packets_late_dropped
                .fetch_add(1, Ordering::Relaxed);
        }
        self.metrics.set_jitter_ms(self.jitter.jitter_estimate_ms());
    }

    pub fn state(&self) -> StreamRecoveryState {
        self.state
    }

    pub fn metrics_snapshot(&self) -> AudioMetricsSnapshot {
        self.metrics.snapshot(self.jitter.len(), self.state)
    }

    pub fn reset(&mut self) {
        self.jitter.reset();
        self.resampler.reset(self.config.output_channels);
        self.state = StreamRecoveryState::Idle;
        self.consecutive_losses = 0;
    }

    fn ensure_decoder(
        &mut self,
        codec: AudioCodec,
        sample_rate_hz: u32,
        channels: u8,
    ) -> Result<&mut AudioDecoder, AudioEngineError> {
        let needs_reinit = self.decoder.is_none()
            || self.active_codec != codec
            || self.active_in_rate != sample_rate_hz
            || self.active_in_channels != channels;
        if needs_reinit {
            self.decoder = Some(AudioDecoder::new(codec, sample_rate_hz, channels)?);
            self.active_codec = codec;
            self.active_in_rate = sample_rate_hz;
            self.active_in_channels = channels;
        }
        Ok(self.decoder.as_mut().expect("decoder initialized"))
    }

    /// Pull one output frame (`frame_duration_ms` at `output_sample_rate_hz`, `output_channels`)
    /// ready to feed into the native virtual microphone sink.
    pub fn pull_output_frame(&mut self) -> Result<Vec<f32>, AudioEngineError> {
        let out_samples_per_ch = (self.config.output_sample_rate_hz as usize
            * self.config.frame_duration_ms as usize)
            / 1000;
        let out_total = out_samples_per_ch * self.config.output_channels as usize;

        let in_frame_samples =
            (self.active_in_rate as usize * self.config.frame_duration_ms as usize) / 1000;

        let raw_pcm = match self.jitter.pop_next() {
            PopOutcome::Buffering => {
                self.state = StreamRecoveryState::Buffering;
                vec![0.0f32; out_total]
            }
            PopOutcome::Underrun => {
                self.metrics.underruns.fetch_add(1, Ordering::Relaxed);
                self.state = StreamRecoveryState::Buffering;
                vec![0.0f32; out_total]
            }
            PopOutcome::Packet(pkt) => {
                self.consecutive_losses = 0;
                self.state = if self.state == StreamRecoveryState::Concealing {
                    StreamRecoveryState::Recovering
                } else {
                    StreamRecoveryState::Active
                };
                if pkt.dtx_silence || pkt.sender_muted {
                    self.metrics.packets_decoded.fetch_add(1, Ordering::Relaxed);
                    vec![0.0f32; out_total]
                } else {
                    let dec = self.ensure_decoder(pkt.codec, pkt.sample_rate_hz, pkt.channels)?;
                    let decoded = dec.decode(&pkt.data, pkt.frame_samples_per_channel as usize)?;
                    self.metrics.packets_decoded.fetch_add(1, Ordering::Relaxed);
                    let ch_conv =
                        convert_channels(&decoded, pkt.channels, self.config.output_channels);
                    self.resampler.process(
                        &ch_conv,
                        pkt.sample_rate_hz,
                        self.config.output_sample_rate_hz,
                        self.clock_drift_ratio,
                    )
                }
            }
            PopOutcome::MissingWithLookahead(next_pkt) => {
                self.metrics.packets_lost.fetch_add(1, Ordering::Relaxed);
                self.consecutive_losses += 1;
                self.state = StreamRecoveryState::Concealing;
                let in_rate = next_pkt.sample_rate_hz;
                let in_ch = next_pkt.channels;
                let dec = self.ensure_decoder(next_pkt.codec, in_rate, in_ch)?;
                let recovered = if next_pkt.has_fec {
                    let out = dec
                        .decode_fec(&next_pkt.data, next_pkt.frame_samples_per_channel as usize)?;
                    self.metrics
                        .packets_fec_recovered
                        .fetch_add(1, Ordering::Relaxed);
                    out
                } else {
                    dec.decode_plc(next_pkt.frame_samples_per_channel as usize)?
                };
                let ch_conv = convert_channels(&recovered, in_ch, self.config.output_channels);
                self.resampler.process(
                    &ch_conv,
                    in_rate,
                    self.config.output_sample_rate_hz,
                    self.clock_drift_ratio,
                )
            }
            PopOutcome::Missing => {
                self.metrics.packets_lost.fetch_add(1, Ordering::Relaxed);
                self.consecutive_losses += 1;
                self.state = StreamRecoveryState::Concealing;
                if self.consecutive_losses > 10 {
                    vec![0.0f32; out_total]
                } else if let Some(dec) = self.decoder.as_mut() {
                    let plc = dec.decode_plc(in_frame_samples.max(480))?;
                    let ch_conv = convert_channels(
                        &plc,
                        self.active_in_channels,
                        self.config.output_channels,
                    );
                    self.resampler.process(
                        &ch_conv,
                        self.active_in_rate,
                        self.config.output_sample_rate_hz,
                        self.clock_drift_ratio,
                    )
                } else {
                    vec![0.0f32; out_total]
                }
            }
        };

        let mut out = raw_pcm;
        if out.len() != out_total {
            out.resize(out_total, 0.0);
        }

        // Apply smooth gain ramping, mute, clipping protection, and metering.
        let desired_gain = if self.muted { 0.0 } else { self.target_volume };
        let step = if !out.is_empty() {
            (desired_gain - self.current_gain) / out.len() as f32
        } else {
            0.0
        };

        let mut peak = 0.0f32;
        let mut sum_sq = 0.0f64;
        let mut clipped = false;

        for sample in &mut out {
            self.current_gain += step;
            let scaled = *sample * self.current_gain;
            if scaled.abs() >= 0.999 {
                clipped = true;
            }
            let clamped = scaled.clamp(-1.0, 1.0);
            *sample = clamped;
            let abs = clamped.abs();
            if abs > peak {
                peak = abs;
            }
            sum_sq += (clamped as f64) * (clamped as f64);
        }
        self.current_gain = desired_gain;

        if clipped {
            self.metrics.clipping_events.fetch_add(1, Ordering::Relaxed);
        }
        let rms = if !out.is_empty() {
            (sum_sq / out.len() as f64).sqrt() as f32
        } else {
            0.0
        };
        self.metrics.set_levels(peak, rms);

        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use bytes::Bytes;
    use phonemic_codec::AudioEncoder;

    #[test]
    fn jitter_buffer_orders_packets_and_handles_loss() {
        let mut engine = AudioEngine::new(AudioEngineConfig {
            target_jitter_ms: 20,
            ..Default::default()
        })
        .unwrap();

        let mut enc = AudioEncoder::new(AudioCodec::Opus, 48_000, 1, 48_000, true).unwrap();
        let sine: Vec<f32> = (0..960).map(|i| (i as f32 * 0.05).sin() * 0.3).collect();

        let make_pkt = |seq: u64, enc: &mut AudioEncoder| AudioPacket {
            sequence: seq,
            timestamp_us: seq * 20_000,
            dtx_silence: false,
            has_fec: true,
            sender_muted: false,
            codec: AudioCodec::Opus,
            sample_rate_hz: 48_000,
            channels: 1,
            frame_samples_per_channel: 960,
            data: Bytes::from(enc.encode(&sine, 960).unwrap()),
        };

        // Push seq 1 and seq 3 (skipping seq 2) out of order.
        engine.push_packet(make_pkt(3, &mut enc));
        engine.push_packet(make_pkt(1, &mut enc));

        let f1 = engine.pull_output_frame().unwrap();
        assert_eq!(f1.len(), 960);
        let f2_concealed = engine.pull_output_frame().unwrap();
        assert_eq!(f2_concealed.len(), 960);
        let f3 = engine.pull_output_frame().unwrap();
        assert_eq!(f3.len(), 960);

        let snap = engine.metrics_snapshot();
        assert_eq!(snap.packets_decoded, 2);
        assert_eq!(snap.packets_lost, 1);
    }

    #[test]
    fn clipping_and_mute_controls_work() {
        let mut engine = AudioEngine::new(AudioEngineConfig {
            target_jitter_ms: 20,
            output_channels: 2,
            ..Default::default()
        })
        .unwrap();
        let mut enc = AudioEncoder::new(AudioCodec::Pcm16, 48_000, 1, 0, false).unwrap();
        let loud = vec![0.9f32; 960];
        let data = Bytes::from(enc.encode(&loud, 960).unwrap());

        engine.set_volume(1.5);
        engine.push_packet(AudioPacket {
            sequence: 1,
            timestamp_us: 20_000,
            dtx_silence: false,
            has_fec: false,
            sender_muted: false,
            codec: AudioCodec::Pcm16,
            sample_rate_hz: 48_000,
            channels: 1,
            frame_samples_per_channel: 960,
            data: data.clone(),
        });
        let out = engine.pull_output_frame().unwrap();
        assert_eq!(out.len(), 1920);
        assert!(engine.metrics_snapshot().clipping_events >= 1);

        engine.set_muted(true);
        engine.push_packet(AudioPacket {
            sequence: 2,
            timestamp_us: 40_000,
            dtx_silence: false,
            has_fec: false,
            sender_muted: false,
            codec: AudioCodec::Pcm16,
            sample_rate_hz: 48_000,
            channels: 1,
            frame_samples_per_channel: 960,
            data,
        });
        let muted_out = engine.pull_output_frame().unwrap();
        assert!(muted_out.last().unwrap().abs() < 1e-4);
    }

    #[test]
    fn initial_muted_and_jitter_and_stateful_resampling() {
        let mut engine = AudioEngine::new(AudioEngineConfig {
            target_jitter_ms: 20,
            initial_muted: true,
            ..Default::default()
        })
        .unwrap();
        let mut enc = AudioEncoder::new(AudioCodec::Pcm16, 48_000, 1, 0, false).unwrap();
        let tone = vec![0.5f32; 960];
        let data = Bytes::from(enc.encode(&tone, 960).unwrap());

        for seq in 1..=2u64 {
            engine.push_packet(AudioPacket {
                sequence: seq,
                timestamp_us: seq * 20_000,
                dtx_silence: false,
                has_fec: false,
                sender_muted: false,
                codec: AudioCodec::Pcm16,
                sample_rate_hz: 48_000,
                channels: 1,
                frame_samples_per_channel: 960,
                data: data.clone(),
            });
        }
        let out = engine.pull_output_frame().unwrap();
        assert!(out.iter().all(|&s| s.abs() < 1e-6));
        let snap = engine.metrics_snapshot();
        assert!(snap.muted);
        assert!(snap.jitter_ms > 0.0);

        let mut resampler = StatefulResampler::new(1);
        let f1: Vec<f32> = (0..160).map(|i| i as f32 / 160.0).collect();
        let f2: Vec<f32> = (160..320).map(|i| i as f32 / 160.0).collect();
        let r1 = resampler.process(&f1, 16_000, 48_000, 1.0);
        let r2 = resampler.process(&f2, 16_000, 48_000, 1.0);
        assert!(!r1.is_empty() && !r2.is_empty());
        // Last sample of r1 and first sample of r2 should be monotonically continuous
        assert!(*r2.first().unwrap() >= *r1.last().unwrap());
    }
}
