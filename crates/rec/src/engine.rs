//! Liga captura, encoder, áudio e arquivo.
//!
//! Threads: captura (dona do ritmo), encoder, uma por fonte de áudio, mixagem e destino (arquivo +
//! replay). Todas as filas têm limite; quando algo não acompanha, a captura descarta o quadro e
//! conta, em vez de acumular memória.

use crate::{
    audio::{Kind, Mixer, Source},
    capture::{Capture, Subject},
    encoder::{Encoder, Msg},
    gpu::{Converter, Gpu, Slot},
    sys,
};
use anyhow::{anyhow, Context, Result};
use lume_core::{
    config::*, mp4::Track, proto::*, recording::Recording, replay::Replay, Packet, TICKS,
};
use std::{
    fs::{self, File},
    io::{BufWriter, Write},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering::Relaxed},
        mpsc::{channel, sync_channel, Receiver, RecvTimeoutError, Sender, SyncSender},
        Arc,
    },
    thread,
    time::Duration,
};

/// Contadores e sinais entre threads.
pub struct Shared {
    /// Instante zero da sessão.
    pub t0: i64,
    pub quit: AtomicBool,
    /// Ninguém quer vídeo agora: a captura para de dar trabalho à placa.
    pub idle: AtomicBool,
    pub frames: AtomicU64,
    pub repeated: AtomicU64,
    pub dropped: AtomicU64,
    /// Ticks.
    pub latency: AtomicU64,
}

pub enum SinkMsg {
    VideoConfig(Vec<u8>),
    Packet(Packet),
    Command(Command),
}

/// Uma linha JSON por evento. `println!` entraria em pânico se o app já tiver morrido.
pub fn emit(e: &Event) {
    let mut o = std::io::stdout().lock();
    let _ = writeln!(o, "{}", serde_json::to_string(e).unwrap());
    let _ = o.flush();
}
pub fn warn(code: &str, detail: impl ToString) {
    emit(&Event::Warning {
        code: code.into(),
        detail: detail.to_string(),
    });
}

/// Pulo de relógio que só acontece quando o PC dorme.
pub const ASLEEP: i64 = 15 * TICKS;

