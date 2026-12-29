//! Máquina de estados do app: decide quando abrir, usar e fechar o gravador.
//! Não sabe nada de Windows nem de interface, então é testada em qualquer sistema.

use lume_core::{config::*, proto::*};

#[derive(Clone, Copy, PartialEq, Eq, Debug, Default)]
pub enum Phase {
    #[default]
    Idle,
    /// Contagem antes de gravar.
    Counting,
    Starting,
    Recording,
    Paused,
    Saving,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Cue {
    Start,
    Stop,
    Replay,
    Count,
    /// O replay ligou.
    Watch,
}

/// O que o controlador pede ao mundo de fora.
#[derive(Clone, PartialEq, Debug)]
pub enum Effect {
    /// Abre um gravador novo com esta configuração. Os eventos dele voltam com este número.
    Spawn(u64, Box<Config>),
    Send(Command),
    Notice { code: String, detail: String, bad: bool },
    Cue(Cue),
    /// A lista de gravações mudou.
    Library,
    /// O controlador mexeu na configuração.
    Config,
}

struct Session {
    id: u64,
    window: Option<isize>,
    replay: bool,
    /// Guardando a tela inteira porque ainda não apareceu um jogo.
    screen: bool,
    ready: bool,
    closing: bool,
}

#[derive(Default)]
pub struct Controller {
    pub cfg: Config,
    pub phase: Phase,
    pub stats: Stats,
    pub subject: String,
    pub engine: String,
    session: Option<Session>,
    next_id: u64,
    /// Jogo que o usuário mandou parar (ou que falhou): não reabre sozinho enquanto for o mesmo.
    skip: Option<isize>,
    /// Segundos de espera antes de tentar de novo depois de uma falha.
    cooldown: u32,
    dirty: bool,
    /// Última janela em tela cheia vista, e há quantos segundos ela não é a da sessão.
    game: Option<isize>,
    elsewhere: u32,
    /// Algo já deu errado nesta gravação: o aviso não pode sumir sob um "salva".
    trouble: bool,
    /// Arquivo sendo gravado agora.
    pub file: Option<String>,
    /// Segundos que faltam na contagem.
    pub count: u32,
    /// O usuário mandou ligar o replay e ainda não ouviu que ligou.
    asked: bool,
    /// Janela à frente agora, fora as do Lume; quem chama atualiza antes de gravar.
    pub front: Option<isize>,
    /// Falhas seguidas: a espera cresce, para não reabrir a cada meio minuto o que nunca vai abrir.
    strikes: u32,
    lived: u32,
}

impl Controller {
    pub fn new(cfg: Config) -> Self {
        Self { cfg, ..Default::default() }
    }
    pub fn watching(&self) -> bool {
        self.session.as_ref().is_some_and(|s| s.replay && s.ready && !s.closing)
    }

    fn open(&mut self, target: Target, out: &mut Vec<Effect>) {
        self.next_id += 1;
        self.dirty = false;
        self.stats = Stats::default();
        let window = if let Target::Window(h) = target { Some(h) } else { None };
        self.session = Some(Session { id: self.next_id, window, replay: self.cfg.replay_secs > 0, screen: false, ready: false, closing: false });
        out.push(Effect::Spawn(self.next_id, Box::new(Config { target, ..self.cfg.clone() })));
    }

    /// O replay sem um jogo em tela cheia à vista: a tela principal inteira, para já estar guardando
    /// quando a partida começar, em janela ou não.
    fn open_screen(&mut self, out: &mut Vec<Effect>) {
        self.open(Target::Monitor(0), out);
        self.session.as_mut().unwrap().screen = true;
    }

    fn close(&mut self, out: &mut Vec<Effect>) {
        if let Some(s) = self.session.as_mut().filter(|s| !s.closing) {
            s.closing = true;
            out.push(Effect::Send(Command::Quit));
        }
    }

    /// Há algo a acompanhar a cada segundo? Sem isto o app dorme de verdade.
    pub fn busy(&self) -> bool {
        self.phase != Phase::Idle || self.session.is_some() || self.cfg.auto_record || self.cfg.replay_secs > 0
    }

