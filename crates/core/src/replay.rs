//! Buffer de replay: pacotes já codificados na RAM, com teto de tempo e de bytes.
//! Quadros crus nunca entram aqui (um segundo de 1080p60 cru passa de 180 MB).

use crate::{Packet, TICKS};
use std::collections::VecDeque;

pub struct Replay {
    packets: VecDeque<Packet>,
    bytes: usize,
    max_ticks: i64,
    max_bytes: usize,
}

impl Replay {
    pub fn new(secs: u32, max_bytes: usize) -> Self {
        Self {
            packets: VecDeque::new(),
            bytes: 0,
            max_ticks: secs as i64 * TICKS,
            max_bytes,
        }
    }

    pub fn push(&mut self, p: Packet) {
        self.bytes += p.data.len();
        self.packets.push_back(p);
        // Joga fora o grupo de quadros mais antigo enquanto o que sobra ainda cobrir o pedido.
        while let Some(next) = self.second_key() {
            let covered = self.newest() - self.packets[next].pts >= self.max_ticks;
            if !covered && self.bytes <= self.max_bytes {
                break;
            }
            for p in self.packets.drain(..next) {
                self.bytes -= p.data.len();
            }
        }
        // Encoder que não manda quadros-chave: melhor recomeçar do que passar do teto.
        if self.bytes > self.max_bytes.saturating_mul(2) {
            self.packets.clear();
            self.bytes = 0;
        }
    }

    /// Posição do segundo quadro-chave: o primeiro ponto de corte possível.
    fn second_key(&self) -> Option<usize> {
        self.packets
            .iter()
            .enumerate()
            .filter(|(_, p)| p.track == 0 && p.key)
            .nth(1)
            .map(|(i, _)| i)
    }

    fn newest(&self) -> i64 {
        self.packets
            .iter()
            .rev()
            .find(|p| p.track == 0)
            .map_or(0, |p| p.pts)
    }

    fn oldest(&self) -> Option<i64> {
        self.packets
            .iter()
            .find(|p| p.track == 0 && p.key)
            .map(|p| p.pts)
    }

    pub fn bytes(&self) -> usize {
        self.bytes
    }

    /// Quanto o usuário realmente tem guardado agora, em ticks.
    pub fn covered(&self) -> i64 {
        self.oldest().map_or(0, |o| self.newest() - o)
    }

    /// Cópia barata (os dados são `Arc`) para salvar sem travar a captura.
    pub fn snapshot(&self) -> Vec<Packet> {
        self.packets.iter().cloned().collect()
    }

    pub fn clear(&mut self) {
        self.packets.clear();
        self.bytes = 0;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn p(track: usize, ms: i64, key: bool, n: usize) -> Packet {
        Packet {
            track,
            pts: ms * 10_000,
            key,
            data: vec![0; n].into(),
        }
    }

    #[test]
    fn keeps_requested_time_and_starts_on_keyframe() {
        let mut r = Replay::new(5, usize::MAX);
        for ms in (0..60_000).step_by(20) {
            r.push(p(0, ms, ms % 2000 == 0, 10));
            r.push(p(1, ms, true, 1));
        }
        let c = r.covered();
        assert!((5 * TICKS..=7 * TICKS).contains(&c), "{c}");
        let s = r.snapshot();
        assert!(s[0].track == 0 && s[0].key);
        assert_eq!(r.bytes(), s.iter().map(|p| p.data.len()).sum::<usize>());
    }

    #[test]
    fn byte_cap_wins_over_time() {
        let mut r = Replay::new(600, 1000);
        for ms in (0..60_000).step_by(100) {
            r.push(p(0, ms, ms % 1000 == 0, 50));
        }
        // Teto + no máximo um grupo de quadros ainda sem ponto de corte.
        assert!(r.bytes() <= 1000 + 500, "{}", r.bytes());
        assert!(r.covered() > 0);
    }
}