/// `app`: processo cujo som (avisos do Lume) não entra na gravação.
pub fn run(c: Config, commands: Receiver<Command>, app: u32) -> Result<()> {
    let subject = Subject::resolve(c.target)?;
    let gpu = Arc::new(Gpu::for_monitor(subject.monitor.handle)?);
    let (sw, sh) = subject.size();
    let size = c.output_size(sw, sh);
    let encoder = Encoder::open(&gpu, &c, size)?;
    sys::set_priority(c.priority, encoder.hardware);
    if !encoder.hardware && !c.software {
        warn("software_encoder", &gpu.name);
    }
    if c.codec.is_some_and(|k| k != encoder.codec) {
        warn("codec_fallback", format!("{:?}", encoder.codec));
    }
    let shared = Arc::new(Shared {
        t0: sys::now(),
        quit: false.into(),
        idle: false.into(),
        frames: 0.into(),
        repeated: 0.into(),
        dropped: 0.into(),
        latency: 0.into(),
    });

    let open = |kind: Kind, code: &str| {
        Source::start(kind, 0, shared.clone())
            .map_err(|e| warn(code, format!("{e:#}")))
            .ok()
    };
    let everything = || {
        Source::start(Kind::AllExcept(app), 0, shared.clone())
            .ok()
            .or_else(|| open(Kind::System, "desktop_audio"))
    };
    let pid = subject.hwnd.map(sys::pid_of).filter(|p| *p != 0);
    let desktop = match (c.desktop, pid) {
        (Desktop::Off, _) => None,
        (Desktop::Game, Some(p)) => {
            open(Kind::Process(p), "game_audio").or_else(everything)
        }
        _ => everything(),
    };
    let mic = if c.mic {
        Source::start(Kind::Mic(c.mic_device.clone()), c.mic_gate, shared.clone())
            .map_err(|e| warn("mic", format!("{e:#}")))
            .ok()
    } else {
        None
    };
    let bind = encoder.bind;
    let variable = match c.timing {
        Timing::Auto => !encoder.hardware,
        t => t == Timing::Variable,
    };
    let (mixer, audio_tracks) = Mixer::new(desktop.clone(), mic.clone(), &c)?;

    let backends = subject.backends(&c);
    let (capture, used) = open_capture(&backends, &gpu, &subject, &c)?;
    emit(&Event::Ready {
        target: subject.name.clone(),
        backend: capture.name().into(),
        encoder: encoder.name.clone(),
        codec: encoder.codec,
        hardware: encoder.hardware,
        width: size.0,
        height: size.1,
        fps: c.fps,
        bitrate: encoder.bitrate,
        desktop_audio: desktop.is_some(),
        mic: mic.is_some(),
    });

    let (enc_tx, enc_rx) = channel::<Msg>();
    // ~10 s de pacotes: absorve um engasgo do disco sem crescer sem limite.
    let (sink_tx, sink_rx) = sync_channel::<SinkMsg>(2048);
    let video = Track::Video {
        codec: encoder.codec,
        width: size.0,
        height: size.1,
        fps: c.fps,
        config: vec![],
    };
    let mut tracks = vec![video];
    tracks.extend(audio_tracks);
    let (fail_tx, fail_rx) = channel::<anyhow::Error>();

    let sink = Sink {
        config: c.clone(),
        name: subject.name.clone(),
        tracks,
        configured: false,
        replay: (c.replay_secs > 0)
            .then(|| Replay::new(c.replay_secs, c.replay_mb as usize * 1_000_000)),
        file: None,
        tails: vec![],
        earlier: (0, 0),
        size,
        video_bytes: 0,
        cpu: (sys::now(), sys::cpu_ms()),
        stopping: None,
        saving: None,
        encoder: enc_tx.clone(),
        shared: shared.clone(),
        desktop,
        mic,
        last_fresh: 0,
        ticks: 0,
        want_record: false,
        writers: vec![],
    };
    let sink_thread = thread::Builder::new()
        .name("destino".into())
        .spawn(move || sink.run(sink_rx))?;

    let spawn = |name: &str, f: Box<dyn FnOnce() -> Result<()> + Send>| {
        let fail = fail_tx.clone();
        thread::Builder::new().name(name.into()).spawn(move || {
            crate::com_init();
            if let Err(e) = f() {
                let _ = fail.send(e);
            }
        })
    };
    {
        let (gpu, tx, sink, shared) =
            (gpu.clone(), enc_tx.clone(), sink_tx.clone(), shared.clone());
        let c = c.clone();
        spawn(
            "encoder",
            Box::new(move || encoder.run_or_cpu(&gpu, &c, tx, &enc_rx, sink, &shared)),
        )?;
    }
    if !mixer.is_empty() {
        let (sink, shared) = (sink_tx.clone(), shared.clone());
        spawn("mixagem", Box::new(move || mixer.run(sink, &shared)))?;
    }
    {
        let (tx, shared) = (enc_tx.clone(), shared.clone());
        let rest: Vec<Backend> = backends.into_iter().filter(|b| *b != used).collect();
        let c = c.clone();
        let pacer = Pacer {
            capture,
            gpu,
            subject,
            c,
            rest,
            size,
            bind,
            variable,
        };
        spawn("captura", Box::new(move || pacer.run(tx, &shared)))?;
    }

    // Repassa comandos até o app mandar sair, sumir (stdin fechado) ou algo falhar.
    let mut failure = None;
    loop {
        match commands.recv_timeout(Duration::from_millis(100)) {
            Ok(Command::Quit) | Err(RecvTimeoutError::Disconnected) => break,
            Ok(cmd) => sink_tx
                .send(SinkMsg::Command(cmd))
                .map_err(|_| anyhow!("destino encerrado"))?,
            Err(RecvTimeoutError::Timeout) => {}
        }
        if let Ok(e) = fail_rx.try_recv() {
            failure = Some(e);
            break;
        }
    }
    // Primeiro salva o arquivo, com captura e áudio ainda vivos; só depois desmonta o resto.
    let _ = sink_tx.send(SinkMsg::Command(Command::Quit));
    let _ = sink_thread.join();
    shared.quit.store(true, Relaxed);
    let _ = enc_tx.send(Msg::Quit);
    thread::sleep(Duration::from_millis(50));
    failure.map_or(Ok(()), Err)
}