    pub fn toggle_mic(&mut self) -> Vec<Effect> {
        if !self.cfg.mic || !self.session.as_ref().is_some_and(|s| s.ready && !s.closing) {
            return vec![notice("mic_none", "", true)];
        }
        let on = !self.stats.mic_muted;
        self.stats.mic_muted = on;
        vec![Effect::Send(Command::MuteMic { on }), notice(if on { "mic_muted" } else { "mic_on" }, "", false)]
    }

    pub fn toggle_record(&mut self) -> Vec<Effect> {
        if self.phase == Phase::Counting {
            self.phase = Phase::Idle;
            return vec![];
        }
        if self.phase == Phase::Idle && self.cfg.countdown > 0 {
            self.phase = Phase::Counting;
            self.count = self.cfg.countdown;
            return vec![Effect::Cue(Cue::Count)];
        }
        self.record_now()
    }

    fn record_now(&mut self) -> Vec<Effect> {
        let mut out = vec![];
        match self.phase {
            Phase::Idle | Phase::Counting => {
                // Um gravador que já está saindo não serve: abre outro.
                // Um com ajustes velhos, ou guardando a tela à espera do jogo, também não.
                if self.dirty || self.session.as_ref().is_some_and(|s| s.screen) {
                    self.close(&mut out);
                }
                if self.session.as_ref().is_none_or(|s| s.closing) {
                    let target = match (self.cfg.target, self.front) {
                        (Target::Foreground, Some(h)) => Target::Window(h),
                        (t, _) => t,
                    };
                    self.open(target, &mut out);
                }
                self.phase = Phase::Starting;
                out.push(Effect::Send(Command::Record));
            }
            Phase::Recording | Phase::Paused => {
                self.phase = Phase::Saving;
                self.leave_alone();
                out.push(Effect::Send(Command::Stop));
            }
            Phase::Starting | Phase::Saving => {}
        }
        out
    }

    pub fn toggle_pause(&mut self) -> Vec<Effect> {
        match self.phase {
            Phase::Recording => vec![Effect::Send(Command::Pause)],
            Phase::Paused => vec![Effect::Send(Command::Resume)],
            _ => vec![],
        }
    }

    /// Um botão só: desligado, liga o replay sem gravar; ligado, salva.
    pub fn save_replay(&mut self) -> Vec<Effect> {
        if self.watching() {
            return vec![Effect::Send(Command::SaveReplay)];
        }
        if self.session.as_ref().is_some_and(|s| s.replay && !s.closing) {
            // Ainda abrindo.
            return vec![];
        }
        if self.phase != Phase::Idle {
            return vec![notice("replay_off", "", true)];
        }
        self.strikes = 0;
        let mut out = vec![];
        self.close(&mut out);
        if self.cfg.replay_secs == 0 {
            self.cfg.replay_secs = self.cfg.replay_last.max(15);
            out.push(Effect::Config);
        }
        self.cooldown = 0;
        match self.cfg.target {
            Target::Foreground => self.open_screen(&mut out),
            t => self.open(t, &mut out),
        }
        self.asked = true;
        out
    }

    /// Desliga o replay. Se há uma gravação, ela segue até o usuário parar.
    pub fn stop_replay(&mut self) -> Vec<Effect> {
        let mut out = vec![];
        self.configure(Config { replay_secs: 0, ..self.cfg.clone() });
        if self.phase == Phase::Idle {
            self.close(&mut out);
        }
        out.extend([Effect::Config, notice("replay_stopped", "", false)]);
        out
    }

    pub fn configure(&mut self, cfg: Config) {
        self.dirty |= self.session.is_some();
        self.cooldown = 0;
        // Ligou a chave: o próximo segundo abre o replay, e o usuário fica sabendo.
        self.strikes = 0;
        self.asked = cfg.replay_secs > 0 && (self.asked || self.cfg.replay_secs == 0 && self.phase == Phase::Idle);
        self.cfg = cfg;
    }

