//! Linha do tempo de áudio: transforma blocos com carimbo de relógio em um fluxo contínuo.
//!
//! O relógio da placa de som nunca bate exatamente com o do PC. Corrigimos uma amostra por bloco
//! enquanto houver desvio (inaudível), e só saltamos quando há um buraco de verdade: o loopback
//! do Windows simplesmente para de entregar blocos quando nada toca.

use crate::{AUDIO_RATE, TICKS};
use std::collections::VecDeque;

/// Acima disto é buraco ou descontinuidade, não deriva: 20 ms.
const JUMP: i64 = AUDIO_RATE as i64 / 50;
/// Abaixo disto é ruído do carimbo: 1 ms.
const TOLERANCE: i64 = AUDIO_RATE as i64 / 1000;

pub type Frame = [f32; 2];

#[derive(Default)]
pub struct Timeline {
    buf: VecDeque<Frame>,
    /// Posição absoluta (em amostras desde o início da sessão) de `buf[0]`.
    start: i64,
    /// Maior desvio já corrigido aos poucos, para o relatório de saúde.
    pub max_drift: i64,
    pub gaps: u32,
}

pub fn to_samples(ticks: i64) -> i64 {
    (ticks as i128 * AUDIO_RATE as i128 / TICKS as i128) as i64
}
pub fn to_ticks(samples: i64) -> i64 {
    (samples as i128 * TICKS as i128 / AUDIO_RATE as i128) as i64
}

impl Timeline {
    /// `at` é o instante do primeiro quadro de `frames`, em ticks desde o início da sessão.
    pub fn push(&mut self, at: i64, frames: &[Frame]) {
        let want = to_samples(at);
        let end = self.start + self.buf.len() as i64;
        let diff = want - end;
        let mut frames = frames;
        if diff > JUMP {
            self.gaps += 1;
            if self.buf.is_empty() {
                self.start = want;
            } else {
                // Limita o silêncio em memória: a mixagem consome continuamente, 10 s já é anomalia.
                self.buf.extend(std::iter::repeat_n(
                    [0.0; 2],
                    diff.min(10 * AUDIO_RATE as i64) as usize,
                ));
            }
        } else if diff < -JUMP {
            // Bloco no passado: descarta o que já foi coberto.
            let skip = (-diff).min(frames.len() as i64) as usize;
            frames = &frames[skip..];
        } else if diff > TOLERANCE {
            self.max_drift = self.max_drift.max(diff);
            if let Some(f) = frames.first() {
                self.buf.push_back(*f);
            }
        } else if diff < -TOLERANCE && frames.len() > 1 {
            self.max_drift = self.max_drift.max(-diff);
            frames = &frames[1..];
        }
        self.buf.extend(frames);
    }

    /// Tira `n` quadros a partir da posição absoluta `pos`; o que faltar é silêncio.
    pub fn read(&mut self, pos: i64, n: usize) -> Vec<Frame> {
        let mut out = vec![[0.0; 2]; n];
        let late = (pos - self.start).max(0).min(self.buf.len() as i64) as usize;
        self.buf.drain(..late);
        self.start += late as i64;
        if self.buf.is_empty() {
            self.start = self.start.max(pos + n as i64);
            return out;
        }
        let lead = (self.start - pos).max(0) as usize;
        if lead < n {
            let take = (n - lead).min(self.buf.len());
            for (o, f) in out[lead..].iter_mut().zip(self.buf.drain(..take)) {
                *o = f;
            }
            self.start += take as i64;
        }
        out
    }
}

/// Soma com ganho e limita sem estalar: acima de 0,8 a curva comprime em direção a 1.
pub fn mix(dst: &mut [Frame], src: &[Frame], gain: f32) {
    for (d, s) in dst.iter_mut().zip(src) {
        d[0] += s[0] * gain;
        d[1] += s[1] * gain;
    }
}
pub fn to_i16(v: f32) -> i16 {
    let a = v.abs();
    let a = if a <= 0.8 {
        a
    } else {
        0.8 + 0.2 * ((a - 0.8) / 0.2).tanh()
    };
    (a.copysign(v) * 32767.0) as i16
}

#[cfg(test)]
mod tests {
    use super::*;

    fn block(n: usize, v: f32) -> Vec<Frame> {
        vec![[v, v]; n]
    }

    #[test]
    fn fills_gaps_with_silence_in_the_right_place() {
        let mut t = Timeline::default();
        t.push(0, &block(480, 1.0));
        t.push(TICKS, &block(480, 1.0)); // 1 s depois
        let out = t.read(0, AUDIO_RATE as usize + 480);
        assert_eq!(out.iter().filter(|f| f[0] == 1.0).count(), 960);
        assert_eq!(
            (out[479][0], out[480][0], out[47_999][0], out[48_000][0]),
            (1.0, 0.0, 0.0, 1.0)
        );
    }

    /// Placa de som 200 ppm rápida e lenta por duas horas: o desvio fica abaixo de 2 ms.
    #[test]
    fn two_hours_of_clock_drift_stay_in_sync() {
        for ppm in [200i64, -200] {
            let mut t = Timeline::default();
            let (mut pos, mut worst) = (0i64, 0i64);
            for i in 0..2 * 3600 * 100i64 {
                let at = i * 100_000 + i * 100_000 * ppm / 1_000_000;
                t.push(at, &block(480, 0.5));
                worst = worst.max((to_samples(at) + 480 - (t.start + t.buf.len() as i64)).abs());
                // A mixagem lê pelo relógio da sessão, 100 ms atrás.
                while pos + 960 < to_samples(at) - 4800 {
                    t.read(pos, 960);
                    pos += 960;
                }
            }
            assert!(worst <= 96, "desvio de {worst} amostras a {ppm} ppm");
            assert_eq!(t.gaps, 0);
        }
    }

    #[test]
    fn late_reader_and_empty_source_yield_silence() {
        let mut t = Timeline::default();
        assert!(t.read(0, 1024).iter().all(|f| f[0] == 0.0));
        t.push(0, &block(480, 1.0)); // chegou tarde demais
        assert!(t.read(1024, 1024).iter().all(|f| f[0] == 0.0));
        t.push(to_ticks(2048), &block(1024, 1.0));
        assert!(t.read(2048, 1024).iter().all(|f| f[0] == 1.0));
    }

    #[test]
    fn limiter_never_wraps() {
        assert_eq!(to_i16(0.5), 16383);
        assert!(to_i16(5.0) > 32000 && to_i16(-5.0) < -32000);
    }
}
