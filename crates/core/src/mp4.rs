//! Escritor de MP4 "híbrido".
//!
//! Durante a gravação o arquivo é um MP4 fragmentado: se o gravador cair, tudo até o último fragmento
//! continua legível. Ao parar, acrescentamos um índice completo no fim e trocamos 16 bytes
//! reservados no começo por um cabeçalho `mdat` que engloba os fragmentos. O resultado é um MP4
//! comum, aceito por editores, sem copiar um byte de mídia.
//!
//! Os tempos entram em ticks de 100 ns. Quadros não são reordenados (o encoder roda sem B-frames).

use crate::{bitstream::Codec, AUDIO_RATE, TICKS};
use std::io::{self, Seek, SeekFrom, Write};

const VIDEO_SCALE: u32 = 90_000;
const MOVIE_SCALE: u32 = 1000;
const MARK: &[u8; 4] = b"Lume";

/// Este arquivo foi gravado pelo Lume? Só esses podem ser apagados pelo limite de espaço.
pub fn is_ours(mut r: impl io::Read) -> bool {
    let mut head = [0; 16];
    r.read_exact(&mut head).is_ok() && &head[4..8] == b"ftyp" && &head[12..16] == MARK
}

/// Amostras por quadro AAC-LC.
pub const AAC_FRAME: u32 = 1024;

#[derive(Clone, Debug)]
pub enum Track {
    Video {
        codec: Codec,
        width: u32,
        height: u32,
        fps: u32,
        config: Vec<u8>,
    },
    /// `asc` é o AudioSpecificConfig do AAC.
    Audio {
        name: String,
        asc: Vec<u8>,
        bitrate: u32,
    },
}

impl Track {
    fn scale(&self) -> u32 {
        match self {
            Track::Video { .. } => VIDEO_SCALE,
            Track::Audio { .. } => AUDIO_RATE,
        }
    }
    fn default_duration(&self) -> u32 {
        match self {
            Track::Video { fps, .. } => VIDEO_SCALE / (*fps).max(1),
            Track::Audio { .. } => AAC_FRAME,
        }
    }
}

struct Sample {
    dts: i64,
    dur: u32,
    size: u32,
    key: bool,
}

struct State {
    track: Track,
    /// Todas as amostras já fechadas (duração conhecida). `written` já foram ao disco.
    samples: Vec<Sample>,
    written: usize,
    last: Option<Sample>,
    /// Bytes do fragmento atual, incluindo os de `last`.
    buf: Vec<u8>,
    /// (posição no arquivo, quantidade de amostras).
    chunks: Vec<(u64, u32)>,
}

impl State {
    /// Bytes de `buf` que já têm duração conhecida.
    fn closed(&self) -> usize {
        self.buf.len() - self.last.as_ref().map_or(0, |s| s.size as usize)
    }
}

pub struct Mp4Writer<W: Write + Seek> {
    out: W,
    pos: u64,
    placeholder: u64,
    tracks: Vec<State>,
    fragments: u32,
    /// A última escrita falhou no meio: a próxima recomeça do fim do último fragmento bom.
    torn: bool,
}

impl<W: Write + Seek> Mp4Writer<W> {
    /// A faixa 0 precisa ser o vídeo.
    pub fn new(mut out: W, tracks: Vec<Track>) -> io::Result<Self> {
        let mut head = Vec::new();
        bx(&mut head, b"ftyp", |b| {
            // A "versão menor" é livre e os players a ignoram: serve para reconhecer os nossos arquivos.
            b.extend_from_slice(b"isom");
            b.extend_from_slice(MARK);
            b.extend_from_slice(b"isomiso6mp41")
        });
        let placeholder = head.len() as u64;
        // Vira o cabeçalho de 64 bits do `mdat` em `finish`.
        bx(&mut head, b"free", |b| b.extend_from_slice(&[0; 8]));
        let tracks: Vec<State> = tracks
            .into_iter()
            .map(|track| State {
                track,
                samples: vec![],
                written: 0,
                last: None,
                buf: vec![],
                chunks: vec![],
            })
            .collect();
        moov(&mut head, &tracks, true);
        out.write_all(&head)?;
        Ok(Self {
            out,
            pos: head.len() as u64,
            placeholder,
            tracks,
            fragments: 0,
            torn: false,
        })
    }