fn open_capture(
    order: &[Backend],
    gpu: &Gpu,
    s: &Subject,
    c: &Config,
) -> Result<(Capture, Backend)> {
    let mut errors = vec![];
    for &b in order {
        match Capture::open(b, gpu, s, c) {
            Ok(cap) => return Ok((cap, b)),
            Err(e) => errors.push(format!("{b:?}: {e:#}")),
        }
    }
    Err(anyhow!(
        "não foi possível capturar a tela. {}",
        errors.join("; ")
    ))
}

/// Ritmo constante: a cada tique usa o quadro mais novo, ou repete o anterior.
struct Pacer {
    capture: Capture,
    gpu: Arc<Gpu>,
    subject: Subject,
    c: Config,
    rest: Vec<Backend>,
    size: (u32, u32),
    bind: u32,
    /// Não manda quadros repetidos ao encoder.
    variable: bool,
}
// SAFETY: os objetos COM são livres de thread e pertencem só à thread de captura depois do envio.
unsafe impl Send for Pacer {}

impl Pacer {
    fn run(mut self, tx: Sender<Msg>, shared: &Shared) -> Result<()> {
        let mut conv = Converter::new(&self.gpu, self.size.0, self.size.1, self.bind)?;
        let timer = sys::Timer::new()?;
        let fps = self.c.fps as i64;
        let start = sys::now();
        let mut tick = (start - shared.t0) * fps / TICKS;
        let mut current: Option<Arc<Slot>> = None;
        let mut sent = 0;
        while !shared.quit.load(Relaxed) {
            tick += 1;
            timer.sleep_until(shared.t0 + tick * TICKS / fps);
            let at = sys::now();
            let real = (at - shared.t0) * fps / TICKS;
            if at - (shared.t0 + tick * TICKS / fps) > ASLEEP {
                // O PC dormiu. Fecha aqui: horas de silêncio no arquivo não servem a ninguém.
                return Err(anyhow!("suspended"));
            }
            if tick % fps == 0 && self.gpu.lost() {
                return Err(anyhow!("gpu_lost"));
            }
            if real > tick {
                // Acordamos tarde (PC sobrecarregado): pula os tiques perdidos, sem rajada.
                shared.dropped.fetch_add((real - tick) as u64, Relaxed);
                tick = real;
            }
            if self.subject.gone() || self.capture.closed() {
                return Err(anyhow!("window_closed"));
            }
            if self.capture.moved() {
                let (cap, _) = open_capture(&[Backend::Wgc], &self.gpu, &self.subject, &self.c)?;
                warn("capture_fallback", cap.name());
                self.capture = cap;
            }
            if shared.idle.load(Relaxed) {
                continue;
            }
            let Some(slot) = conv.free_slot(&self.gpu) else {
                shared.dropped.fetch_add(1, Relaxed);
                continue;
            };
            let gpu = &self.gpu;
            let fresh = self
                .capture
                .grab(gpu, &mut |tex, crop| conv.draw(gpu, tex, crop, &slot))
                .context("captura")?;
            if fresh {
                current = Some(slot);
            } else if current.is_some() {
                shared.repeated.fetch_add(1, Relaxed);
            }
            if let Some(s) = &current {
                shared.frames.fetch_add(1, Relaxed);
                // Tela parada ainda manda 10 por segundo: mantém o relógio e os quadros-chave.
                if self.variable && !fresh && tick - sent < fps / 10 {
                    continue;
                }
                sent = tick;
                tx.send(Msg::Frame {
                    slot: s.clone(),
                    pts: tick * TICKS / fps,
                    at,
                })?;
            } else if at - start > 3 * TICKS {
                // Nada em 3 s: este método não enxerga o alvo. Tenta o outro uma vez.
                if self.rest.is_empty() {
                    return Err(anyhow!("no_frames"));
                }
                let (cap, used) = open_capture(&self.rest, gpu, &self.subject, &self.c)?;
                warn("capture_fallback", cap.name());
                self.rest.retain(|b| *b != used);
                self.capture = cap;
                return self.run(tx, shared);
            }
        }
        Ok(())
    }
}

