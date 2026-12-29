//! Lume: janela, bandeja e atalhos. Quem grava é o processo `lume-rec`.
//!
//! A janela só existe enquanto está aberta. Fechá-la destrói a interface e devolve a memória;
//! ficam o ícone na bandeja e os atalhos.
#![cfg_attr(windows, windows_subsystem = "windows")]

mod control;
mod keys;
mod os;
#[cfg(test)]
mod shots;
mod store;
mod view;

slint::include_modules!();

use lume_core::{config::*, proto::*};
use control::{Controller, Effect};
use slint::{ComponentHandle, Timer, TimerMode};
use std::{
    cell::RefCell,
    io::{BufRead, BufReader, Write},
    path::PathBuf,
    process::{Child, ChildStdin, Stdio},
    time::Duration,
};

pub struct Model {
    ctl: Controller,
    probe: Probe,
    clips: Vec<store::ClipFile>,
    config_path: PathBuf,
    window: Option<MainWindow>,
    tray: Tray,
    hotkeys: os::Hotkeys,
    recorder: Option<(Child, ChildStdin)>,
    /// Aviso atual: código, detalhe, é problema.
    notice: (String, String, bool),
    /// Roda uma vez por segundo, só enquanto há o que acompanhar.
    tick: Timer,
    profiles: Vec<String>,
    profile: Option<String>,
    trials: Vec<Trial>,
    testing: bool,
    /// Edições ainda não gravadas em disco.
    unsaved: bool,
}

thread_local!(static MODEL: RefCell<Option<Model>> = const { RefCell::new(None) });

/// Única porta para o estado, sempre na thread da interface.
fn with(f: impl FnOnce(&mut Model)) {
    MODEL.with(|m| {
        if let Ok(mut m) = m.try_borrow_mut() {
            if let Some(m) = m.as_mut() {
                f(m);
            }
        }
    });
}
/// Mesma porta, a partir de qualquer thread.
fn post(f: impl FnOnce(&mut Model) + Send + 'static) {
    let _ = slint::invoke_from_event_loop(move || with(f));
}

impl Model {
    fn run(&mut self, effects: Vec<Effect>) {
        for e in effects {
            match e {
                Effect::Spawn(id, cfg) => self.spawn(id, *cfg),
                Effect::Send(c) => self.send(&c),
                Effect::Notice { code, detail, bad } => self.notice = (code, detail, bad),
                Effect::Cue(c) => {
                    if self.ctl.cfg.sounds {
                        os::cue(c)
                    }
                }
                Effect::Library => {
                    self.enforce_limit();
                    self.rescan();
                }
                Effect::Config => {
                    self.unsaved = true;
                    self.show_lists();
                }
            }
        }
        self.show_state();
        self.wake();
    }

    pub fn save_replay(&mut self) {
        let fx = self.ctl.save_replay();
        self.run(fx);
    }

    pub fn toggle_record(&mut self) {
        self.ctl.front = os::front_window();
        let fx = self.ctl.toggle_record();
        self.run(fx);
    }

    fn wake(&self) {
        if !self.tick.running() && (self.ctl.busy() || self.unsaved) {
            self.tick.start(TimerMode::Repeated, Duration::from_secs(1), || with(Model::each_second));
        }
    }

    fn each_second(&mut self) {
        self.save();
        // Só olha a janela da frente se alguém pediu para agir sozinho.
        let auto = self.ctl.cfg.auto_record || self.ctl.cfg.replay_secs > 0;
        let before = self.ctl.count;
        if self.ctl.phase == control::Phase::Counting {
            // Na contagem dá tempo de trocar de janela: vale a que está à frente quando ela acaba.
            self.ctl.front = os::front_window();
        }
        let fx = self.ctl.tick(if auto { os::fullscreen_game() } else { None });
        if !fx.is_empty() || self.ctl.count != before {
            self.run(fx);
        }
        if !self.ctl.busy() && !self.unsaved {
            // Parado: nenhum despertador, zero CPU.
            self.tick.stop();
        }
    }

    /// Limite de espaço: as gravações mais velhas vão para a Lixeira.
    fn enforce_limit(&self) {
        let c = &self.ctl.cfg;
        if c.max_gb == 0 {
            return;
        }
        let (folder, max, file) = (self.folder(), c.max_gb, self.ctl.file.clone());
        os::with_dialogs(move || {
            let gone = store::over_limit(&folder, max, file.as_deref()).iter().filter(|p| os::trash(p, true)).count();
            if gone > 0 {
                post(move |m| {
                    m.notice = ("limit".into(), gone.to_string(), false);
                    m.rescan();
                    m.show_state();
                });
            }
        });
    }