    /// Acrescenta uma amostra. Amostras que não avançam no tempo são descartadas (`false`).
    pub fn push(&mut self, track: usize, pts: i64, key: bool, data: &[u8]) -> io::Result<bool> {
        let t = &mut self.tracks[track];
        let scale = t.track.scale() as i64;
        let mut dts = (pts.max(0) * scale + TICKS / 2) / TICKS;
        if let Some(last) = &mut t.last {
            let mut dur = dts - last.dts;
            if matches!(t.track, Track::Audio { .. }) && (dur - AAC_FRAME as i64).abs() <= 2 {
                // Ruído de arredondamento: mantém a grade exata de 1024 amostras.
                dur = AAC_FRAME as i64;
                dts = last.dts + dur;
            }
            if dur <= 0 {
                return Ok(false);
            }
            last.dur = dur as u32;
            t.samples.extend(t.last.take());
        }
        // Cada fragmento começa em um quadro-chave de vídeo. Se o encoder ignorar o intervalo
        // pedido, grava assim mesmo: nem a RAM cresce, nem uma queda leva a gravação toda.
        let waiting = |t: &State| t.samples.get(t.written).map_or(0, |s| dts - s.dts);
        if track == 0 && (key || waiting(&self.tracks[0]) > 5 * VIDEO_SCALE as i64) {
            self.flush(false)?;
        }
        let t = &mut self.tracks[track];
        t.buf.extend_from_slice(data);
        t.last = Some(Sample {
            dts,
            dur: t.track.default_duration(),
            size: data.len() as u32,
            key,
        });
        Ok(true)
    }

    pub fn bytes(&self) -> u64 {
        self.pos + self.tracks.iter().map(|t| t.buf.len() as u64).sum::<u64>()
    }

    /// Grava o fragmento pendente. A última amostra fica para trás: sua duração ainda é desconhecida.
    fn flush(&mut self, all: bool) -> io::Result<()> {
        if all {
            for t in &mut self.tracks {
                if let Some(s) = t.last.take() {
                    t.samples.push(s);
                }
            }
        }
        if self.tracks.iter().all(|t| t.written == t.samples.len()) {
            return Ok(());
        }
        if self.torn {
            self.out.seek(SeekFrom::Start(self.pos))?;
        }
        self.torn = true;
        let mut moof = Vec::new();
        let mut offsets = Vec::new();
        let seq = self.fragments + 1;
        let tracks = &self.tracks;
        bx(&mut moof, b"moof", |b| {
            full(b, b"mfhd", 0, 0, |b| u32b(b, seq));
            for (i, t) in tracks.iter().enumerate() {
                let new = &t.samples[t.written..];
                let Some(first) = new.first() else { continue };
                bx(b, b"traf", |b| {
                    // default-base-is-moof
                    full(b, b"tfhd", 0, 0x02_0000, |b| u32b(b, i as u32 + 1));
                    full(b, b"tfdt", 1, 0, |b| u64b(b, first.dts as u64));
                    // data-offset, duração, tamanho e flags por amostra
                    full(b, b"trun", 0, 0x701, |b| {
                        u32b(b, new.len() as u32);
                        offsets.push((i, b.len()));
                        u32b(b, 0);
                        for s in new {
                            u32b(b, s.dur);
                            u32b(b, s.size);
                            u32b(b, if s.key { 0x0200_0000 } else { 0x0101_0000 });
                        }
                    });
                });
            }
        });
        let mut data_at = moof.len() as u64 + 8;
        let mut total = 8;
        let mut chunks = Vec::new();
        for (i, at) in offsets {
            moof[at..at + 4].copy_from_slice(&(data_at as u32).to_be_bytes());
            chunks.push((i, self.pos + data_at));
            let len = self.tracks[i].closed();
            data_at += len as u64;
            total += len;
        }
        u32b(&mut moof, total as u32);
        moof.extend_from_slice(b"mdat");
        self.out.write_all(&moof)?;
        for t in &self.tracks {
            // Sem amostra nova fechada, o buffer só contém `last` e nada é escrito.
            self.out.write_all(&t.buf[..t.closed()])?;
        }
        // Entrega o fragmento inteiro ao sistema: se só o gravador morrer, nada se perde.
        self.out.flush()?;
        // Só agora o fragmento existe. Se algo acima falhou, nada disto mudou.
        self.torn = false;
        self.fragments = seq;
        self.pos += moof.len() as u64 + total as u64 - 8;
        for (i, at) in chunks {
            let t = &mut self.tracks[i];
            t.chunks.push((at, (t.samples.len() - t.written) as u32));
            t.written = t.samples.len();
            let len = t.closed();
            t.buf.drain(..len);
        }
        Ok(())
    }