    /// Uma vez por segundo. `game` é a janela em tela cheia à frente agora.
    pub fn tick(&mut self, game: Option<isize>) -> Vec<Effect> {
        let mut out = vec![];
        self.cooldown = self.cooldown.saturating_sub(1);
        self.game = game.or(self.game);
        if game.is_some() && self.skip.is_some() && game != self.skip {
            self.skip = None;
        }
        if self.phase == Phase::Counting {
            self.count = self.count.saturating_sub(1);
            return if self.count == 0 { self.record_now() } else { vec![Effect::Cue(Cue::Count)] };
        }
        if self.phase != Phase::Idle {
            return out;
        }
        if self.session.is_some() {
            // Ajustes novos só valem reabrindo; nunca no meio de uma gravação.
            // E o replay acompanha o jogador quando ele troca de jogo.
            let known = self.session.as_ref().filter(|s| s.window.is_some() || s.screen);
            let other = self.cfg.target == Target::Foreground && game.is_some() && known.is_some_and(|s| s.window != game);
            self.elsewhere = if other { self.elsewhere + 1 } else { 0 };
            if self.dirty || self.elsewhere >= 3 {
                self.close(&mut out);
            }
            return out;
        }
        let replay = self.cfg.replay_secs > 0;
        if self.cooldown > 0 || !(replay || self.cfg.auto_record) {
            return out;
        }
        match self.cfg.target {
            Target::Foreground => {
                if let Some(h) = game.filter(|h| self.skip != Some(*h) || replay) {
                    self.open(Target::Window(h), &mut out);
                    if self.cfg.auto_record && self.skip != Some(h) {
                        self.phase = Phase::Starting;
                        out.push(Effect::Send(Command::Record));
                    }
                } else if replay {
                    self.open_screen(&mut out);
                }
            }
            // Alvo escolhido à mão: o replay fica sempre ligado nele.
            t if replay => self.open(t, &mut out),
            _ => {}
        }
        out
    }

    pub fn event(&mut self, id: u64, e: Event) -> Vec<Effect> {
        let mut out = vec![];
        if self.session.as_ref().map(|s| s.id) != Some(id) {
            // Um gravador anterior terminando de salvar: só interessa o arquivo.
            if let Event::Saved { .. } = e {
                out.push(Effect::Library);
            }
            return out;
        }
        match e {
            Event::Ready { target, backend, encoder, width, height, fps, .. } => {
                self.session.as_mut().unwrap().ready = true;
                self.subject = target;
                self.engine = format!("{width}×{height} · {fps} fps · {encoder} · {backend}");
                if std::mem::take(&mut self.asked) {
                    out.extend([notice("replay_on", "", false), Effect::Cue(Cue::Watch)]);
                }
            }
            Event::Recording { path } => {
                self.file = Some(path);
                if self.phase == Phase::Recording {
                    // A gravação só passou para a próxima parte.
                    return out;
                }
                self.trouble = false;
                self.phase = Phase::Recording;
                out.push(Effect::Cue(Cue::Start));
            }
            Event::Paused => self.phase = Phase::Paused,
            Event::Resumed => self.phase = Phase::Recording,
            Event::Stats(s) => {
                self.stats = s;
                self.lived += 1;
                if self.lived > 60 {
                    self.strikes = 0;
                }
            }
            Event::Saved { part: true, .. } => out.push(Effect::Library),
            Event::Saved { replay, health, .. } => {
                out.push(Effect::Library);
                let lost = health.dropped > health.frames / 100;
                match (replay, lost) {
                    (true, _) => out.push(notice("replay_saved", "", false)),
                    _ if self.trouble => {}
                    (false, true) => out.push(notice("dropped", &health.dropped.to_string(), true)),
                    (false, false) => out.push(notice("saved", "", false)),
                }
                out.push(Effect::Cue(if replay { Cue::Replay } else { Cue::Stop }));
                if !replay {
                    self.recording_over(&mut out);
                }
            }
            Event::Warning { code, detail } => {
                match code.as_str() {
                    "empty_recording" | "finish_failed" => {
                        self.failed();
                        self.recording_over(&mut out);
                    }
                    "write_failed" => {
                        self.trouble = true;
                        self.failed();
                        if self.phase == Phase::Starting {
                            self.recording_over(&mut out);
                        }
                    }
                    "disk_low" => {
                        self.trouble = true;
                        self.failed();
                        self.phase = Phase::Saving;
                    }
                    _ => {}
                }
                let bad = !matches!(code.as_str(), "capture_fallback" | "codec_fallback");
                out.push(notice(&code, &detail, bad));
            }
            Event::Fatal { code, detail } => {
                // O jogo fechou: fim normal da sessão, não é erro.
                if matches!(code.as_str(), "suspended" | "gpu_lost") && self.phase == Phase::Idle {
                    // Só o replay estava aberto: nada se perdeu, e ele volta sozinho.
                    self.cooldown = 3;
                } else if code != "window_closed" {
                    out.push(notice(&code, &detail, true));
                    self.failed();
                } else if matches!(self.cfg.target, Target::Window(_)) {
                    // A janela escolhida não volta com o mesmo número.
                    self.cfg.target = Target::Foreground;
                    out.push(Effect::Config);
                }
                self.over();
            }
        }
        out
    }