struct Open {
    rec: Recording<BufWriter<File>>,
    path: PathBuf,
    /// Pede que o Windows leve o arquivo ao disco.
    sync: SyncSender<()>,
    /// Contadores no início, para o relatório falar só deste arquivo.
    before: Health,
}

/// Destino dos pacotes: um arquivo em gravação e/ou o buffer de replay.
struct Sink {
    config: Config,
    name: String,
    tracks: Vec<Track>,
    configured: bool,
    replay: Option<Replay>,
    file: Option<Open>,
    /// Partes já cortadas, só esperando o fim do áudio delas.
    tails: Vec<(Open, i64)>,
    /// Duração e bytes das partes já fechadas desta gravação.
    earlier: (i64, u64),
    size: (u32, u32),
    /// Vídeo recebido desde a última medição.
    video_bytes: u64,
    /// Relógio e CPU do gravador na última medição.
    cpu: (i64, f64),
    /// Prazo para o áudio alcançar o vídeo antes de fechar o arquivo.
    stopping: Option<i64>,
    /// Idem, antes de salvar o replay.
    saving: Option<i64>,
    encoder: Sender<Msg>,
    shared: Arc<Shared>,
    desktop: Option<Arc<Source>>,
    mic: Option<Arc<Source>>,
    last_fresh: u64,
    /// Segundos desde o início da sessão.
    ticks: u32,
    /// Pedido de gravação à espera do primeiro quadro do encoder.
    want_record: bool,
    writers: Vec<thread::JoinHandle<()>>,
}

const AUDIO_GRACE: i64 = TICKS * 6 / 10;

impl Sink {
    fn run(mut self, rx: Receiver<SinkMsg>) {
        let mut next_stats = sys::now() + TICKS;
        let mut quit = false;
        loop {
            let msg = rx.recv_timeout(Duration::from_millis(50));
            let r = match msg {
                Ok(SinkMsg::Packet(p)) => self.packet(p),
                Ok(SinkMsg::VideoConfig(v)) => {
                    if let Track::Video { config, .. } = &mut self.tracks[0] {
                        *config = v;
                    }
                    self.configured = true;
                    Ok(())
                }
                Ok(SinkMsg::Command(Command::Quit)) => {
                    quit = true;
                    self.stop();
                    Ok(())
                }
                Ok(SinkMsg::Command(c)) => self.command(c),
                Err(RecvTimeoutError::Timeout) => Ok(()),
                Err(RecvTimeoutError::Disconnected) => return,
            };
            let r = r.and_then(|_| {
                if self.want_record && self.configured && !quit {
                    self.start()
                } else {
                    Ok(())
                }
            });
            if let Err(e) = r {
                self.want_record = false;
                // Disco cheio, pendrive removido: fecha o que der e avisa. O replay continua.
                warn("write_failed", format!("{e:#}"));
                self.close();
            }
            self.shared.idle.store(self.idle(), Relaxed);
            let now = sys::now();
            if self.stopping.is_some_and(|t| {
                now >= t || self.file.as_ref().is_none_or(|f| f.rec.audio_caught_up())
            }) {
                self.close();
            }
            let (done, wait): (Vec<_>, Vec<_>) = std::mem::take(&mut self.tails)
                .into_iter()
                .partition(|(f, t)| now >= *t || f.rec.audio_caught_up());
            self.tails = wait;
            for (f, _) in done {
                self.finish_file(f, true);
            }
            if self.saving.is_some_and(|t| now >= t) {
                self.saving = None;
                self.save_replay();
            }
            if quit && self.file.is_none() && self.tails.is_empty() && self.saving.is_none() {
                for w in self.writers.drain(..) {
                    let _ = w.join();
                }
                return;
            }
            if now >= next_stats {
                next_stats = now + TICKS;
                self.stats();
            }
        }
    }