    /// Fecha o arquivo como MP4 comum e devolve o destino e a duração em ticks.
    pub fn finish(mut self) -> io::Result<(W, i64)> {
        self.flush(true)?;
        let mut tail = Vec::new();
        moov(&mut tail, &self.tracks, false);
        self.out.write_all(&tail)?;
        // Só depois do índice no arquivo os 16 bytes mudam: uma queda aqui no meio não perde nada.
        self.out.flush()?;
        self.out.seek(SeekFrom::Start(self.placeholder))?;
        let mut h = Vec::new();
        u32b(&mut h, 1);
        h.extend_from_slice(b"mdat");
        u64b(&mut h, self.pos - self.placeholder);
        self.out.write_all(&h)?;
        self.out.flush()?;
        let dur = self.tracks[0]
            .samples
            .last()
            .map_or(0, |s| (s.dts + s.dur as i64) * TICKS / VIDEO_SCALE as i64);
        Ok((self.out, dur))
    }
}

fn u16b(b: &mut Vec<u8>, v: u16) {
    b.extend_from_slice(&v.to_be_bytes());
}
fn u32b(b: &mut Vec<u8>, v: u32) {
    b.extend_from_slice(&v.to_be_bytes());
}
fn u64b(b: &mut Vec<u8>, v: u64) {
    b.extend_from_slice(&v.to_be_bytes());
}
fn bx(b: &mut Vec<u8>, kind: &[u8; 4], f: impl FnOnce(&mut Vec<u8>)) {
    let at = b.len();
    u32b(b, 0);
    b.extend_from_slice(kind);
    f(b);
    let len = (b.len() - at) as u32;
    b[at..at + 4].copy_from_slice(&len.to_be_bytes());
}
fn full(b: &mut Vec<u8>, kind: &[u8; 4], version: u8, flags: u32, f: impl FnOnce(&mut Vec<u8>)) {
    bx(b, kind, |b| {
        u32b(b, (version as u32) << 24 | flags);
        f(b)
    });
}
const MATRIX: [u32; 9] = [0x1_0000, 0, 0, 0, 0x1_0000, 0, 0, 0, 0x4000_0000];

