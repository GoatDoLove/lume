//! Tradução entre os dados do app e a interface, nos dois sentidos.

use crate::{control, keys, os, post, store, with, App, Cfg, Clip, MainWindow, Model, Phase, Theme, TrialRow};
use lume_core::{bitstream::Codec, config::*};
use slint::{ComponentHandle, Global, ModelRc, SharedString, VecModel};

const HEIGHTS: [u32; 8] = [0, 2160, 1440, 1080, 900, 720, 540, 480];
const RATES: [u32; 9] = [24, 30, 48, 50, 60, 75, 90, 120, 144];
const REPLAYS: [u32; 7] = [15, 30, 60, 120, 300, 600, 1200];
const KEYFRAMES: [u32; 6] = [1, 2, 3, 4, 5, 10];
const GATES: [i32; 4] = [0, -50, -40, -30];
const AUDIO: [u32; 4] = [96, 128, 160, 192];
const SPLITS: [u32; 6] = [0, 300, 600, 900, 1800, 3600];
const COUNTDOWNS: [u32; 4] = [0, 3, 5, 10];
const LANGS: [&str; 3] = ["auto", "en", "pt"];

fn at<T: PartialEq>(list: &[T], v: &T) -> i32 {
    list.iter().position(|x| x == v).map_or(-1, |i| i as i32)
}
fn pick<T: Copy>(list: &[T], i: i32) -> T {
    list[(i.max(0) as usize).min(list.len() - 1)]
}
fn strings(v: impl IntoIterator<Item = String>) -> ModelRc<SharedString> {
    ModelRc::new(VecModel::from_iter(v.into_iter().map(SharedString::from)))
}

/// A lista padrão mais o valor atual, quando ele foi digitado à mão.
fn extended(list: &[u32], now: u32) -> Vec<u32> {
    let mut v = list.to_vec();
    if !v.contains(&now) {
        v.push(now);
    }
    v
}
fn replay_len(c: &Config) -> u32 {
    if c.replay_secs == 0 { c.replay_last } else { c.replay_secs }
}
fn number(v: u32) -> SharedString {
    if v == 0 { "".into() } else { v.to_string().into() }
}
fn duration(s: u32) -> String {
    if s.is_multiple_of(60) { format!("{} min", s / 60) } else { format!("{s} s") }
}

pub fn set_language(lang: &str) {
    let system = || {
        let l = sys_locale();
        if l.to_lowercase().starts_with("pt") { "pt" } else { "en" }
    };
    let _ = slint::select_bundled_translation(if lang == "auto" { system() } else { lang });
}

fn sys_locale() -> String {
    #[cfg(windows)]
    return os::locale();
    #[cfg(not(windows))]
    std::env::var("LANG").unwrap_or_default()
}

pub fn to_ui(c: &Config, targets: &[Target], mics: &[String]) -> Cfg {
    Cfg {
        advanced: c.advanced,
        lang: at(&LANGS, &c.lang.as_str()),
        target: at(targets, &c.target),
        quality: c.quality as i32,
        height: at(&extended(&HEIGHTS, c.height), &c.height),
        height_exact: c.height.to_string().into(),
        fps: at(&extended(&RATES, c.fps), &c.fps),
        fps_exact: c.fps.to_string().into(),
        codec: c.codec.map_or(0, |k| k as i32 + 1),
        software: c.software,
        bitrate: number(c.bitrate_kbps),
        rate: c.rate as i32,
        quality_level: c.quality_level as f32,
        effort: c.effort as i32,
        profile: c.profile as i32,
        keyframe: at(&KEYFRAMES, &c.keyframe_secs),
        timing: c.timing as i32,
        priority: c.priority as i32,
        backend: c.backend as i32,
        cursor: c.cursor,
        desktop: c.desktop as i32,
        desktop_volume: c.desktop_volume,
        mic: c.mic,
        mic_device: at(mics, &c.mic_device),
        mic_volume: c.mic_volume,
        mic_gate: at(&GATES, &c.mic_gate),
        audio_rate: at(&AUDIO, &c.audio_kbps),
        separate: c.separate_tracks,
        replay: c.replay_secs > 0,
        replay_len: at(&extended(&REPLAYS, replay_len(c)), &replay_len(c)),
        replay_mb: number(c.replay_mb),
        name_template: c.name_template.as_str().into(),
        game_folders: c.game_folders,
        split: at(&SPLITS, &c.split_secs),
        max_gb: number(c.max_gb),
        min_free: c.min_free_gb.to_string().into(),
        countdown: at(&COUNTDOWNS, &c.countdown),
        accent: c.accent as i32,
        auto_record: c.auto_record,
        sounds: c.sounds,
        autostart: c.autostart,
        folder: c.folder.as_str().into(),
        hotkey_record: c.hotkey_record.as_str().into(),
        hotkey_pause: c.hotkey_pause.as_str().into(),
        hotkey_replay: c.hotkey_replay.as_str().into(),
        hotkey_mic: c.hotkey_mic.as_str().into(),
    }
}

