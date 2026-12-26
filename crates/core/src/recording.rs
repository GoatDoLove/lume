//! Um arquivo em gravação: escolhe onde começar, corta pausas e mantém as faixas alinhadas.

use crate::{
    mp4::{Mp4Writer, Track, AAC_FRAME},
    timeline::to_ticks,
    Packet, TICKS,
};
use std::io::{self, Seek, Write};

/// Trecho contínuo da sessão que entra no arquivo.
struct Segment {
    from: i64,
    to: i64,
    /// Subtraído do tempo da sessão para obter o tempo no arquivo.
    offset: i64,
}

pub struct Recording<W: Write + Seek> {
    writer: Mp4Writer<W>,
    segments: Vec<Segment>,
    frame: i64,
    video_end: i64,
    audio_end: Vec<i64>,
    paused: bool,
    waiting_key: bool,
}

impl<W: Write + Seek> Recording<W> {
    pub fn new(out: W, tracks: Vec<Track>, fps: u32) -> io::Result<Self> {
        Ok(Self {
            audio_end: vec![i64::MIN; tracks.len()],
            writer: Mp4Writer::new(out, tracks)?,
            segments: vec![],
            frame: TICKS / fps.max(1) as i64,
            video_end: 0,
            paused: false,
            waiting_key: true,
        })
    }

    pub fn push(&mut self, p: &Packet) -> io::Result<()> {
        if p.track == 0 {
            if self.paused || (self.waiting_key && !p.key) {
                return Ok(());
            }
            if self.waiting_key {
                self.waiting_key = false;
                let at = self.duration();
                self.segments.push(Segment {
                    from: p.pts,
                    to: i64::MAX,
                    offset: p.pts - at,
                });
            }
            self.video_end = p.pts + self.frame;
        } else {
            self.audio_end[p.track] = p.pts + to_ticks(AAC_FRAME as i64);
        }
        // O áudio chega depois do vídeo; procura o trecho a que ele pertence, não o atual.
        if let Some(s) = self
            .segments
            .iter()
            .rev()
            .find(|s| (s.from..s.to).contains(&p.pts))
        {
            self.writer
                .push(p.track, p.pts - s.offset, p.key, &p.data)?;
        }
        Ok(())
    }

    /// Fecha o trecho atual. O áudio que ainda está a caminho dele continua sendo aceito.
    pub fn pause(&mut self) {
        if !self.paused {
            self.paused = true;
            if let Some(s) = self.segments.last_mut().filter(|s| s.to == i64::MAX) {
                s.to = self.video_end;
            }
        }
    }

    /// Termina exatamente em `at`, onde a próxima parte começa. No ritmo variável o último quadro
    /// dura mais que um tique, e o áudio desse resto se perderia entre os dois arquivos.
    pub fn cut(&mut self, at: i64) {
        self.video_end = self.video_end.max(at);
        self.pause();
    }

    /// Volta a gravar no próximo quadro-chave (quem chama deve pedir um ao encoder).
    pub fn resume(&mut self) {
        if self.paused {
            self.paused = false;
            self.waiting_key = true;
        }
    }

    pub fn paused(&self) -> bool {
        self.paused
    }

    /// Verdadeiro quando todas as faixas de áudio já chegaram ao fim do último trecho.
    pub fn audio_caught_up(&self) -> bool {
        self.audio_end.iter().skip(1).all(|e| *e >= self.video_end)
    }

    pub fn started(&self) -> bool {
        !self.segments.is_empty()
    }

    pub fn duration(&self) -> i64 {
        self.segments
            .last()
            .map_or(0, |s| self.video_end.min(s.to) - s.offset)
    }

    pub fn bytes(&self) -> u64 {
        self.writer.bytes()
    }

    pub fn finish(self) -> io::Result<(W, i64)> {
        self.writer.finish()
    }
}