fn moov(b: &mut Vec<u8>, tracks: &[State], init: bool) {
    let start = |t: &State| t.samples.first().map_or(0, |s| s.dts) as u64;
    let end = |t: &State| t.samples.last().map_or(0, |s| s.dts + s.dur as i64) as u64;
    let movie = |t: &State, v: u64| v * MOVIE_SCALE as u64 / t.track.scale() as u64;
    let total = tracks.iter().map(|t| movie(t, end(t))).max().unwrap_or(0);
    bx(b, b"moov", |b| {
        full(b, b"mvhd", 1, 0, |b| {
            u64b(b, 0);
            u64b(b, 0);
            u32b(b, MOVIE_SCALE);
            u64b(b, total);
            u32b(b, 0x1_0000);
            u16b(b, 0x100);
            b.extend_from_slice(&[0; 10]);
            MATRIX.iter().for_each(|v| u32b(b, *v));
            b.extend_from_slice(&[0; 24]);
            u32b(b, tracks.len() as u32 + 1);
        });
        for (i, t) in tracks.iter().enumerate() {
            let audio = matches!(t.track, Track::Audio { .. });
            bx(b, b"trak", |b| {
                // Só o vídeo e a primeira faixa de áudio (a mixagem) tocam por padrão.
                let flags = if i <= 1 { 3 } else { 2 };
                full(b, b"tkhd", 1, flags, |b| {
                    u64b(b, 0);
                    u64b(b, 0);
                    u32b(b, i as u32 + 1);
                    u32b(b, 0);
                    u64b(b, movie(t, end(t)));
                    b.extend_from_slice(&[0; 8]);
                    u16b(b, 0);
                    u16b(b, audio as u16);
                    u16b(b, if audio { 0x100 } else { 0 });
                    u16b(b, 0);
                    MATRIX.iter().for_each(|v| u32b(b, *v));
                    let (w, h) = match t.track {
                        Track::Video { width, height, .. } => (width, height),
                        _ => (0, 0),
                    };
                    u32b(b, w << 16);
                    u32b(b, h << 16);
                });
                if !init && start(t) > 0 {
                    // Faixa que começa depois do vídeo: espaço vazio, depois a mídia inteira.
                    bx(b, b"edts", |b| {
                        full(b, b"elst", 1, 0, |b| {
                            u32b(b, 2);
                            u64b(b, movie(t, start(t)));
                            u64b(b, u64::MAX);
                            u32b(b, 0x1_0000);
                            u64b(b, movie(t, end(t) - start(t)));
                            u64b(b, 0);
                            u32b(b, 0x1_0000);
                        })
                    });
                }
                bx(b, b"mdia", |b| {
                    full(b, b"mdhd", 1, 0, |b| {
                        u64b(b, 0);
                        u64b(b, 0);
                        u32b(b, t.track.scale());
                        u64b(b, end(t) - start(t));
                        u16b(b, 0x55c4); // "und"
                        u16b(b, 0);
                    });
                    full(b, b"hdlr", 0, 0, |b| {
                        u32b(b, 0);
                        b.extend_from_slice(if audio { b"soun" } else { b"vide" });
                        b.extend_from_slice(&[0; 12]);
                        b.extend_from_slice(match &t.track {
                            Track::Audio { name, .. } => name.as_bytes(),
                            _ => b"Video",
                        });
                        b.push(0);
                    });
                    bx(b, b"minf", |b| {
                        if audio {
                            full(b, b"smhd", 0, 0, |b| u32b(b, 0));
                        } else {
                            full(b, b"vmhd", 0, 1, |b| b.extend_from_slice(&[0; 8]));
                        }
                        bx(b, b"dinf", |b| {
                            full(b, b"dref", 0, 0, |b| {
                                u32b(b, 1);
                                full(b, b"url ", 0, 1, |_| {});
                            })
                        });
                        bx(b, b"stbl", |b| stbl(b, t, init));
                    });
                });
                if let Track::Audio { name, .. } = &t.track {
                    bx(b, b"udta", |b| {
                        bx(b, b"name", |b| b.extend_from_slice(name.as_bytes()))
                    });
                }
            });
        }
        if init {
            bx(b, b"mvex", |b| {
                for i in 0..tracks.len() {
                    full(b, b"trex", 0, 0, |b| {
                        u32b(b, i as u32 + 1);
                        u32b(b, 1);
                        b.extend_from_slice(&[0; 12]);
                    });
                }
            });
        }
    });
}