/// Parte do que já existe: valores que a tela não sabe mostrar ficam como estão.
fn from_ui(u: &Cfg, old: &Config, targets: &[Target], mics: &[String]) -> Config {
    fn keep<T: Clone>(list: &[T], i: i32, old: &T) -> T {
        usize::try_from(i).ok().and_then(|i| list.get(i)).unwrap_or(old).clone()
    }
    let secs = keep(&REPLAYS, u.replay_len, &replay_len(old));
    // Dois controles para o mesmo valor: vale o que mudou.
    let exact = |text: &str, old: u32, listed: u32| match text.trim().parse() {
        Ok(v) if v != old => v,
        _ => listed,
    };
    let typed = |text: &str, old: u32| if text.trim().is_empty() { 0 } else { text.trim().parse().unwrap_or(old) };
    Config {
        lang: pick(&LANGS, u.lang).into(),
        advanced: u.advanced,
        target: keep(targets, u.target, &old.target),
        quality: pick(&[Quality::Small, Quality::Balanced, Quality::High], u.quality),
        height: exact(&u.height_exact, old.height, keep(&HEIGHTS, u.height, &old.height)),
        fps: exact(&u.fps_exact, old.fps, keep(&RATES, u.fps, &old.fps)),
        codec: pick(&[None, Some(Codec::H264), Some(Codec::Hevc), Some(Codec::Av1)], u.codec),
        software: u.software,
        bitrate_kbps: typed(&u.bitrate, old.bitrate_kbps),
        rate: pick(&[Rate::Vbr, Rate::Cbr, Rate::Quality], u.rate),
        quality_level: u.quality_level.round() as u32,
        effort: pick(&[Effort::Auto, Effort::Fast, Effort::Balanced, Effort::Best], u.effort),
        profile: pick(&[Profile::High, Profile::Main, Profile::Baseline], u.profile),
        keyframe_secs: keep(&KEYFRAMES, u.keyframe, &old.keyframe_secs),
        timing: pick(&[Timing::Auto, Timing::Constant, Timing::Variable], u.timing),
        priority: pick(&[Priority::Auto, Priority::Low, Priority::Normal, Priority::High], u.priority),
        backend: pick(&[Backend::Auto, Backend::Wgc, Backend::Dda], u.backend),
        cursor: u.cursor,
        desktop: pick(&[Desktop::Off, Desktop::System, Desktop::Game], u.desktop),
        desktop_volume: u.desktop_volume,
        mic: u.mic,
        mic_device: keep(mics, u.mic_device, &old.mic_device),
        mic_volume: u.mic_volume,
        mic_gate: keep(&GATES, u.mic_gate, &old.mic_gate),
        audio_kbps: keep(&AUDIO, u.audio_rate, &old.audio_kbps),
        separate_tracks: u.separate,
        replay_secs: if u.replay { secs } else { 0 },
        replay_last: secs,
        replay_mb: u.replay_mb.trim().parse().unwrap_or(old.replay_mb),
        name_template: u.name_template.to_string(),
        game_folders: u.game_folders,
        split_secs: keep(&SPLITS, u.split, &old.split_secs),
        max_gb: typed(&u.max_gb, old.max_gb),
        min_free_gb: typed(&u.min_free, old.min_free_gb),
        countdown: keep(&COUNTDOWNS, u.countdown, &old.countdown),
        accent: u.accent.max(0) as u32,
        auto_record: u.auto_record,
        sounds: u.sounds,
        autostart: u.autostart,
        ..old.clone()
    }
}