    /// O processo do gravador terminou.
    pub fn exited(&mut self, id: u64) -> Vec<Effect> {
        let Some(s) = self.session.as_ref().filter(|s| s.id == id) else { return vec![] };
        let expected = s.closing;
        self.over();
        if expected {
            return vec![];
        }
        self.wait();
        vec![notice("recorder_died", "", true), Effect::Library]
    }

    /// Não volta a gravar este jogo sozinho: o usuário parou, ou algo falhou e falharia de novo.
    fn leave_alone(&mut self) {
        self.skip = self.session.as_ref().and_then(|s| s.window).or(self.game);
    }

    fn failed(&mut self) {
        self.leave_alone();
        self.wait();
    }

    fn wait(&mut self) {
        self.cooldown = 30 << self.strikes.min(5);
        self.strikes += 1;
    }

    fn recording_over(&mut self, out: &mut Vec<Effect>) {
        self.phase = Phase::Idle;
        self.file = None;
        // Só um jogo em tela cheia segura o replay depois da gravação. Uma janela comum ficaria nele para
        // sempre, mesmo com o jogador já em outra; fechando, ele volta para a tela inteira.
        let keep = |s: &Session| s.replay && (self.cfg.target != Target::Foreground || s.window.is_some() && s.window == self.game);
        if !self.session.as_ref().is_some_and(keep) {
            self.close(out);
        }
    }

