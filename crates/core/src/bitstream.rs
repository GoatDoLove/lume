//! Conversão do que o encoder entrega (Annex B / OBUs) para o que o MP4 guarda.

use serde::{Deserialize, Serialize};

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Codec {
    H264,
    Hevc,
    Av1,
}

/// Divide um fluxo Annex B em NALs, sem os códigos de início.
pub fn nals(data: &[u8]) -> Vec<&[u8]> {
    let mut out = Vec::new();
    let mut start = None;
    let mut i = 0;
    while i + 3 <= data.len() {
        // O terceiro byte > 1 garante que nenhum código de início começa aqui, em i+1 ou em i+2.
        if data[i + 2] > 1 {
            i += 3;
        } else if data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1 {
            if let Some(s) = start {
                push_trimmed(&mut out, &data[s..i]);
            }
            start = Some(i + 3);
            i += 3;
        } else {
            i += 1;
        }
    }
    if let Some(s) = start {
        push_trimmed(&mut out, &data[s..]);
    }
    out
}

fn push_trimmed<'a>(out: &mut Vec<&'a [u8]>, mut nal: &'a [u8]) {
    // Zeros no fim pertencem ao próximo código de início (00 00 00 01), nunca ao NAL.
    while let [rest @ .., 0] = nal {
        nal = rest;
    }
    if !nal.is_empty() {
        out.push(nal);
    }
}

fn nal_type(codec: Codec, nal: &[u8]) -> u8 {
    match codec {
        Codec::Hevc => (nal[0] >> 1) & 0x3f,
        _ => nal[0] & 0x1f,
    }
}

/// Parâmetros e delimitadores vão no cabeçalho do MP4, não em cada amostra.
fn is_header(codec: Codec, t: u8) -> bool {
    match codec {
        Codec::H264 => matches!(t, 7..=9),
        Codec::Hevc => matches!(t, 32..=35),
        Codec::Av1 => false,
    }
}

/// Converte uma unidade de acesso do encoder em amostra MP4.
pub fn to_sample(codec: Codec, data: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(data.len() + 16);
    if codec == Codec::Av1 {
        for obu in obus(data) {
            // Temporal delimiter (2) é proibido em MP4.
            if obu.kind != 2 {
                out.extend_from_slice(obu.raw);
            }
        }
        return out;
    }
    for nal in nals(data) {
        if !is_header(codec, nal_type(codec, nal)) {
            out.extend_from_slice(&(nal.len() as u32).to_be_bytes());
            out.extend_from_slice(nal);
        }
    }
    out
}

/// Monta avcC / hvcC / av1C a partir do primeiro quadro-chave (ou do cabeçalho de sequência).
/// `None` quando os parâmetros ainda não apareceram.
pub fn decoder_config(codec: Codec, data: &[u8]) -> Option<Vec<u8>> {
    match codec {
        Codec::H264 => avcc(data),
        Codec::Hevc => hvcc(data),
        Codec::Av1 => av1c(data),
    }
}

fn find(codec: Codec, data: &[u8], t: u8) -> Vec<&[u8]> {
    let mut v: Vec<&[u8]> = Vec::new();
    for n in nals(data) {
        if nal_type(codec, n) == t && !v.contains(&n) {
            v.push(n);
        }
    }
    v
}

fn avcc(data: &[u8]) -> Option<Vec<u8>> {
    let sps = find(Codec::H264, data, 7);
    let pps = find(Codec::H264, data, 8);
    let s = *sps.first()?;
    if s.len() < 4 || pps.is_empty() {
        return None;
    }
    let mut o = vec![1, s[1], s[2], s[3], 0xff, 0xe0 | sps.len() as u8];
    put_nals(&mut o, &sps);
    o.push(pps.len() as u8);
    put_nals(&mut o, &pps);
    if matches!(s[1], 100 | 110 | 122 | 144) {
        // High: chroma 4:2:0, 8 bits, sem SPS-ext. O gravador só produz NV12.
        o.extend_from_slice(&[0xfd, 0xf8, 0xf8, 0]);
    }
    Some(o)
}

fn put_nals(o: &mut Vec<u8>, nals: &[&[u8]]) {
    for n in nals {
        o.extend_from_slice(&(n.len() as u16).to_be_bytes());
        o.extend_from_slice(n);
    }
}

fn hvcc(data: &[u8]) -> Option<Vec<u8>> {
    let sets = [32u8, 33, 34].map(|t| (t, find(Codec::Hevc, data, t)));
    if sets.iter().any(|(_, n)| n.is_empty()) {
        return None;
    }
    // Cabeçalho do NAL (2) + 1 byte de vps_id/sub_layers, depois 12 bytes de perfil/tier/nível.
    let sps = unescape(sets[1].1[0]);
    let ptl = sps.get(3..15)?;
    let mut o = vec![1];
    o.extend_from_slice(ptl);
    o.extend_from_slice(&[0xf0, 0, 0xfc, 0xfd, 0xf8, 0xf8, 0, 0]);
    // 1 sub-camada temporal, aninhada, comprimentos de 4 bytes.
    o.push(0b0000_1111);
    o.push(sets.len() as u8);
    for (t, n) in &sets {
        o.push(0x80 | t);
        o.extend_from_slice(&(n.len() as u16).to_be_bytes());
        put_nals(&mut o, n);
    }
    Some(o)
}