impl Model {
    fn comma(&self) -> bool {
        match self.ctl.cfg.lang.as_str() {
            "auto" => sys_locale().to_lowercase().starts_with("pt"),
            l => l == "pt",
        }
    }

    /// Alvos na mesma ordem em que aparecem na lista.
    fn targets(&self) -> Vec<Target> {
        let mut v = vec![Target::Foreground];
        v.extend((0..self.probe.monitors.len()).map(Target::Monitor));
        v.extend(self.probe.windows.iter().filter_map(|w| w.id.parse().ok().map(Target::Window)));
        // O escolhido continua na lista mesmo minimizado ou desligado, em último.
        if !v.contains(&self.ctl.cfg.target) {
            v.push(self.ctl.cfg.target);
        }
        v
    }
    fn mic_ids(&self) -> Vec<String> {
        let mut v: Vec<_> = std::iter::once(String::new()).chain(self.probe.mics.iter().map(|m| m.id.clone())).collect();
        if !v.contains(&self.ctl.cfg.mic_device) {
            v.push(self.ctl.cfg.mic_device.clone());
        }
        v
    }

    pub fn show_config(&self) {
        let Some(w) = &self.window else { return };
        let app = App::get(w);
        let c = &self.ctl.cfg;
        app.set_cfg(to_ui(c, &self.targets(), &self.mic_ids()));
        let (sw, sh) = os::screen_size();
        let (vw, vh) = c.output_size(sw, sh);
        let per_min = c.bitrate(c.codec.unwrap_or(Codec::H264), vw, vh) as u64 / 8 * 60;
        // Com qualidade fixa o tamanho depende da cena: não há o que prometer.
        let known = c.rate != Rate::Quality;
        app.set_estimate(if known { format!("≈ {}/min", store::size(per_min, self.comma())).into() } else { "".into() });
        Theme::get(w).set_choice(c.accent as i32);
        app.set_heights(strings(extended(&HEIGHTS, c.height).iter().map(|h| match h {
            0 => app.get_t_same().to_string(),
            2160 => "2160p (4K)".into(),
            h => format!("{h}p"),
        })));
        app.set_rates(strings(extended(&RATES, c.fps).iter().map(|f| format!("{f} fps"))));
        app.set_lengths(strings(extended(&REPLAYS, replay_len(c)).into_iter().map(duration)));
        app.set_name_sample((c.file_name("Hollow Knight", ("2026-12-22", "21-14-05"), (vw, vh)) + ".mp4").into());
        app.set_profiles(strings(self.profiles.iter().cloned()));
        app.set_profile(self.profile.as_ref().map_or(-1, |p| at(&self.profiles, p)));
    }

    pub fn show_lists(&self) {
        let Some(w) = &self.window else { return };
        let app = App::get(w);
        let p = &self.probe;
        let screen = app.get_t_screen();
        // Um nome a menos que alvos: o último é o escolhido que sumiu.
        let named = |mut v: Vec<String>, total: usize| {
            if v.len() < total {
                v.push(app.get_t_missing().to_string());
            }
            strings(v)
        };
        let targets = std::iter::once(app.get_t_front().to_string())
            .chain(p.monitors.iter().map(|m| format!("{screen} {}", m.name)))
            .chain(p.windows.iter().filter(|w| w.id.parse::<isize>().is_ok()).map(|w| w.name.clone()));
        app.set_targets(named(targets.collect(), self.targets().len()));
        let mics = std::iter::once(app.get_t_default().to_string()).chain(p.mics.iter().map(|m| m.name.clone()));
        app.set_mics(named(mics.collect(), self.mic_ids().len()));
        app.set_encoders(strings(p.encoders.iter().map(|e| {
            let codec = match e.codec {
                Codec::H264 => "H.264",
                Codec::Hevc => "HEVC",
                Codec::Av1 => "AV1",
            };
            format!("{codec} · {} ({})", e.name, if e.hardware { app.get_t_gpu() } else { app.get_t_cpu() })
        })));
        self.show_config();
    }