    fn over(&mut self) {
        self.asked = false;
        self.session = None;
        self.elsewhere = 0;
        self.lived = 0;
        self.file = None;
        self.phase = Phase::Idle;
        self.subject.clear();
        self.engine.clear();
        self.stats = Stats::default();
    }
}

fn notice(code: &str, detail: &str, bad: bool) -> Effect {
    Effect::Notice { code: code.into(), detail: detail.into(), bad }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ctl(f: impl FnOnce(&mut Config)) -> Controller {
        let mut c = Controller::default();
        f(&mut c.cfg);
        c
    }
    fn ready() -> Event {
        serde_json::from_str(r#"{"event":"ready","target":"Jogo","backend":"b","encoder":"e","codec":"h264","hardware":true,"width":1920,"height":1080,"fps":60,"bitrate":1,"desktop_audio":true,"mic":false}"#).unwrap()
    }
    fn saved(replay: bool, dropped: u64) -> Event {
        Event::Saved { path: "x".into(), secs: 1.0, bytes: 1, replay, part: false, health: Health { frames: 1000, dropped, ..Default::default() } }
    }
    fn rec() -> Event {
        Event::Recording { path: "x".into() }
    }
    fn spawned(e: &[Effect]) -> Option<Target> {
        e.iter().find_map(|e| if let Effect::Spawn(_, c) = e { Some(c.target) } else { None })
    }
    fn sent(e: &[Effect], c: Command) -> bool {
        e.contains(&Effect::Send(c))
    }

    #[test]
    fn manual_recording_opens_and_closes_the_recorder() {
        let mut c = ctl(|_| {});
        let e = c.toggle_record();
        assert!(spawned(&e) == Some(Target::Foreground) && sent(&e, Command::Record));
        assert!(c.toggle_record().is_empty(), "clique duplo no início não faz nada");
        c.event(1, ready());
        c.event(1, rec());
        assert_eq!(c.phase, Phase::Recording);
        assert!(sent(&c.toggle_record(), Command::Stop));
        let e = c.event(1, saved(false, 0));
        assert!(sent(&e, Command::Quit) && e.contains(&Effect::Cue(Cue::Stop)));
        assert!(c.exited(1).is_empty() && c.phase == Phase::Idle);
        assert!(c.tick(Some(7)).is_empty(), "sem replay nem gravação automática, nada abre sozinho");
    }

    #[test]
    fn recording_again_while_the_old_recorder_leaves() {
        let mut c = ctl(|_| {});
        c.toggle_record();
        c.event(1, rec());
        c.toggle_record();
        c.event(1, saved(false, 0));
        let e = c.toggle_record();
        assert!(matches!(e[0], Effect::Spawn(2, _)));
        assert!(c.exited(1).is_empty(), "a saída do antigo não derruba o novo");
        assert_eq!(c.phase, Phase::Starting);
    }

    #[test]
    fn replay_survives_the_recording_of_a_fullscreen_game() {
        let mut c = ctl(|c| c.replay_secs = 30);
        assert_eq!(spawned(&c.tick(Some(7))), Some(Target::Window(7)));
        assert!(!c.watching());
        c.event(1, ready());
        assert!(c.watching() && sent(&c.save_replay(), Command::SaveReplay));
        assert!(spawned(&c.toggle_record()).is_none(), "grava com o mesmo processo");
        c.event(1, rec());
        c.event(1, saved(true, 0));
        assert_eq!(c.phase, Phase::Recording, "salvar replay não encerra a gravação");
        c.toggle_record();
        assert!(!sent(&c.event(1, saved(false, 0)), Command::Quit));
        assert!(c.watching());
        assert!(c.event(1, Event::Fatal { code: "window_closed".into(), detail: "".into() }).is_empty());
        assert_eq!(spawned(&c.tick(Some(8))), Some(Target::Window(8)));
    }

    const SCREEN: Option<Target> = Some(Target::Monitor(0));

    #[test]
    fn replay_turns_on_by_itself_without_recording() {
        // Pela chave da janela, sem jogo nenhum aberto.
        let mut c = ctl(|_| {});
        c.configure(Config { replay_secs: 30, ..c.cfg.clone() });
        let e = c.tick(None);
        assert!(spawned(&e) == SCREEN && !sent(&e, Command::Record));
        assert!(c.event(1, ready()).contains(&Effect::Cue(Cue::Watch)), "avisa quando ligou de verdade");
        assert_eq!((c.phase, c.watching()), (Phase::Idle, true));
        assert!((0..99).all(|_| c.tick(None).is_empty()), "e fica ligado");
        assert!(sent(&c.save_replay(), Command::SaveReplay));
        // Ao abrir o programa com a chave já ligada: igual, mas sem som.
        let mut c = ctl(|c| c.replay_secs = 30);
        assert_eq!(spawned(&c.tick(None)), SCREEN);
        assert!(c.event(1, ready()).is_empty());
        // Apareceu um jogo em tela cheia: passa a ser ele. Fechou: volta para a tela.
        let e: Vec<_> = (0..3).flat_map(|_| c.tick(Some(8))).collect();
        assert!(sent(&e, Command::Quit));
        c.exited(1);
        assert_eq!(spawned(&c.tick(Some(8))), Some(Target::Window(8)));
        c.event(2, Event::Fatal { code: "window_closed".into(), detail: "".into() });
        assert_eq!(spawned(&c.tick(None)), SCREEN);
    }

    #[test]
    fn the_replay_button_turns_on_then_saves() {
        let mut c = ctl(|_| {});
        let e = c.save_replay();
        assert!(spawned(&e) == SCREEN && e.contains(&Effect::Config) && c.cfg.replay_secs == 30);
        assert!(c.save_replay().is_empty(), "o segundo toque, ainda abrindo, não abre outro");
        c.event(1, ready());
        assert!(sent(&c.save_replay(), Command::SaveReplay));
        let e = c.stop_replay();
        assert!(sent(&e, Command::Quit) && e.contains(&Effect::Config) && c.cfg.replay_secs == 0);
        c.exited(1);
        assert!(c.tick(Some(8)).is_empty() && !c.busy(), "desligado fica desligado");
    }

    #[test]
    fn recording_a_window_leaves_the_screen_and_the_replay_comes_back() {
        let mut c = ctl(|c| c.replay_secs = 30);
        c.tick(None);
        c.event(1, ready());
        c.front = Some(5);
        let e = c.toggle_record();
        assert!(sent(&e, Command::Quit) && spawned(&e) == Some(Target::Window(5)) && sent(&e, Command::Record), "grava só o jogo");
        c.event(2, rec());
        c.toggle_record();
        assert!(sent(&c.event(2, saved(false, 0)), Command::Quit));
        c.exited(2);
        assert_eq!(spawned(&c.tick(None)), SCREEN);
    }

    #[test]
    fn a_replay_that_cannot_open_waits_longer_each_time() {
        let mut c = ctl(|c| c.replay_secs = 30);
        let mut waits = vec![];
        for id in 1..=8 {
            waits.push((0..).take_while(|_| c.tick(None).is_empty()).count());
            c.event(id, Event::Fatal { code: "engine".into(), detail: "".into() });
        }
        assert_eq!(waits, [0, 29, 59, 119, 239, 479, 959, 959]);
        assert!(spawned(&c.save_replay()).is_some(), "o pedido do usuário tenta na hora");
        // Dormir com o replay ligado não é falha.
        let e = c.event(9, Event::Fatal { code: "suspended".into(), detail: "".into() });
        assert!(e.is_empty() && (0..3).any(|_| spawned(&c.tick(None)).is_some()));
    }

    #[test]
    fn turning_replay_off_does_not_touch_the_recording() {
        let mut c = ctl(|_| {});
        c.toggle_record();
        c.event(1, ready());
        c.event(1, rec());
        assert!(matches!(&c.save_replay()[..], [Effect::Notice { code, .. }] if code == "replay_off"));
        let mut c = ctl(|c| c.replay_secs = 30);
        c.toggle_record();
        c.event(1, ready());
        c.event(1, rec());
        assert!(!sent(&c.stop_replay(), Command::Quit) && c.phase == Phase::Recording);
        c.toggle_record();
        assert!(sent(&c.event(1, saved(false, 0)), Command::Quit));
    }

    #[test]
    fn auto_record_respects_a_manual_stop() {
        let mut c = ctl(|c| c.auto_record = true);
        assert!(sent(&c.tick(Some(7)), Command::Record));
        c.event(1, rec());
        c.toggle_record();
        c.event(1, saved(false, 0));
        c.exited(1);
        assert!(c.tick(Some(7)).is_empty(), "o mesmo jogo não volta a gravar sozinho");
        assert!(c.tick(None).is_empty() && c.tick(Some(7)).is_empty(), "nem depois de um Alt+Tab");
        assert!(spawned(&c.tick(Some(9))).is_some());
    }

    #[test]
    fn settings_apply_only_between_recordings() {
        let mut c = ctl(|c| c.replay_secs = 30);
        c.tick(Some(7));
        c.event(1, ready());
        c.toggle_record();
        c.event(1, rec());
        c.configure(Config { replay_secs: 60, ..c.cfg.clone() });
        assert!(c.tick(Some(7)).is_empty());
        c.toggle_record();
        c.event(1, saved(false, 0));
        assert!(sent(&c.tick(Some(7)), Command::Quit));
        c.exited(1);
        assert!(spawned(&c.tick(Some(7))).is_some());
    }

    #[test]
    fn failures_are_reported_and_do_not_loop() {
        let mut c = ctl(|c| c.replay_secs = 30);
        c.tick(Some(7));
        let e = c.event(1, Event::Fatal { code: "engine".into(), detail: "driver".into() });
        assert!(matches!(&e[0], Effect::Notice { bad: true, .. }));
        assert!((0..20).all(|_| c.tick(Some(7)).is_empty()), "não reabre em laço");
        c.toggle_record();
        c.event(2, rec());
        let e = c.exited(2);
        assert!(matches!(&e[0], Effect::Notice { code, .. } if code == "recorder_died"));
        assert_eq!(c.phase, Phase::Idle);
        c.toggle_record();
        c.event(3, Event::Warning { code: "write_failed".into(), detail: "".into() });
        assert_eq!(c.phase, Phase::Idle, "pasta inválida não deixa o botão preso");
    }

    #[test]
    fn automatic_stops_do_not_restart_by_themselves() {
        for code in ["disk_low", "write_failed"] {
            let mut c = ctl(|c| c.auto_record = true);
            assert!(spawned(&c.tick(Some(7))).is_some());
            c.event(1, rec());
            c.event(1, Event::Warning { code: code.into(), detail: "".into() });
            let e = c.event(1, saved(false, 0));
            assert!(!e.iter().any(|e| matches!(e, Effect::Notice { .. })), "o motivo da parada continua visível");
            c.exited(1);
            assert!((0..60).all(|_| c.tick(Some(7)).is_empty()), "{code} reabriu sozinho");
            assert!(spawned(&c.tick(Some(8))).is_some(), "outro jogo grava");
        }
    }

    #[test]
    fn a_manual_stop_after_an_automatic_one_still_counts() {
        let mut c = ctl(|c| c.auto_record = true);
        c.tick(Some(7));
        for id in 1..=2 {
            c.event(id, rec());
            c.toggle_record();
            c.event(id, saved(false, 0));
            c.exited(id);
            if id == 1 {
                assert!(spawned(&c.toggle_record()).is_some());
            }
        }
        assert!((0..60).all(|_| c.tick(Some(7)).is_empty()));
    }

    #[test]
    fn replay_follows_the_player_to_another_game() {
        let mut c = ctl(|c| c.replay_secs = 30);
        c.tick(Some(7));
        c.event(1, ready());
        assert!((0..9).all(|_| c.tick(None).is_empty()), "Alt+Tab para o navegador não troca nada");
        let e: Vec<_> = (0..3).flat_map(|_| c.tick(Some(8))).collect();
        assert!(sent(&e, Command::Quit));
        c.exited(1);
        assert_eq!(spawned(&c.tick(Some(8))), Some(Target::Window(8)));
    }

    #[test]
    fn fresh_settings_apply_to_the_next_recording() {
        let mut c = ctl(|c| c.replay_secs = 30);
        c.tick(Some(7));
        c.event(1, ready());
        c.configure(Config { fps: 120, ..c.cfg.clone() });
        let e = c.toggle_record();
        assert!(sent(&e, Command::Quit) && spawned(&e).is_some() && sent(&e, Command::Record));
    }

    #[test]
    fn a_closed_target_window_is_forgotten() {
        let mut c = ctl(|c| (c.replay_secs, c.target) = (30, Target::Window(5)));
        assert_eq!(spawned(&c.tick(None)), Some(Target::Window(5)));
        let e = c.event(1, Event::Fatal { code: "window_closed".into(), detail: "".into() });
        assert_eq!((e, c.cfg.target), (vec![Effect::Config], Target::Foreground));
        assert_eq!(spawned(&c.tick(None)), SCREEN);
    }

    #[test]
    fn a_failed_replay_does_not_touch_the_recording() {
        let mut c = ctl(|c| c.replay_secs = 30);
        c.toggle_record();
        c.event(1, rec());
        c.event(1, Event::Warning { code: "replay_failed".into(), detail: "".into() });
        assert_eq!(c.phase, Phase::Recording);
    }

    #[test]
    fn countdown_waits_and_can_be_cancelled() {
        let mut c = ctl(|c| c.countdown = 2);
        assert_eq!(c.toggle_record(), vec![Effect::Cue(Cue::Count)]);
        assert!(c.toggle_record().is_empty() && c.phase == Phase::Idle, "o segundo toque cancela");
        assert!(!c.busy());
        c.toggle_record();
        assert!(c.busy() && spawned(&c.tick(None)).is_none());
        let e = c.tick(None);
        assert!(spawned(&e).is_some() && sent(&e, Command::Record));
    }

    #[test]
    fn the_next_part_is_not_a_new_recording() {
        let mut c = ctl(|_| {});
        c.toggle_record();
        c.event(1, rec());
        assert!(c.event(1, Event::Recording { path: "y".into() }).is_empty());
        let part = Event::Saved { path: "x".into(), secs: 1.0, bytes: 1, replay: false, part: true, health: Health::default() };
        assert_eq!(c.event(1, part), vec![Effect::Library]);
        assert_eq!((c.phase, c.file.as_deref()), (Phase::Recording, Some("y")));
    }

    #[test]
    fn microphone_mutes_only_while_it_is_open() {
        let mut c = ctl(|c| c.mic = true);
        assert!(matches!(&c.toggle_mic()[0], Effect::Notice { code, .. } if code == "mic_none"));
        c.toggle_record();
        c.event(1, ready());
        c.event(1, rec());
        assert!(sent(&c.toggle_mic(), Command::MuteMic { on: true }));
        assert!(sent(&c.toggle_mic(), Command::MuteMic { on: false }));
    }

    #[test]
    fn lost_frames_are_not_hidden() {
        let mut c = ctl(|_| {});
        c.toggle_record();
        let e = c.event(1, saved(false, 50));
        assert!(e.iter().any(|e| matches!(e, Effect::Notice { code, bad: true, .. } if code == "dropped")));
    }
}