/// Remove os bytes de prevenção de emulação (00 00 03 -> 00 00).
fn unescape(nal: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(nal.len());
    let mut zeros = 0;
    for &b in nal {
        if zeros >= 2 && b == 3 {
            zeros = 0;
            continue;
        }
        zeros = if b == 0 { zeros + 1 } else { 0 };
        out.push(b);
    }
    out
}

struct Obu<'a> {
    kind: u8,
    payload: &'a [u8],
    raw: &'a [u8],
}

fn obus(data: &[u8]) -> Vec<Obu<'_>> {
    let mut out = Vec::new();
    let mut p = 0;
    while p < data.len() {
        let h = data[p];
        let mut q = p + 1 + ((h >> 2) & 1) as usize;
        let mut size = data.len().saturating_sub(q);
        if h & 2 != 0 {
            size = 0;
            for i in 0..8 {
                let Some(&b) = data.get(q) else { return out };
                q += 1;
                size |= ((b & 0x7f) as usize) << (i * 7);
                if b & 0x80 == 0 {
                    break;
                }
            }
        }
        let Some(end) = q.checked_add(size).filter(|e| *e <= data.len()) else {
            return out;
        };
        out.push(Obu {
            kind: (h >> 3) & 15,
            payload: &data[q..end],
            raw: &data[p..end],
        });
        p = end;
    }
    out
}

struct Bits<'a>(&'a [u8], usize);
impl Bits<'_> {
    fn get(&mut self, n: usize) -> Option<u32> {
        let mut v = 0;
        for _ in 0..n {
            let byte = *self.0.get(self.1 / 8)?;
            v = v << 1 | (byte >> (7 - self.1 % 8) & 1) as u32;
            self.1 += 1;
        }
        Some(v)
    }
}

fn av1c(data: &[u8]) -> Option<Vec<u8>> {
    let obus = obus(data);
    let seq = obus.iter().find(|o| o.kind == 1)?;
    let mut b = Bits(seq.payload, 0);
    let profile = b.get(3)?;
    b.get(1)?;
    let (level, tier);
    if b.get(1)? == 1 {
        level = b.get(5)?;
        tier = 0;
    } else {
        if b.get(1)? == 1 {
            // timing_info: duas palavras de 32 bits, depois equal_picture_interval.
            b.get(32)?;
            b.get(32)?;
            if b.get(1)? == 1 {
                let mut zeros = 0;
                while b.get(1)? == 0 {
                    zeros += 1;
                }
                b.get(zeros)?;
            }
            if b.get(1)? == 1 {
                b.get(5 + 32 + 5 + 5)?;
            }
        }
        b.get(1 + 5 + 12)?;
        level = b.get(5)?;
        tier = if level > 7 { b.get(1)? } else { 0 };
    }
    // 8 bits, 4:2:0: o gravador só produz NV12.
    let mut o = vec![
        0x81,
        (profile << 5 | level) as u8,
        (tier << 7) as u8 | 0b1100,
        0,
    ];
    o.extend_from_slice(seq.raw);
    Some(o)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn splits_mixed_start_codes_and_trims_padding() {
        let d = [
            0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x68, 9, 0, 0, 0, 0, 1, 0x65, 0, 0, 3, 7,
        ];
        assert_eq!(
            nals(&d),
            [&[0x67, 1, 2][..], &[0x68, 9], &[0x65, 0, 0, 3, 7]]
        );
        assert!(nals(&[]).is_empty() && nals(&[0, 0, 1]).is_empty());
    }

    #[test]
    fn sample_drops_parameter_sets() {
        let d = [0, 0, 1, 0x67, 1, 2, 3, 0, 0, 1, 0x68, 9, 0, 0, 1, 0x65, 5];
        assert_eq!(to_sample(Codec::H264, &d), [0, 0, 0, 2, 0x65, 5]);
        assert!(decoder_config(Codec::H264, &d).is_some());
        assert!(decoder_config(Codec::H264, &[0, 0, 1, 0x65, 5]).is_none());
    }

    #[test]
    fn truncated_input_never_panics() {
        for n in 0..64 {
            let d: Vec<u8> = (0..n).map(|i| (i * 37 + 10) as u8).collect();
            for c in [Codec::H264, Codec::Hevc, Codec::Av1] {
                let _ = (to_sample(c, &d), decoder_config(c, &d));
            }
        }
    }
}