    /// Testa o PC em outro processo; cada formato aparece assim que termina.
    fn run_trial(&mut self) {
        if self.testing {
            return;
        }
        (self.testing, self.trials) = (true, vec![]);
        self.show_trials();
        std::thread::spawn(|| {
            let mut error = "lume-rec".to_string();
            if let Ok(mut child) = os::recorder().arg("trial").stdin(Stdio::null()).stdout(Stdio::piped()).stderr(Stdio::null()).spawn() {
                for line in BufReader::new(child.stdout.take().unwrap()).lines().map_while(Result::ok) {
                    if let Ok(t) = serde_json::from_str::<Trial>(&line) {
                        post(move |m| {
                            m.trials.push(t);
                            m.show_trials();
                        });
                    } else if let Ok(Event::Fatal { detail, .. }) = serde_json::from_str(&line) {
                        error = detail;
                    }
                }
                let _ = child.wait();
            }
            post(move |m| {
                m.testing = false;
                if m.trials.is_empty() {
                    m.notice = ("trial_failed".into(), error, true);
                    m.show_state();
                }
                m.show_trials();
            });
        });
    }

    fn send(&mut self, c: &Command) {
        if let Some((_, stdin)) = &mut self.recorder {
            // Se falhar, o processo morreu: a thread de leitura já vai avisar.
            let _ = writeln!(stdin, "{}", serde_json::to_string(c).unwrap());
            let _ = stdin.flush();
        }
    }

    fn spawn(&mut self, id: u64, cfg: Config) {
        let child = os::recorder().arg("run").arg(std::process::id().to_string()).stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::null()).spawn();
        let Ok(mut child) = child else {
            self.ctl.event(id, Event::Fatal { code: "recorder_missing".into(), detail: String::new() });
            self.notice = ("recorder_missing".into(), String::new(), true);
            return;
        };
        let (stdin, out) = (child.stdin.take().unwrap(), child.stdout.take().unwrap());
        // Trocar o anterior fecha o stdin dele, que salva o que tiver e sai.
        self.recorder = Some((child, stdin));
        self.send(&Command::Open { config: Box::new(cfg) });
        std::thread::spawn(move || {
            for line in BufReader::new(out).lines().map_while(Result::ok) {
                if let Ok(e) = serde_json::from_str::<Event>(&line) {
                    post(move |m| {
                        let fx = m.ctl.event(id, e);
                        m.run(fx);
                    });
                }
            }
            post(move |m| {
                let fx = m.ctl.exited(id);
                m.run(fx);
            });
        });
    }

    fn folder(&self) -> PathBuf {
        self.ctl.cfg.folder.clone().into()
    }

    fn rescan(&mut self) {
        if self.window.is_some() {
            self.clips = store::clips(&self.folder());
            // O arquivo em gravação ainda não é uma gravação.
            self.clips.retain(|c| self.ctl.file.as_deref() != c.path.to_str());
            self.show_clips();
        }
    }

    /// Pergunta ao gravador o que existe neste PC, sem travar a janela.
    fn probe(&self) {
        std::thread::spawn(|| {
            let out = os::recorder().arg("probe").stdin(Stdio::null()).stderr(Stdio::null()).output();
            if let Some(p) = out.ok().and_then(|o| serde_json::from_slice::<Probe>(&o.stdout).ok()) {
                post(move |m| {
                    if m.probe != p {
                        m.probe = p;
                        m.show_lists();
                    }
                });
            }
        });
    }

    fn configure(&mut self, cfg: Config) {
        let old = self.ctl.cfg.clone();
        let cfg = cfg.sanitized();
        if cfg == old {
            return;
        }
        if hotkeys(&cfg) != hotkeys(&old) {
            self.hotkeys.set(hotkeys(&cfg));
        }
        if cfg.autostart != old.autostart {
            os::autostart(cfg.autostart);
        }
        let lang = cfg.lang != old.lang;
        self.ctl.configure(cfg);
        self.unsaved = true;
        if lang {
            view::set_language(&self.ctl.cfg.lang);
            self.show_lists();
        }
        self.show_config();
        self.wake();
    }

    fn save(&mut self) {
        if self.unsaved {
            match store::save(&self.config_path, &self.ctl.cfg) {
                Ok(()) => self.unsaved = false,
                // Tenta de novo no próximo segundo; avisa uma vez.
                Err(e) if self.notice.0 != "write_failed" => {
                    self.notice = ("write_failed".into(), e.to_string(), true);
                    self.show_state();
                }
                Err(_) => {}
            }
        }
    }

    /// Centraliza e encolhe se não couber: comum em notebooks com escala de 150%.
    fn fit_window(&self) {
        let Some(w) = self.window.as_ref().map(|w| w.window()) else { return };
        let (x, y, aw, ah) = os::work_area();
        // Antes de aparecer, a janela ainda não sabe a escala da tela.
        let px = |v: f32| (v * os::scale()) as u32;
        let title = px(40.0);
        let (nw, nh) = (px(1040.0).min(aw.saturating_sub(px(16.0))), px(680.0).min(ah.saturating_sub(title)));
        w.set_size(slint::PhysicalSize::new(nw, nh));
        let free = |total: u32, used: u32| (total.saturating_sub(used) / 2) as i32;
        w.set_position(slint::PhysicalPosition::new(x + free(aw, nw), y + free(ah, nh + title)));
    }

    fn open_window(&mut self) {
        if let Some(w) = &self.window {
            let _ = w.show();
            w.window().set_minimized(false);
            os::raise();
            return;
        }
        let Ok(w) = MainWindow::new() else { return };
        view::connect(&w);
        w.window().on_close_requested(|| {
            // Destrói a janela depois que este evento terminar; a bandeja continua.
            Timer::single_shot(Duration::ZERO, || {
                with(|m| {
                    m.save();
                    m.window = None;
                    // Fechou no meio da escolha de um atalho.
                    m.hotkeys.set(hotkeys(&m.ctl.cfg));
                    m.clips = vec![];
                });
                os::trim();
            });
            slint::CloseRequestResponse::HideWindow
        });
        self.window = Some(w);
        self.show_config();
        self.show_lists();
        self.show_state();
        self.show_trials();
        self.rescan();
        self.probe();
        self.fit_window();
        let _ = self.window.as_ref().unwrap().show();
    }
}