    /// Pausado e sem replay, ou sem nada a gravar. Antes do primeiro quadro não vale: é dele que
    /// saem os parâmetros do vídeo.
    fn idle(&self) -> bool {
        self.configured
            && !self.want_record
            && self.replay.is_none()
            && self.file.as_ref().is_none_or(|f| f.rec.paused() && f.rec.started())
    }

    fn packet(&mut self, p: Packet) -> Result<()> {
        if p.track == 0 {
            self.video_bytes += p.data.len() as u64;
        }
        let limit = self.config.split_secs as i64 * TICKS;
        let full = |f: &Open| limit > 0 && !f.rec.paused() && f.rec.duration() >= limit;
        if p.track == 0 && p.key && self.stopping.is_none() && self.file.as_ref().is_some_and(full) {
            // A parte nova começa exatamente neste quadro: nada se perde entre as duas.
            let mut old = self.file.take().unwrap();
            old.rec.cut(p.pts);
            self.earlier.0 += old.rec.duration();
            self.earlier.1 += old.rec.bytes();
            if let Err(e) = self.start() {
                // Sem lugar para a próxima parte: esta vira a última.
                self.file = Some(old);
                return Err(e);
            }
            self.tails.push((old, sys::now() + AUDIO_GRACE));
        }
        for (f, _) in &mut self.tails {
            // Se o disco falhou, o arquivo atual vai acusar; aqui só chega o áudio que faltava.
            let _ = f.rec.push(&p);
        }
        let r = match &mut self.file {
            Some(f) => f.rec.push(&p),
            None => Ok(()),
        };
        // Mesmo que o disco falhe, o replay não pode perder o pacote.
        if let Some(r) = &mut self.replay {
            r.push(p);
        }
        Ok(r?)
    }

    fn command(&mut self, c: Command) -> Result<()> {
        match c {
            Command::Record => self.want_record = self.file.is_none(),
            Command::Stop => {
                self.want_record = false;
                self.stop();
            }
            Command::Pause => {
                if let Some(f) = self
                    .file
                    .as_mut()
                    .filter(|f| !f.rec.paused() && f.rec.started())
                {
                    f.rec.pause();
                    emit(&Event::Paused);
                }
            }
            Command::Resume => {
                if let Some(f) = self.file.as_mut().filter(|f| f.rec.paused()) {
                    f.rec.resume();
                    self.key();
                    emit(&Event::Resumed);
                }
            }
            Command::SaveReplay => {
                if self.replay.is_some() {
                    // O áudio do último instante ainda está na mixagem.
                    self.saving.get_or_insert(sys::now() + AUDIO_GRACE);
                } else {
                    warn("replay_off", "");
                }
            }
            Command::MuteMic { on } => {
                if let Some(m) = &self.mic {
                    m.muted.store(on, Relaxed);
                }
            }
            _ => {}
        }
        Ok(())
    }

    fn key(&self) {
        let _ = self.encoder.send(Msg::Key);
    }

