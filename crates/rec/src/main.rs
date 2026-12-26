//! Gravador do Lume. Processo separado de propósito: se a interface travar, a gravação segue;
//! quando ele sai, toda a memória de vídeo volta para o jogo.
//!
//! * `lume-rec probe`: lista monitores, janelas, microfones e encoders em JSON.
//! * `lume-rec run`: lê comandos JSON do stdin e escreve eventos JSON no stdout.
#![cfg_attr(not(windows), allow(unused))]

#[cfg(windows)]
mod audio;
#[cfg(windows)]
mod capture;
#[cfg(windows)]
mod encoder;
#[cfg(windows)]
mod engine;
#[cfg(windows)]
mod gpu;
#[cfg(windows)]
mod trial;
#[cfg(windows)]
use lume_rec::sys;

#[cfg(not(windows))]
fn main() {
    eprintln!("lume-rec só funciona no Windows");
    std::process::exit(1);
}

#[cfg(windows)]
pub fn com_init() {
    use windows::Win32::System::Com::{CoInitializeEx, COINIT_MULTITHREADED};
    let _ = unsafe { CoInitializeEx(None, COINIT_MULTITHREADED) };
}

#[cfg(windows)]
fn main() {
    use lume_core::proto::{Command, Event};
    use std::io::BufRead;
    use windows::Win32::{
        Media::MediaFoundation::{MFStartup, MFSTARTUP_LITE, MF_VERSION},
        UI::HiDpi::{SetProcessDpiAwarenessContext, DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2},
    };
    com_init();
    unsafe {
        // Sem isto as coordenadas das janelas viriam escaladas em telas com zoom.
        let _ = SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    }
    let fatal = |code: &str, detail: String| -> ! {
        engine::emit(&Event::Fatal {
            code: code.into(),
            detail,
        });
        std::process::exit(1)
    };
    if let Err(e) = unsafe { MFStartup(MF_VERSION, MFSTARTUP_LITE) } {
        // Windows N sem o pacote de mídia.
        fatal("media_foundation", e.to_string());
    }
    match std::env::args().nth(1).as_deref() {
        Some("probe") => println!("{}", serde_json::to_string(&probe()).unwrap()),
        Some("trial") => {
            if let Err(e) = trial::run() {
                fatal("engine", format!("{e:#}"));
            }
        }
        Some("run") => {
            let app = std::env::args().nth(2).and_then(|p| p.parse().ok()).unwrap_or(std::process::id());
            let mut lines = std::io::stdin().lock().lines();
            let first = lines.next().and_then(|l| l.ok()).unwrap_or_default();
            let config = match serde_json::from_str(&first) {
                Ok(Command::Open { config }) => config.sanitized(),
                _ => fatal("protocol", format!("esperava 'open', veio: {first}")),
            };
            drop(lines);
            let (tx, rx) = std::sync::mpsc::channel();
            std::thread::spawn(move || {
                for line in std::io::stdin().lock().lines().map_while(Result::ok) {
                    match serde_json::from_str(&line) {
                        Ok(c) => {
                            if tx.send(c).is_err() {
                                return;
                            }
                        }
                        Err(e) => engine::warn("protocol", format!("{e}: {line}")),
                    }
                }
                // stdin fechou: `tx` cai aqui e o motor salva e encerra.
            });
            if let Err(e) = engine::run(config, rx, app) {
                // Alguns erros já são códigos que a interface traduz.
                let text = format!("{e:#}");
                match text.as_str() {
                    "window_closed" | "no_frames" | "suspended" | "gpu_lost" => fatal(&text, String::new()),
                    _ => fatal("engine", text),
                }
            }
        }
        _ => {
            eprintln!("uso: lume-rec probe | trial | run");
            std::process::exit(2);
        }
    }
}

#[cfg(windows)]
fn probe() -> lume_core::proto::Probe {
    use lume_core::proto::{Item, Probe};
    let monitors = sys::monitors();
    let encoders = monitors
        .first()
        .and_then(|m| gpu::Gpu::for_monitor(m.handle).ok())
        .map(|g| encoder::list(&g))
        .unwrap_or_default();
    Probe {
        monitors: monitors
            .iter()
            .enumerate()
            .map(|(i, m)| Item {
                id: i.to_string(),
                name: format!(
                    "{} ({}×{})",
                    i + 1,
                    sys::width(&m.rect),
                    sys::height(&m.rect)
                ),
            })
            .collect(),
        windows: sys::window_items(),
        mics: audio::mics().unwrap_or_default(),
        encoders,
    }
}