    pub fn show_clips(&self) {
        let Some(w) = &self.window else { return };
        let app = App::get(w);
        let comma = self.comma();
        let clips = self.clips.iter().map(|c| Clip { name: c.name.as_str().into(), detail: store::size(c.bytes, comma).into(), replay: c.replay });
        app.set_clips(ModelRc::new(VecModel::from_iter(clips)));
        app.set_disk(os::free_space(&self.ctl.cfg.folder).map(|f| store::size(f, comma)).unwrap_or_default().into());
    }

    pub fn show_trials(&self) {
        let Some(w) = &self.window else { return };
        let app = App::get(w);
        let comma = self.comma();
        let row = |t: &lume_core::proto::Trial| {
            let place = if t.hardware { app.get_t_gpu() } else { app.get_t_cpu() };
            let cpu = if t.cpu > 100.0 { "> 100".into() } else { decimal(t.cpu, comma) };
            TrialRow { name: format!("{}p · {} fps", t.height, t.fps).into(), detail: format!("CPU {cpu}% · {:.0} fps max · {} ({place})", t.reach, t.encoder).into(), good: t.comfortable() }
        };
        app.set_trials(ModelRc::new(VecModel::from_iter(self.trials.iter().map(row))));
        app.set_testing(self.testing);
        app.set_advice(advice(&self.trials).map_or("".into(), |(h, f)| format!("{h}p · {f} fps").into()));
    }

    pub fn show_state(&self) {
        let phase = match self.ctl.phase {
            control::Phase::Idle => Phase::Idle,
            control::Phase::Counting => Phase::Counting,
            control::Phase::Starting => Phase::Starting,
            control::Phase::Recording => Phase::Recording,
            control::Phase::Paused => Phase::Paused,
            control::Phase::Saving => Phase::Saving,
        };
        let watching = self.ctl.watching();
        self.tray.set_phase(phase);
        self.tray.set_watching(watching);
        self.tray.set_replay(self.ctl.cfg.replay_secs > 0);
        let Some(w) = &self.window else { return };
        let app = App::get(w);
        let s = &self.ctl.stats;
        app.set_phase(phase);
        app.set_watching(watching);
        app.set_clock(store::clock(s.recording_secs).into());
        app.set_size_now(store::size(s.recording_bytes, self.comma()).into());
        app.set_subject(self.ctl.subject.as_str().into());
        app.set_engine(self.ctl.engine.as_str().into());
        app.set_replay_ready(if s.replay_secs >= 1.0 { store::clock(s.replay_secs).into() } else { "".into() });
        app.set_count(self.ctl.count as i32);
        app.set_use_cpu(format!("{}%", decimal(s.cpu, self.comma())).into());
        app.set_use_memory(format!("{:.0} MB", s.memory_mb).into());
        app.set_use_rate(format!("{} Mbps", decimal(s.bitrate as f32 / 1e6, self.comma())).into());
        app.set_use_fps(s.capture_fps.to_string().into());
        app.set_mic_muted(s.mic_muted);
        app.set_desktop_level(s.desktop_peak);
        app.set_mic_level(s.mic_peak);
        app.set_dropped(s.health.dropped.min(i32::MAX as u64) as i32);
        app.set_notice(self.notice.0.as_str().into());
        app.set_notice_detail(self.notice.1.as_str().into());
        app.set_notice_bad(self.notice.2);
    }
}

fn decimal(v: f32, comma: bool) -> String {
    let s = format!("{v:.1}");
    if comma { s.replace('.', ",") } else { s }
}

/// O melhor formato que sobra com folga; sem nenhum, o mais leve. Os testes vêm do melhor ao mais leve.
fn advice(trials: &[lume_core::proto::Trial]) -> Option<(u32, u32)> {
    trials.iter().find(|t| t.comfortable()).or(trials.last()).map(|t| (t.height, t.fps))
}

