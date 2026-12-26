//! Porta de ruído do microfone: cala teclado e ventoinha entre uma fala e outra.

use crate::timeline::Frame;

/// Tempo aberta depois da última fala, para não cortar o fim das palavras.
const HOLD: usize = 48_000 * 250 / 1000;
const ATTACK: f32 = 1.0 / (48_000.0 * 0.003);
const RELEASE: f32 = 1.0 / (48_000.0 * 0.12);

pub struct Gate {
    threshold: f32,
    left: usize,
    gain: f32,
}

impl Gate {
    /// `db` negativo; 0 desliga.
    pub fn new(db: i32) -> Option<Self> {
        (db < 0).then(|| Self { threshold: 10f32.powf(db as f32 / 20.0), left: 0, gain: 0.0 })
    }

    pub fn process(&mut self, frames: &mut [Frame]) {
        for f in frames {
            if f[0].abs().max(f[1].abs()) >= self.threshold {
                self.left = HOLD;
            }
            self.gain = if self.left > 0 { (self.gain + ATTACK).min(1.0) } else { (self.gain - RELEASE).max(0.0) };
            self.left = self.left.saturating_sub(1);
            f[0] *= self.gain;
            f[1] *= self.gain;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn silences_noise_and_keeps_speech() {
        let mut g = Gate::new(-40).unwrap();
        let mut noise = vec![[0.005; 2]; 9600];
        g.process(&mut noise);
        assert!(noise.iter().all(|f| f[0] == 0.0));
        let mut speech = vec![[0.3; 2]; 9600];
        g.process(&mut speech);
        assert!(speech[200..].iter().all(|f| f[0] == 0.3), "abre em poucos ms");
        let mut tail = vec![[0.005; 2]; 48_000];
        g.process(&mut tail);
        assert_eq!(tail[4800][0], 0.005, "segura o fim da palavra");
        assert_eq!(tail[47_999][0], 0.0);
        assert!(Gate::new(0).is_none());
    }
}