    fn start(&mut self) -> Result<()> {
        self.want_record = false;
        let path = self.new_path("")?;
        let out = File::create(&path).with_context(|| path.display().to_string())?;
        // Em outra thread, porque num HD isso demora. Limita o que uma queda de energia leva.
        let (sync, asked) = sync_channel::<()>(1);
        // Outro identificador do mesmo arquivo: no mesmo, a gravação esperaria a sincronia acabar.
        let copy = File::options().write(true).open(&path)?;
        thread::spawn(move || asked.iter().for_each(|_| drop(copy.sync_data())));
        let rec = Recording::new(
            BufWriter::with_capacity(1 << 20, out),
            self.tracks.clone(),
            self.config.fps,
        )?;
        self.file = Some(Open {
            rec,
            path: path.clone(),
            sync,
            before: self.health(),
        });
        sys::stay_awake(true);
        self.key();
        emit(&Event::Recording {
            path: path.display().to_string(),
        });
        Ok(())
    }

    /// Corta o vídeo agora; o arquivo fecha quando o áudio alcançar esse ponto.
    fn stop(&mut self) {
        if let Some(f) = &mut self.file {
            f.rec.pause();
            self.stopping.get_or_insert(sys::now() + AUDIO_GRACE);
        }
    }

    fn close(&mut self) {
        self.stopping = None;
        let Some(f) = self.file.take() else { return };
        self.earlier = (0, 0);
        sys::stay_awake(false);
        self.finish_file(f, false);
    }

    fn finish_file(&mut self, f: Open, part: bool) {
        if !f.rec.started() {
            // Parou antes do primeiro quadro: não deixa um arquivo vazio na pasta.
            drop(f.rec);
            let _ = fs::remove_file(&f.path);
            if !part {
                warn("empty_recording", "");
            }
            return;
        }
        let health = since(self.health(), &f.before);
        finish(f.rec, &f.path, false, part, health);
    }

    fn save_replay(&mut self) {
        let Some(packets) = self
            .replay
            .as_ref()
            .map(|r| r.snapshot())
            .filter(|p| self.configured && !p.is_empty())
        else {
            warn("replay_empty", "");
            return;
        };
        let path = match self.new_path(" Replay") {
            Ok(p) => p,
            Err(e) => return warn("replay_failed", format!("{e:#}")),
        };
        let (tracks, fps, health) = (self.tracks.clone(), self.config.fps, self.health());
        // Em outra thread: um HD lento não pode atrasar a gravação em curso.
        self.writers.retain(|w| !w.is_finished());
        self.writers.extend(
            thread::Builder::new()
                .name("replay".into())
                .spawn(move || {
                    let write = || -> Result<_> {
                        let out = BufWriter::with_capacity(1 << 20, File::create(&path)?);
                        let mut rec = Recording::new(out, tracks, fps)?;
                        for p in &packets {
                            rec.push(p)?;
                        }
                        rec.pause();
                        Ok(rec)
                    };
                    match write() {
                        Ok(rec) => finish(rec, &path, true, false, health),
                        Err(e) => warn("replay_failed", format!("{e:#}")),
                    }
                })
                .ok(),
        );
    }

    fn new_path(&self, suffix: &str) -> Result<PathBuf> {
        let mut dir = PathBuf::from(&self.config.folder);
        let game = safe_name(&self.name, 60).unwrap_or_else(|| "Tela".into());
        if self.config.game_folders {
            dir.push(&game);
        }
        fs::create_dir_all(&dir).with_context(|| dir.display().to_string())?;
        let (date, time) = sys::stamp();
        let base = self.config.file_name(&game, (&date, &time), self.size) + suffix;
        let free = |n: u32| {
            dir.join(if n == 0 {
                format!("{base}.mp4")
            } else {
                format!("{base} ({n}).mp4")
            })
        };
        Ok((0..).map(free).find(|p| !p.exists()).unwrap())
    }

