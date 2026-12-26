//! Núcleo portátil do Lume: tudo que não toca no sistema operacional.
//! Compila e é testado em Linux; o gravador Windows (`lume-rec`) só liga as pontas.

pub mod bitstream;
pub mod config;
pub mod gate;
pub mod mp4;
pub mod proto;
pub mod recording;
pub mod replay;
pub mod timeline;

/// Unidade de tempo do projeto inteiro: 100 ns (a mesma do Media Foundation e do QPC convertido).
pub const TICKS: i64 = 10_000_000;

/// Taxa de áudio única. Tudo é capturado, mixado e codificado em 48 kHz estéreo.
pub const AUDIO_RATE: u32 = 48_000;

/// Um pacote já codificado, pronto para ir ao buffer de replay ou ao arquivo.
#[derive(Clone, Debug)]
pub struct Packet {
    /// Índice da faixa: 0 é o vídeo, 1.. são as faixas de áudio.
    pub track: usize,
    pub pts: i64,
    pub key: bool,
    pub data: std::sync::Arc<[u8]>,
}