pub fn connect(w: &MainWindow) {
    let app = App::get(w);
    app.on_toggle_mic(|| with(|m| { let fx = m.ctl.toggle_mic(); m.run(fx) }));
    app.on_run_trial(|| with(|m| m.run_trial()));
    app.on_take_advice(|| with(|m| {
        if let Some((height, fps)) = advice(&m.trials) {
            let c = Config { height, fps, ..m.ctl.cfg.clone() };
            m.configure(c);
        }
    }));
    app.on_use_profile(|i| with(|m| {
        let Some(name) = m.profiles.get(i.max(0) as usize).cloned() else { return };
        if let Some(c) = store::load_profile(&m.config_path, &name, &m.ctl.cfg) {
            m.profile = Some(name);
            m.configure(c);
            m.show_config();
        }
    }));
    app.on_save_profile(|name| with(|m| {
        if name.trim().is_empty() {
            return;
        }
        match store::save_profile(&m.config_path, &name, &m.ctl.cfg) {
            Ok(n) => m.profile = Some(n),
            Err(e) => m.notice = ("profile_failed".into(), e.to_string(), true),
        }
        m.profiles = store::profiles(&m.config_path);
        m.show_config();
        m.show_state();
    }));
    app.on_delete_profile(|i| with(|m| {
        if let Some(name) = m.profiles.get(i.max(0) as usize) {
            store::delete_profile(&m.config_path, name);
        }
        m.profile = None;
        m.profiles = store::profiles(&m.config_path);
        m.show_config();
    }));
    app.on_clear_key(|i| with(|m| {
        let mut c = m.ctl.cfg.clone();
        if let Some(k) = keys_of(&mut c).into_iter().nth((i - 1).max(0) as usize) {
            k.clear();
        }
        m.configure(c);
    }));
    let weak = w.as_weak();
    app.on_edited(move || {
        let Some(w) = weak.upgrade() else { return };
        let ui = App::get(&w).get_cfg();
        with(|m| {
            let c = from_ui(&ui, &m.ctl.cfg, &m.targets(), &m.mic_ids());
            m.configure(c);
        });
    });
    app.on_dismissed(|| with(|m| m.notice = Default::default()));
    app.on_toggle_record(|| with(|m| { let fx = m.ctl.toggle_record(); m.run(fx) }));
    app.on_toggle_pause(|| with(|m| { let fx = m.ctl.toggle_pause(); m.run(fx) }));
    app.on_save_replay(|| with(|m| { let fx = m.ctl.save_replay(); m.run(fx) }));
    app.on_refresh(|| with(|m| { m.probe(); m.rescan() }));
    app.on_choose_folder(|| {
        let mut now = String::new();
        with(|m| now = m.ctl.cfg.folder.clone());
        os::with_dialogs(move || {
            if let Some(folder) = os::pick_folder(&now) {
                post(move |m| {
                    let c = Config { folder, ..m.ctl.cfg.clone() };
                    m.configure(c);
                    m.rescan();
                });
            }
        });
    });
    app.on_open_folder(|| with(|m| {
        let _ = std::fs::create_dir_all(m.folder());
        os::open(&m.folder());
    }));
    // Fora do empréstimo: tudo isto pode abrir janelas do Windows.
    let clip = |i: i32, f: fn(&std::path::Path)| {
        let mut path = None;
        with(|m| path = m.clips.get(i as usize).map(|c| c.path.clone()));
        if let Some(p) = path {
            os::with_dialogs(move || {
                f(&p);
                post(|m| m.rescan());
            });
        }
    };
    app.on_open_clip(move |i| clip(i, os::open));
    app.on_show_clip(move |i| clip(i, os::reveal));
    app.on_trash_clip(move |i| clip(i, |p| { os::trash(p, false); }));
    let weak = w.as_weak();
    app.on_capture_changed(move || {
        // Com os atalhos ligados, o Windows engoliria justo a tecla que o usuário quer escolher.
        let on = weak.upgrade().is_some_and(|w| App::get(&w).get_capturing_key() == 0);
        with(|m| m.hotkeys.set(if on { crate::hotkeys(&m.ctl.cfg) } else { vec![] }));
    });
    let weak = w.as_weak();
    app.on_key_chosen(move |text, ctrl, alt, shift| {
        let Some(key) = keys::from_event(&text, ctrl, alt, shift) else { return false };
        let Some(w) = weak.upgrade() else { return false };
        let which = App::get(&w).get_capturing_key();
        if !(1..=4).contains(&which) {
            return false;
        }
        with(|m| {
            let mut c = m.ctl.cfg.clone();
            let all = keys_of(&mut c);
            // Dois comandos no mesmo atalho não funcionam: os dois trocam de lugar.
            let old = all[which as usize - 1].clone();
            for k in all {
                if *k == key {
                    *k = old.clone();
                }
            }
            *keys_of(&mut c)[which as usize - 1] = key;
            m.configure(c);
        });
        true
    });
}

