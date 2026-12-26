//! Desenha as telas sem monitor e grava em `target/telas/*.ppm`, para revisar a interface.

use crate::*;
use slint::{
    platform::{
        Key, PointerEventButton, WindowEvent,
        software_renderer::{MinimalSoftwareWindow, RepaintBufferType},
        Platform, WindowAdapter,
    },
    Global, ModelRc, PhysicalSize, Rgb8Pixel, SharedString, VecModel,
};
use std::{cell::Cell, rc::Rc};

struct Headless(Rc<MinimalSoftwareWindow>);
impl Platform for Headless {
    fn create_window_adapter(&self) -> Result<Rc<dyn WindowAdapter>, slint::PlatformError> {
        Ok(self.0.clone())
    }
}

fn list(v: &[&str]) -> ModelRc<SharedString> {
    ModelRc::new(VecModel::from_iter(v.iter().map(|s| SharedString::from(*s))))
}

#[test]
fn every_screen_renders() {
    let target = MinimalSoftwareWindow::new(RepaintBufferType::NewBuffer);
    slint::platform::set_platform(Box::new(Headless(target.clone()))).unwrap();
    let w = MainWindow::new().unwrap();
    w.show().unwrap();
    let app = App::get(&w);
    let dir = std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../target/telas");
    std::fs::create_dir_all(&dir).unwrap();
    let shot = |name: &str, width: u32, height: u32| {
        target.set_size(PhysicalSize::new(width, height));
        // O primeiro desenho dispara as animações; o segundo sai depois que elas acabam.
        slint::platform::update_timers_and_animations();
        target.request_redraw();
        target.draw_if_needed(|r| {
            r.render(&mut vec![Rgb8Pixel::default(); (width * height) as usize], width as usize);
        });
        std::thread::sleep(Duration::from_millis(400));
        slint::platform::update_timers_and_animations();
        target.request_redraw();
        let mut buf = vec![Rgb8Pixel::default(); (width * height) as usize];
        target.draw_if_needed(|r| {
            r.render(&mut buf, width as usize);
        });
        let distinct: std::collections::HashSet<_> = buf.iter().map(|p| (p.r, p.g, p.b)).collect();
        assert!(distinct.len() > 50, "{name} saiu quase vazia");
        let mut out = format!("P6\n{width} {height}\n255\n").into_bytes();
        out.extend(buf.iter().flat_map(|p| [p.r, p.g, p.b]));
        std::fs::write(dir.join(format!("{name}.ppm")), out).unwrap();
    };
    view::set_language("pt");
    app.set_targets(list(&["O jogo à frente", "Tela 1 (1920×1080)"]));
    app.set_mics(list(&["Padrão do Windows", "Microfone (USB Audio)"]));
    app.set_encoders(list(&["H.264 · NVIDIA H.264 Encoder MFT (placa de vídeo)", "HEVC · NVIDIA HEVC Encoder MFT (placa de vídeo)", "H.264 · H264 Encoder MFT (processador)"]));
    app.set_estimate("≈ 75 MB/min".into());
    app.set_heights(list(&["Igual ao jogo", "2160p (4K)", "1440p", "1080p"]));
    app.set_rates(list(&["24 fps", "30 fps", "48 fps", "50 fps", "60 fps"]));
    app.set_lengths(list(&["15 s", "30 s", "1 min"]));
    app.set_name_sample("Hollow Knight 2026-12-22 21-14-05.mp4".into());
    let mut cfg = view::to_ui(&Config { folder: "C:\\Users\\voce\\Videos\\Lume".into(), ..Default::default() }, &[Target::Foreground], &[String::new()]);
    app.set_cfg(cfg.clone());
    shot("1-pronto", 1040, 680);
    cfg.replay = true;
    cfg.mic = true;
    app.set_cfg(cfg.clone());
    app.set_phase(Phase::Recording);
    app.set_watching(true);
    app.set_clock("12:47".into());
    app.set_size_now("1,2 GB".into());
    app.set_subject("Hollow Knight: Silksong".into());
    app.set_replay_ready("00:30".into());
    app.set_use_cpu("1,8%".into());
    app.set_use_memory("84 MB".into());
    app.set_use_rate("9,7 Mbps".into());
    app.set_use_fps("60".into());
    app.set_desktop_level(0.62);
    app.set_mic_level(0.35);
    app.set_notice("replay_saved".into());
    shot("2-gravando", 1040, 680);
    app.set_notice("".into());
    // A lista abre com um clique, avisa quem quer atualizá-la e devolve a escolha.
    let seen = Rc::new(Cell::new((0, 0)));
    let s = seen.clone();
    app.on_refresh(move || s.set((s.get().0 + 1, s.get().1)));
    let click = |x: f32, y: f32| {
        let position = slint::LogicalPosition::new(x, y);
        for e in [WindowEvent::PointerMoved { position }, WindowEvent::PointerPressed { position, button: PointerEventButton::Left }, WindowEvent::PointerReleased { position, button: PointerEventButton::Left }] {
            w.window().dispatch_event(e);
        }
    };
    shot("a", 1040, 680);
    click(830.0, 134.0);
    shot("8-lista", 1040, 680);
    assert_eq!(seen.get().0, 1);
    click(830.0, 216.0);
    assert_eq!(app.get_cfg().target, 1, "a segunda opção da lista foi escolhida");
    app.set_notice("replay_saved".into());
    shot("3-pequena", 760, 540);
    app.set_notice("".into());
    w.set_page(1);
    shot("4-vazia", 1040, 680);
    app.set_disk("212 GB".into());
    app.set_clips(ModelRc::new(VecModel::from_iter([("Hollow Knight Silksong 2026-12-22 21-14-05 Replay", "57 MB", true), ("Hollow Knight Silksong 2026-12-22 20-02-40", "4,8 GB", false), ("Tela 2026-12-21 18-30-11", "310 MB", false)].map(|(n, d, r)| Clip { name: n.into(), detail: d.into(), replay: r }))));
    shot("5-gravacoes", 1040, 680);
    w.set_page(2);
    cfg.advanced = true;
    app.set_cfg(cfg);
    app.set_profiles(list(&["Competitivo", "História"]));
    app.set_profile(1);
    app.set_advice("1080p · 60 fps".into());
    app.set_trials(ModelRc::new(VecModel::from_iter([("1080p · 60 fps", "CPU 6,2% · 214 fps max · Exemplo (placa de vídeo)", true), ("720p · 60 fps", "CPU 71% · 66 fps max · Exemplo (processador)", false)].map(|(n, d, g)| TrialRow { name: n.into(), detail: d.into(), good: g }))));
    for (i, name) in ["video", "codificador", "som", "replay", "arquivos", "atalhos", "geral", "pc"].iter().enumerate() {
        w.set_section(i as i32);
        shot(&format!("6-{i}-{name}"), 1040, 760);
    }
    w.set_section(0);
    shot("7-ajustes-pequena", 760, 540);
    // Escolher um atalho e seguir digitando não troca o atalho de novo.
    w.set_section(5);
    shot("a", 1040, 760);
    let s = seen.clone();
    app.on_key_chosen(move |_, _, _, _| {
        s.set((s.get().0, s.get().1 + 1));
        true
    });
    click(860.0, 160.0);
    assert_eq!(app.get_capturing_key(), 1);
    shot("9-atalho", 1040, 760);
    for _ in 0..3 {
        let text = SharedString::from(char::from(Key::PageDown));
        w.window().dispatch_event(WindowEvent::KeyPressed { text: text.clone() });
        w.window().dispatch_event(WindowEvent::KeyReleased { text });
    }
    assert_eq!((app.get_capturing_key(), seen.get().1), (0, 1));
}