fn stbl(b: &mut Vec<u8>, t: &State, init: bool) {
    full(b, b"stsd", 0, 0, |b| {
        u32b(b, 1);
        entry(b, &t.track);
    });
    let (samples, chunks): (&[Sample], &[(u64, u32)]) = if init {
        (&[], &[])
    } else {
        (&t.samples, &t.chunks)
    };
    full(b, b"stts", 0, 0, |b| runs(b, samples.iter().map(|s| s.dur)));
    if matches!(t.track, Track::Video { .. }) && !init {
        full(b, b"stss", 0, 0, |b| {
            let keys: Vec<u32> = (1..)
                .zip(samples)
                .filter(|(_, s)| s.key)
                .map(|(i, _)| i)
                .collect();
            u32b(b, keys.len() as u32);
            keys.iter().for_each(|k| u32b(b, *k));
        });
    }
    full(b, b"stsc", 0, 0, |b| {
        let mut rows: Vec<(u32, u32)> = Vec::new();
        for (i, (_, n)) in (1..).zip(chunks) {
            if rows.last().map(|r| r.1) != Some(*n) {
                rows.push((i, *n));
            }
        }
        u32b(b, rows.len() as u32);
        for (first, n) in rows {
            u32b(b, first);
            u32b(b, n);
            u32b(b, 1);
        }
    });
    full(b, b"stsz", 0, 0, |b| {
        u32b(b, 0);
        u32b(b, samples.len() as u32);
        samples.iter().for_each(|s| u32b(b, s.size));
    });
    full(b, b"co64", 0, 0, |b| {
        u32b(b, chunks.len() as u32);
        chunks.iter().for_each(|c| u64b(b, c.0));
    });
}

fn runs(b: &mut Vec<u8>, values: impl Iterator<Item = u32>) {
    let mut rows: Vec<(u32, u32)> = Vec::new();
    for v in values {
        match rows.last_mut() {
            Some(r) if r.1 == v => r.0 += 1,
            _ => rows.push((1, v)),
        }
    }
    u32b(b, rows.len() as u32);
    for (n, v) in rows {
        u32b(b, n);
        u32b(b, v);
    }
}

fn entry(b: &mut Vec<u8>, track: &Track) {
    match track {
        Track::Video {
            codec,
            width,
            height,
            config,
            ..
        } => {
            let (kind, cfg) = match codec {
                Codec::H264 => (b"avc1", b"avcC"),
                Codec::Hevc => (b"hvc1", b"hvcC"),
                Codec::Av1 => (b"av01", b"av1C"),
            };
            bx(b, kind, |b| {
                b.extend_from_slice(&[0, 0, 0, 0, 0, 0, 0, 1]);
                b.extend_from_slice(&[0; 16]);
                u16b(b, *width as u16);
                u16b(b, *height as u16);
                u32b(b, 0x48_0000);
                u32b(b, 0x48_0000);
                u32b(b, 0);
                u16b(b, 1);
                b.extend_from_slice(&[0; 32]);
                u16b(b, 24);
                u16b(b, 0xffff);
                bx(b, cfg, |b| b.extend_from_slice(config));
                bx(b, b"colr", |b| {
                    // BT.709, faixa limitada: o que o conversor de cor da GPU produz.
                    b.extend_from_slice(b"nclx");
                    [1u16, 1, 1].iter().for_each(|v| u16b(b, *v));
                    b.push(0);
                });
            });
        }
        Track::Audio { asc, bitrate, .. } => bx(b, b"mp4a", |b| {
            b.extend_from_slice(&[0, 0, 0, 0, 0, 0, 0, 1]);
            b.extend_from_slice(&[0; 8]);
            u16b(b, 2);
            u16b(b, 16);
            u32b(b, 0);
            u32b(b, AUDIO_RATE << 16);
            full(b, b"esds", 0, 0, |b| {
                let n = asc.len() as u8;
                b.extend_from_slice(&[3, 23 + n, 0, 0, 0, 4, 15 + n, 0x40, 0x15, 0, 0, 0]);
                u32b(b, *bitrate);
                u32b(b, *bitrate);
                b.extend_from_slice(&[5, n]);
                b.extend_from_slice(asc);
                b.extend_from_slice(&[6, 1, 2]);
            });
        }),
    }
}