fn hotkeys(c: &Config) -> Vec<String> {
    vec![c.hotkey_record.clone(), c.hotkey_pause.clone(), c.hotkey_replay.clone(), c.hotkey_mic.clone()]
}

fn main() -> Result<(), slint::PlatformError> {
    if !os::single_instance(|| post(|m| m.open_window())) {
        return Ok(());
    }
    let config_path = os::config_path();
    // Herda os ajustes de quando o programa se chamava Arrebol.
    let inherit = !config_path.exists() && os::old_config().exists();
    let mut cfg = store::load(&if inherit { os::old_config() } else { config_path.clone() });
    if cfg.folder.is_empty() {
        cfg.folder = os::default_folder().to_string_lossy().into();
    }
    if cfg.autostart {
        // Refaz o registro: o programa pode ter mudado de pasta ou sido reinstalado.
        os::autostart(true);
    }
    let tray = Tray::new()?;
    view::set_language(&cfg.lang);
    tray.on_open(|| with(|m| m.open_window()));
    tray.on_toggle_record(|| with(Model::toggle_record));
    tray.on_toggle_pause(|| with(|m| { let fx = m.ctl.toggle_pause(); m.run(fx) }));
    tray.on_save_replay(|| with(Model::save_replay));
    tray.on_stop_replay(|| with(|m| { let fx = m.ctl.stop_replay(); m.run(fx) }));
    tray.on_quit(|| { let _ = slint::quit_event_loop(); });
    let hotkeys_thread = os::Hotkeys::start(
        |i| {
            post(move |m| {
                let fx = match i {
                    2 => return m.save_replay(),
                    0 => return m.toggle_record(),
                    1 => m.ctl.toggle_pause(),
                    _ => m.ctl.toggle_mic(),
                };
                m.run(fx);
            })
        },
        |k| post(move |m| { m.notice = ("hotkey_busy".into(), k, true); m.show_state() }),
    );
    hotkeys_thread.set(hotkeys(&cfg));
    let ctl = Controller::new(cfg);
    MODEL.with(|m| {
        *m.borrow_mut() = Some(Model {
            ctl,
            probe: Probe::default(),
            clips: vec![],
            profiles: store::profiles(&config_path),
            config_path,
            window: None,
            tray,
            hotkeys: hotkeys_thread,
            recorder: None,
            notice: Default::default(),
            tick: Timer::default(),
            profile: None,
            trials: vec![],
            testing: false,
            unsaved: inherit,
        })
    });
    with(|m| m.wake());
    if !os::at_startup() {
        with(|m| m.open_window());
    }
    slint::run_event_loop_until_quit()?;
    // Saindo: o gravador recebe o fim do stdin, salva e fecha. Espera um pouco por ele.
    if let Some(mut m) = MODEL.with(|m| m.borrow_mut().take()) {
        m.save();
        if let Some((mut child, stdin)) = m.recorder.take() {
            drop(stdin);
            for _ in 0..100 {
                if !matches!(child.try_wait(), Ok(None)) {
                    break;
                }
                std::thread::sleep(Duration::from_millis(100));
            }
        }
    }
    Ok(())
}