/// As telas do site, em 2x e nas duas cores da marca. Só roda quando pedido:
/// `cargo test -p lume site_screens -- --ignored` grava em `target/site/*.ppm`.
#[test]
#[ignore]
fn site_screens() {
    let target = MinimalSoftwareWindow::new(RepaintBufferType::NewBuffer);
    slint::platform::set_platform(Box::new(Headless(target.clone()))).unwrap();
    let w = MainWindow::new().unwrap();
    w.show().unwrap();
    let app = App::get(&w);
    let dir = std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../target/site");
    std::fs::create_dir_all(&dir).unwrap();
    w.window().dispatch_event(WindowEvent::ScaleFactorChanged { scale_factor: 2.0 });
    let (width, height) = (2080, 1360);
    let shot = |name: &str| {
        for (accent, colour) in [(0, "lavanda"), (2, "turquesa")] {
            Theme::get(&w).set_choice(accent);
            target.set_size(PhysicalSize::new(width, height));
            let mut buf = vec![Rgb8Pixel::default(); (width * height) as usize];
            for _ in 0..2 {
                slint::platform::update_timers_and_animations();
                target.request_redraw();
                target.draw_if_needed(|r| {
                    r.render(&mut buf, width as usize);
                });
                std::thread::sleep(Duration::from_millis(400));
            }
            let mut out = format!("P6\n{width} {height}\n255\n").into_bytes();
            out.extend(buf.iter().flat_map(|p| [p.r, p.g, p.b]));
            std::fs::write(dir.join(format!("{name}-{colour}.ppm")), out).unwrap();
        }
    };
    view::set_language("pt");
    app.set_targets(list(&["O jogo à frente"]));
    app.set_mics(list(&["Padrão do Windows"]));
    app.set_encoders(list(&["H.264 · Placa de vídeo"]));
    app.set_estimate("≈ 75 MB/min".into());
    app.set_heights(list(&["Igual ao jogo", "1440p", "1080p"]));
    app.set_rates(list(&["30 fps", "60 fps"]));
    app.set_lengths(list(&["15 s", "30 s", "1 min"]));
    app.set_name_sample("Meu jogo 2026-12-26 21-14-05.mp4".into());
    let mut cfg = view::to_ui(&Config { folder: "C:\\Users\\voce\\Videos\\Lume".into(), ..Default::default() }, &[Target::Foreground], &[String::new()]);
    cfg.replay = true;
    cfg.mic = true;
    app.set_cfg(cfg.clone());
    app.set_phase(Phase::Recording);
    app.set_watching(true);
    app.set_clock("12:47".into());
    app.set_subject("Meu jogo".into());
    app.set_replay_ready("00:30".into());
    app.set_desktop_level(0.62);
    app.set_mic_level(0.35);
    shot("pc-gravando");
    app.set_disk("212 GB".into());
    app.set_clips(ModelRc::new(VecModel::from_iter([("Meu jogo 2026-12-26 21-14-05 Replay", "38 MB", true), ("Meu jogo 2026-12-26 20-02-40", "2,1 GB", false), ("Meu jogo 2026-12-25 22-48-19 Replay", "36 MB", true), ("Tela 2026-12-25 18-30-11", "310 MB", false)].map(|(n, d, r)| Clip { name: n.into(), detail: d.into(), replay: r }))));
    w.set_page(1);
    shot("pc-gravacoes");
    w.set_page(2);
    cfg.advanced = true;
    app.set_cfg(cfg);
    w.set_section(1);
    shot("pc-codificador");
}
