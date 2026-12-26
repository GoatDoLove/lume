//! Configuração do usuário. Um único JSON, compartilhado pelo app e pelo gravador.

use crate::bitstream::Codec;
use serde::{Deserialize, Serialize};

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum Quality {
    Small,
    #[default]
    Balanced,
    High,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum Desktop {
    Off,
    /// Tudo que o PC toca.
    #[default]
    System,
    /// Só o processo do jogo (e filhos). Cai para `System` se o Windows não oferecer.
    Game,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum Backend {
    /// Tela cheia: Desktop Duplication. Janela: Windows Graphics Capture.
    #[default]
    Auto,
    Wgc,
    Dda,
}

/// Como o encoder distribui os bits.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum Rate {
    /// Média com teto: cena parada gasta pouco.
    #[default]
    Vbr,
    /// Taxa fixa.
    Cbr,
    /// Qualidade fixa: o tamanho depende da cena.
    Quality,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum Effort {
    /// Mínimo na CPU, meio-termo na placa.
    #[default]
    Auto,
    Fast,
    Balanced,
    Best,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum Profile {
    #[default]
    High,
    Main,
    Baseline,
}

/// O que fazer quando o jogo não entregou um quadro novo a tempo.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum Timing {
    /// Constante na placa, variável na CPU: lá um quadro repetido custa tanto quanto um novo.
    #[default]
    Auto,
    Constant,
    Variable,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum Priority {
    #[default]
    Auto,
    Low,
    Normal,
    High,
}

/// O que gravar. `Foreground` resolve para a janela em primeiro plano no momento do comando.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum Target {
    #[default]
    Foreground,
    Monitor(usize),
    Window(isize),
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct Config {
    /// "auto", "pt" ou "en".
    pub lang: String,
    pub advanced: bool,
    /// Vazio = Vídeos\Lume.
    pub folder: String,
    pub target: Target,
    pub backend: Backend,
    /// `None` = escolha automática.
    pub codec: Option<Codec>,
    /// Usa o encoder por CPU mesmo havendo um na placa de vídeo.
    pub software: bool,
    /// Altura do vídeo; 0 = igual à tela.
    pub height: u32,
    pub fps: u32,
    pub quality: Quality,
    /// 0 = calculado a partir da qualidade.
    pub bitrate_kbps: u32,
    pub rate: Rate,
    /// 1 a 100, só com `Rate::Quality`.
    pub quality_level: u32,
    pub effort: Effort,
    /// Perfil do H.264.
    pub profile: Profile,
    /// Segundos entre quadros-chave.
    pub keyframe_secs: u32,
    pub timing: Timing,
    pub priority: Priority,
    pub cursor: bool,
    pub desktop: Desktop,
    pub desktop_volume: f32,
    pub mic: bool,
    /// Id do dispositivo; vazio = padrão do Windows.
    pub mic_device: String,
    pub mic_volume: f32,
    /// Abaixo deste volume (dB) o microfone é silenciado; 0 = desligado.
    pub mic_gate: i32,
    /// Bitrate de cada faixa de áudio, em kbps.
    pub audio_kbps: u32,
    /// Além da mixagem, grava jogo e microfone em faixas próprias.
    pub separate_tracks: bool,
    /// 0 = replay desligado.
    pub replay_secs: u32,
    /// Duração lembrada enquanto o replay está desligado.
    pub replay_last: u32,
    /// Teto de RAM do replay.
    pub replay_mb: u32,
    /// Para de gravar (salvando o arquivo) quando o disco chega aqui.
    pub min_free_gb: u32,
    /// Modelo do nome: {game} {date} {time} {size} {fps}.
    pub name_template: String,
    /// Uma subpasta para cada jogo.
    pub game_folders: bool,
    /// Divide a gravação em arquivos deste tamanho, em segundos; 0 = um só.
    pub split_secs: u32,
    /// Teto para as gravações do Lume; as mais antigas são apagadas. 0 = sem teto.
    pub max_gb: u32,
    /// Segundos de contagem antes de gravar.
    pub countdown: u32,
    /// Cor de destaque da interface.
    pub accent: u32,
    /// Começa sozinho quando um jogo em tela cheia abre.
    pub auto_record: bool,
    pub sounds: bool,
    pub autostart: bool,
    pub hotkey_record: String,
    pub hotkey_pause: String,
    pub hotkey_replay: String,
    /// Liga e desliga o microfone durante a gravação. Vazio = sem atalho.
    pub hotkey_mic: String,
}

impl Default for Config {
    fn default() -> Self {
        Self {
            lang: "auto".into(),
            advanced: false,
            folder: String::new(),
            target: Target::default(),
            backend: Backend::default(),
            codec: None,
            software: false,
            height: 0,
            fps: 60,
            quality: Quality::default(),
            bitrate_kbps: 0,
            rate: Rate::default(),
            quality_level: 70,
            effort: Effort::default(),
            profile: Profile::default(),
            keyframe_secs: 2,
            timing: Timing::default(),
            priority: Priority::default(),
            cursor: false,
            desktop: Desktop::default(),
            desktop_volume: 1.0,
            mic: false,
            mic_device: String::new(),
            mic_volume: 1.0,
            mic_gate: 0,
            audio_kbps: 192,
            separate_tracks: true,
            replay_secs: 0,
            replay_last: 30,
            replay_mb: 512,
            min_free_gb: 2,
            name_template: "{game} {date} {time}".into(),
            game_folders: false,
            split_secs: 0,
            max_gb: 0,
            countdown: 0,
            accent: 0,
            auto_record: false,
            sounds: true,
            autostart: false,
            hotkey_record: "Alt+F9".into(),
            hotkey_pause: "Alt+F8".into(),
            hotkey_replay: "Alt+F10".into(),
            hotkey_mic: String::new(),
        }
    }
}

impl Config {
    /// Conserta valores fora da faixa vindos de um arquivo editado à mão.
    pub fn sanitized(mut self) -> Self {
        self.fps = self.fps.clamp(10, 240);
        if self.height != 0 {
            self.height = self.height.clamp(240, 4320);
        }
        if self.bitrate_kbps != 0 {
            self.bitrate_kbps = self.bitrate_kbps.clamp(500, 300_000);
        }
        let vol = |v: f32| {
            if v.is_finite() {
                v.clamp(0.0, 2.0)
            } else {
                1.0
            }
        };
        self.quality_level = self.quality_level.clamp(1, 100);
        self.keyframe_secs = self.keyframe_secs.clamp(1, 10);
        self.mic_gate = self.mic_gate.clamp(-80, 0);
        // As únicas taxas que o encoder AAC do Windows aceita.
        self.audio_kbps = *[96, 128, 160, 192].iter().min_by_key(|v| self.audio_kbps.abs_diff(**v)).unwrap();
        self.split_secs = self.split_secs.min(24 * 3600);
        self.countdown = self.countdown.min(30);
        if self.name_template.trim().is_empty() {
            self.name_template = Self::default().name_template;
        }
        self.desktop_volume = vol(self.desktop_volume);
        self.mic_volume = vol(self.mic_volume);
        self.replay_secs = self.replay_secs.min(1200);
        self.replay_mb = self.replay_mb.clamp(64, 4096);
        self
    }

    /// Tamanho de saída: par, sem ampliar, mantendo a proporção.
    pub fn output_size(&self, w: u32, h: u32) -> (u32, u32) {
        let (w, h) = (w.max(2), h.max(2));
        let out_h = if self.height == 0 {
            h
        } else {
            self.height.min(h)
        };
        let out_w = (w as u64 * out_h as u64 + h as u64 / 2) / h as u64;
        ((out_w as u32).max(2) & !1, out_h & !1)
    }

    /// Nome do arquivo, sem extensão, a partir do modelo do usuário.
    pub fn file_name(&self, game: &str, stamp: (&str, &str), (w, h): (u32, u32)) -> String {
        let raw = self
            .name_template
            .replace("{game}", game)
            .replace("{date}", stamp.0)
            .replace("{time}", stamp.1)
            .replace("{size}", &format!("{w}x{h}"))
            .replace("{fps}", &self.fps.to_string());
        safe_name(&raw, 120).unwrap_or_else(|| stamp.0.to_string() + " " + stamp.1)
    }

    /// Bitrate médio alvo, em bits por segundo.
    ///
    /// Âncora: H.264 1080p60. Dobrar pixels ou quadros não dobra a informação, daí os expoentes.
    pub fn bitrate(&self, codec: Codec, w: u32, h: u32) -> u32 {
        if self.bitrate_kbps != 0 {
            return self.bitrate_kbps * 1000;
        }
        let base = match self.quality {
            Quality::Small => 6e6,
            Quality::Balanced => 10e6,
            Quality::High => 24e6,
        };
        let codec = match codec {
            Codec::H264 => 1.0,
            Codec::Hevc => 0.7,
            Codec::Av1 => 0.6,
        };
        let pixels = (w as f64 * h as f64) / (1920.0 * 1080.0);
        let rate = base * codec * pixels.powf(0.8) * (self.fps as f64 / 60.0).powf(0.6);
        (rate as u32).max(500_000)
    }
}

/// Texto que o Windows aceita como nome de arquivo ou pasta.
pub fn safe_name(s: &str, max: usize) -> Option<String> {
    let clean: String = s.chars().map(|c| if c.is_control() || "<>:\"/\\|?*".contains(c) { ' ' } else { c }).collect();
    let short: String = clean.split_whitespace().collect::<Vec<_>>().join(" ").chars().take(max).collect();
    let name = short.trim_matches([' ', '.']).to_string();
    // CON, NUL, COM1...: nomes de dispositivo desde o DOS.
    let stem = name.split('.').next().unwrap_or("").to_uppercase();
    let device = matches!(stem.as_str(), "CON" | "PRN" | "AUX" | "NUL") || (stem.len() == 4 && (stem.starts_with("COM") || stem.starts_with("LPT")) && stem.ends_with(|c: char| c.is_ascii_digit()));
    match (name.is_empty(), device) {
        (true, _) => None,
        (_, true) => Some(format!("{name}_")),
        _ => Some(name),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn output_size_never_upscales_and_stays_even() {
        let mut c = Config {
            height: 1080,
            ..Default::default()
        };
        assert_eq!(c.output_size(3840, 2160), (1920, 1080));
        assert_eq!(c.output_size(2560, 1080), (2560, 1080));
        assert_eq!(c.output_size(1280, 720), (1280, 720));
        c.height = 0;
        assert_eq!(c.output_size(1367, 769), (1366, 768));
        assert_eq!(c.output_size(1, 0), (2, 2));
    }

    #[test]
    fn bitrate_grows_sublinearly() {
        let c = Config::default();
        let hd = c.bitrate(Codec::H264, 1920, 1080);
        let uhd = c.bitrate(Codec::H264, 3840, 2160);
        assert_eq!(hd, 10_000_000);
        assert!(uhd > hd * 2 && uhd < hd * 4);
        assert!(c.bitrate(Codec::Hevc, 1920, 1080) < hd);
    }

    #[test]
    fn file_names_are_always_valid() {
        let mut c = Config { name_template: "{date}/{game}: {size} {fps}".into(), ..Default::default() };
        assert_eq!(c.file_name("Half-Life 2: \"Ep\"", ("2026-12-22", "10-00-00"), (1920, 1080)), "2026-12-22 Half-Life 2 Ep 1920x1080 60");
        c.name_template = "{game}".into();
        assert_eq!(c.file_name("???", ("d", "t"), (2, 2)), "d t");
        assert_eq!(c.file_name("con", ("d", "t"), (2, 2)), "con_");
        assert_eq!(c.file_name("Jogo...", ("d", "t"), (2, 2)), "Jogo");
    }

    #[test]
    fn old_or_broken_files_still_load() {
        let c: Config =
            serde_json::from_str(r#"{"fps":100000,"unknown":1,"mic_volume":9}"#).unwrap();
        let c = c.sanitized();
        assert_eq!(
            (c.fps, c.mic_volume, c.quality),
            (240, 2.0, Quality::Balanced)
        );
        let j = serde_json::to_string(&Config {
            target: Target::Window(42),
            ..c
        })
        .unwrap();
        assert_eq!(
            serde_json::from_str::<Config>(&j).unwrap().target,
            Target::Window(42)
        );
    }
}
