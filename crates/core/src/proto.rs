//! Conversa entre o app e o gravador: uma linha JSON por mensagem, em stdin/stdout.
//! Se o app sumir, o stdin fecha e o gravador salva o arquivo antes de sair.

use crate::{bitstream::Codec, config::Config};
use serde::{Deserialize, Serialize};

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(tag = "cmd", rename_all = "snake_case")]
pub enum Command {
    /// Sempre a primeira linha.
    Open {
        config: Box<Config>,
    },
    Record,
    Stop,
    Pause,
    Resume,
    SaveReplay,
    /// Cala ou devolve o microfone sem interromper nada.
    MuteMic {
        on: bool,
    },
    Quit,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(tag = "event", rename_all = "snake_case")]
pub enum Event {
    /// Captura e encoder prontos.
    Ready {
        target: String,
        backend: String,
        encoder: String,
        codec: Codec,
        hardware: bool,
        width: u32,
        height: u32,
        fps: u32,
        bitrate: u32,
        desktop_audio: bool,
        mic: bool,
    },
    Recording {
        path: String,
    },
    Paused,
    Resumed,
    /// Uma vez por segundo.
    Stats(Stats),
    Saved {
        path: String,
        secs: f64,
        bytes: u64,
        replay: bool,
        health: Health,
        /// Só uma parte: a gravação continua em outro arquivo.
        #[serde(default)]
        part: bool,
    },
    /// O gravador continua, mas algo degradou. `code` é traduzido pela interface.
    Warning {
        code: String,
        detail: String,
    },
    /// O gravador vai encerrar.
    Fatal {
        code: String,
        detail: String,
    },
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct Stats {
    pub recording_secs: f64,
    pub recording_bytes: u64,
    pub replay_secs: f64,
    pub replay_bytes: u64,
    /// Quadros novos capturados no último segundo.
    pub capture_fps: u32,
    /// Picos de 0 a 1.
    pub desktop_peak: f32,
    pub mic_peak: f32,
    /// Uso do próprio gravador: CPU em % do PC inteiro e memória em MB.
    #[serde(default)]
    pub cpu: f32,
    #[serde(default)]
    pub memory_mb: f32,
    /// Bits por segundo que saíram do encoder no último segundo.
    #[serde(default)]
    pub bitrate: u64,
    #[serde(default)]
    pub mic_muted: bool,
    pub health: Health,
}

/// Relatório honesto da sessão: o que foi perdido e por quê.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct Health {
    pub frames: u64,
    /// Repetidos porque a tela não mudou (normal).
    pub repeated: u64,
    /// Perdidos porque o encoder não acompanhou (problema).
    pub dropped: u64,
    /// Maior atraso de captura até o quadro codificado, em ms.
    pub max_latency_ms: f32,
    pub audio_drift_ms: f32,
    pub audio_gaps: u32,
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct Probe {
    pub monitors: Vec<Item>,
    pub windows: Vec<Item>,
    pub mics: Vec<Item>,
    pub encoders: Vec<Encoder>,
}

/// Resultado do teste do PC: quanto cada formato custa aqui.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct Trial {
    pub height: u32,
    pub fps: u32,
    pub encoder: String,
    pub hardware: bool,
    /// Quadros por segundo que o PC consegue codificar, sem nenhum jogo aberto.
    pub reach: f32,
    /// CPU que a gravação usaria, em % do PC inteiro.
    pub cpu: f32,
}

impl Trial {
    /// Há folga para o jogo? Na CPU, exige metade do ritmo de sobra e no máximo um terço do PC.
    pub fn comfortable(&self) -> bool {
        self.reach >= self.fps as f32 * if self.hardware { 1.3 } else { 1.5 } && self.cpu <= 34.0
    }
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct Item {
    pub id: String,
    pub name: String,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Encoder {
    pub name: String,
    pub codec: Codec,
    pub hardware: bool,
}