fn keys_of(c: &mut Config) -> [&mut String; 4] {
    [&mut c.hotkey_record, &mut c.hotkey_pause, &mut c.hotkey_replay, &mut c.hotkey_mic]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn config_round_trips_through_the_interface() {
        let targets = [Target::Foreground, Target::Monitor(0), Target::Window(42)];
        let mics = [String::new(), "mic-1".to_string()];
        let c = Config {
            target: Target::Window(42), height: 1440, fps: 120, codec: Some(Codec::Av1), quality: Quality::High, bitrate_kbps: 9000,
            backend: Backend::Dda, desktop: Desktop::Game, mic: true, mic_device: "mic-1".into(), replay_secs: 120, replay_last: 120,
            lang: "pt".into(), replay_mb: 900, desktop_volume: 0.5, rate: Rate::Quality, quality_level: 55, effort: Effort::Best,
            profile: Profile::Main, keyframe_secs: 4, timing: Timing::Variable, priority: Priority::Low, mic_gate: -40, audio_kbps: 128,
            name_template: "{date}".into(), game_folders: true, split_secs: 900, max_gb: 50, min_free_gb: 7, countdown: 5, accent: 3,
            hotkey_mic: "Alt+M".into(), ..Default::default()
        };
        assert_eq!(from_ui(&to_ui(&c, &targets, &mics), &c, &targets, &mics), c);
        let mut off = to_ui(&c, &targets, &mics);
        off.replay = false;
        let back = from_ui(&off, &c, &targets, &mics);
        assert_eq!((back.replay_secs, back.replay_last), (0, 120), "desligar o replay lembra a duração");
        // Listas ainda vazias (o gravador não respondeu) e valores escritos à mão sobrevivem a uma edição.
        let odd = Config { fps: 144, replay_secs: 45, replay_last: 45, height: 900, ..c };
        let ui = Cfg { cursor: true, ..to_ui(&odd, &[], &[]) };
        assert_eq!(from_ui(&ui, &odd, &[], &[]), Config { cursor: true, ..odd.clone() });
        // Lista e valor exato mexem no mesmo ajuste.
        let base = to_ui(&odd, &[], &[]);
        assert_eq!(from_ui(&Cfg { fps_exact: "57".into(), ..base.clone() }, &odd, &[], &[]).fps, 57);
        assert_eq!(from_ui(&Cfg { height: 3, ..base.clone() }, &odd, &[], &[]).height, 1080);
        assert_eq!(from_ui(&Cfg { bitrate: "".into(), ..base }, &odd, &[], &[]).bitrate_kbps, 0);
    }

    #[test]
    fn the_trial_recommends_the_best_that_fits() {
        let t = |height, fps, reach, cpu| lume_core::proto::Trial { height, fps, reach, cpu, ..Default::default() };
        assert_eq!(advice(&[t(1080, 60, 200.0, 20.0), t(720, 60, 400.0, 9.0)]), Some((1080, 60)));
        assert_eq!(advice(&[t(1080, 60, 70.0, 80.0), t(1080, 30, 70.0, 40.0), t(720, 60, 140.0, 30.0)]), Some((720, 60)));
        assert_eq!(advice(&[t(1080, 60, 20.0, 99.0), t(720, 30, 40.0, 90.0)]), Some((720, 30)));
        assert_eq!(advice(&[]), None);
    }

    /// Toda frase da interface precisa existir no arquivo de tradução.
    #[test]
    fn every_string_is_translated() {
        let ui = [include_str!("../ui/app.slint"), include_str!("../ui/state.slint")].concat();
        let po = include_str!("../lang/pt/LC_MESSAGES/lume.po");
        let mut missing: Vec<&str> = ui
            .split("@tr(\"")
            .skip(1)
            .filter_map(|s| s.split('"').next())
            .filter(|s| !po.contains(&format!("msgid \"{s}\"\nmsgstr \"")) || po.contains(&format!("msgid \"{s}\"\nmsgstr \"\"")))
            .collect();
        missing.sort();
        missing.dedup();
        assert!(missing.is_empty(), "sem tradução: {missing:#?}");
    }
}