    fn health(&self) -> Health {
        let s = &self.shared;
        let audio = [&self.desktop, &self.mic]
            .into_iter()
            .flatten()
            .map(|s| s.health());
        let (drift, gaps) = audio.fold((0f32, 0), |a, b| (a.0.max(b.0), a.1 + b.1));
        Health {
            frames: s.frames.load(Relaxed),
            repeated: s.repeated.load(Relaxed),
            dropped: s.dropped.load(Relaxed),
            max_latency_ms: s.latency.load(Relaxed) as f32 / 1e4,
            audio_drift_ms: drift,
            audio_gaps: gaps,
        }
    }

    fn stats(&mut self) {
        let health = self.health();
        let fresh = health.frames - health.repeated;
        let peak = |s: &Option<Arc<Source>>| s.as_ref().map_or(0.0, |s| s.take_peak().min(1.0));
        let (now, cpu) = (sys::now(), sys::cpu_ms());
        let wall = ((now - self.cpu.0) as f64 / 1e4).max(1.0);
        let used = (cpu - self.cpu.1) / wall / sys::cores() * 100.0;
        self.cpu = (now, cpu);
        let bitrate = (std::mem::take(&mut self.video_bytes) as f64 * 8000.0 / wall) as u64;
        emit(&Event::Stats(Stats {
            cpu: used as f32,
            memory_mb: sys::memory_mb(),
            bitrate,
            mic_muted: self.mic.as_ref().is_some_and(|m| m.muted.load(Relaxed)),
            recording_secs: self
                .file
                .as_ref()
                .map_or(0.0, |f| (self.earlier.0 + f.rec.duration()) as f64 / TICKS as f64),
            recording_bytes: self.file.as_ref().map_or(0, |f| self.earlier.1 + f.rec.bytes()),
            replay_secs: self.replay.as_ref().map_or(0.0, |r| {
                (r.covered() as f64 / TICKS as f64).min(self.config.replay_secs as f64)
            }),
            replay_bytes: self.replay.as_ref().map_or(0, |r| r.bytes() as u64),
            capture_fps: (fresh - self.last_fresh) as u32,
            desktop_peak: peak(&self.desktop),
            mic_peak: peak(&self.mic),
            health,
        }));
        self.last_fresh = fresh;
        self.ticks += 1;
        if let Some(f) = self.file.as_ref().filter(|_| self.ticks.is_multiple_of(10)) {
            let _ = f.sync.try_send(());
        }
        if self.file.is_some() && self.stopping.is_none() && self.config.min_free_gb > 0 {
            let low = sys::free_space(&self.config.folder)
                .is_some_and(|f| f < self.config.min_free_gb as u64 * 1_000_000_000);
            if low {
                warn("disk_low", self.config.min_free_gb);
                self.stop();
            }
        }
    }
}

fn since(mut now: Health, before: &Health) -> Health {
    now.frames -= before.frames;
    now.repeated -= before.repeated;
    now.dropped -= before.dropped;
    now.audio_gaps -= before.audio_gaps;
    now
}

fn finish(rec: Recording<BufWriter<File>>, path: &Path, replay: bool, part: bool, health: Health) {
    let done = rec
        .finish()
        .map_err(anyhow::Error::from)
        .and_then(|(w, dur)| {
            let f = w.into_inner().map_err(|e| anyhow!("{e}"))?;
            f.sync_all()?;
            Ok((dur, f.metadata()?.len()))
        });
    match done {
        Ok((dur, bytes)) => emit(&Event::Saved {
            path: path.display().to_string(),
            secs: dur as f64 / TICKS as f64,
            bytes,
            replay,
            health,
            part,
        }),
        // Os fragmentos já gravados continuam legíveis.
        Err(e) => warn(
            if replay { "replay_failed" } else { "finish_failed" },
            format!("{}: {e:#}", path.display()),
        ),
    }
}
