//! Arquivo de configuração e pasta de gravações.

use lume_core::{
    config::{safe_name, Config, Target},
    mp4,
};
use std::{
    fs, io,
    path::{Path, PathBuf},
    time::SystemTime,
};

pub fn load(path: &Path) -> Config {
    let read = |p: &Path| fs::read_to_string(p).ok().and_then(|s| serde_json::from_str::<Config>(&s).ok());
    match read(path) {
        // Uma janela escolhida ontem não existe hoje; o número dela pode ser de outro programa.
        Some(c) => Config { target: if matches!(c.target, Target::Window(_)) { Target::Foreground } else { c.target }, ..c }.sanitized(),
        None => {
            // Arquivo estragado: guarda uma cópia em vez de apagar os ajustes do usuário.
            if path.exists() {
                let _ = fs::rename(path, path.with_extension("json.quebrado"));
            }
            Config::default()
        }
    }
}

/// Grava em um arquivo ao lado e troca: uma queda de energia nunca deixa meia configuração.
pub fn save(path: &Path, c: &Config) -> io::Result<()> {
    if let Some(d) = path.parent() {
        fs::create_dir_all(d)?;
    }
    let tmp = path.with_extension("json.tmp");
    fs::write(&tmp, serde_json::to_vec_pretty(c)?)?;
    fs::rename(&tmp, path)
}

pub struct ClipFile {
    pub path: PathBuf,
    pub name: String,
    pub bytes: u64,
    pub modified: SystemTime,
    pub replay: bool,
}

/// Gravações da pasta, da mais nova para a mais velha.
pub fn clips(folder: &Path) -> Vec<ClipFile> {
    let mut v = all_clips(folder);
    v.truncate(500);
    v
}

/// A pasta e as subpastas de cada jogo, um nível só.
fn all_clips(folder: &Path) -> Vec<ClipFile> {
    let entries = |d: &Path| fs::read_dir(d).into_iter().flatten().flatten().collect::<Vec<_>>();
    let mut v: Vec<ClipFile> = entries(folder)
        .into_iter()
        .flat_map(|e| if e.file_type().is_ok_and(|t| t.is_dir()) { entries(&e.path()) } else { vec![e] })
        .filter_map(|e| {
            let path = e.path();
            let m = e.metadata().ok()?;
            if !m.is_file() || !path.extension()?.eq_ignore_ascii_case("mp4") {
                return None;
            }
            let name = path.file_stem()?.to_string_lossy().to_string();
            Some(ClipFile { replay: name.contains(" Replay"), name, bytes: m.len(), modified: m.modified().ok()?, path })
        })
        .collect();
    v.sort_by_key(|c| std::cmp::Reverse(c.modified));
    v
}

/// O que apagar para caber em `max_gb`: só arquivos feitos pelo Lume, do mais velho ao mais novo.
/// Nunca o mais recente nem o que está sendo gravado.
pub fn over_limit(folder: &Path, max_gb: u32, recording: Option<&str>) -> Vec<PathBuf> {
    let ours = |c: &ClipFile| recording != c.path.to_str() && fs::File::open(&c.path).is_ok_and(mp4::is_ours);
    let v: Vec<_> = all_clips(folder).into_iter().filter(ours).collect();
    let mut left = max_gb as u64 * 1_000_000_000;
    let mut out = vec![];
    for (i, c) in v.into_iter().enumerate() {
        if i > 0 && (c.bytes > left || !out.is_empty()) {
            out.push(c.path);
        } else {
            left = left.saturating_sub(c.bytes);
        }
    }
    out.reverse();
    out
}

fn profile_dir(config: &Path) -> PathBuf {
    config.with_file_name("perfis")
}
pub fn profiles(config: &Path) -> Vec<String> {
    let mut v: Vec<String> = fs::read_dir(profile_dir(config))
        .into_iter()
        .flatten()
        .flatten()
        .map(|e| e.path())
        .filter(|p| p.extension().is_some_and(|x| x == "json"))
        .filter_map(|p| Some(p.file_stem()?.to_string_lossy().into_owned()))
        .collect();
    v.sort_by_key(|n| n.to_lowercase());
    v
}
/// Grava o perfil e devolve o nome que ficou.
pub fn save_profile(config: &Path, name: &str, c: &Config) -> io::Result<String> {
    let name = safe_name(name, 60).ok_or(io::ErrorKind::InvalidInput)?;
    // `with_extension` cortaria o nome de "Half-Life 2.5".
    save(&profile_dir(config).join(name.clone() + ".json"), c)?;
    Ok(name)
}
/// O perfil troca como se grava; idioma, atalhos e pasta são do PC, não do jogo.
pub fn load_profile(config: &Path, name: &str, now: &Config) -> Option<Config> {
    let s = fs::read_to_string(profile_dir(config).join(format!("{name}.json"))).ok()?;
    let p: Config = serde_json::from_str(&s).ok()?;
    let n = now.clone();
    Some(Config {
        lang: n.lang,
        advanced: n.advanced,
        folder: n.folder,
        target: n.target,
        accent: n.accent,
        autostart: n.autostart,
        max_gb: n.max_gb,
        min_free_gb: n.min_free_gb,
        hotkey_record: n.hotkey_record,
        hotkey_pause: n.hotkey_pause,
        hotkey_replay: n.hotkey_replay,
        hotkey_mic: n.hotkey_mic,
        ..p
    }.sanitized())
}
pub fn delete_profile(config: &Path, name: &str) {
    let _ = fs::remove_file(profile_dir(config).join(format!("{name}.json")));
}

/// Tamanho legível com a vírgula ou o ponto do idioma.
pub fn size(bytes: u64, comma: bool) -> String {
    let b = bytes as f64;
    let s = if b >= 1e9 {
        format!("{:.1} GB", b / 1e9)
    } else if b >= 1e6 {
        format!("{:.0} MB", b / 1e6)
    } else {
        format!("{:.0} KB", b / 1e3)
    };
    if comma { s.replace('.', ",") } else { s }
}

pub fn clock(secs: f64) -> String {
    let s = secs.max(0.0) as u64;
    if s >= 3600 {
        format!("{}:{:02}:{:02}", s / 3600, s / 60 % 60, s % 60)
    } else {
        format!("{:02}:{:02}", s / 60, s % 60)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn config_survives_corruption() {
        let d = std::env::temp_dir().join(format!("lume-store-{}", std::process::id()));
        let _ = fs::remove_dir_all(&d);
        let p = d.join("sub/config.json");
        assert_eq!(load(&p), Config::default());
        let c = Config { fps: 120, ..Default::default() };
        save(&p, &c).unwrap();
        assert_eq!(load(&p), c);
        fs::write(&p, "{\"fps\": 12").unwrap();
        assert_eq!(load(&p), Config::default());
        assert!(p.with_extension("json.quebrado").exists());
        fs::write(d.join("Jogo 2026 Replay.mp4"), "x").unwrap();
        fs::write(d.join("nota.txt"), "x").unwrap();
        let v = clips(&d);
        assert!(v.len() == 1 && v[0].replay);
        fs::remove_dir_all(&d).unwrap();
    }

    #[test]
    fn the_space_limit_only_touches_old_lume_files() {
        let d = std::env::temp_dir().join(format!("lume-limite-{}", std::process::id()));
        let _ = fs::remove_dir_all(&d);
        fs::create_dir_all(d.join("Jogo")).unwrap();
        let ours = b"\0\0\0\x1cftypisomLumeisomiso6mp41";
        let make = |name: &str, head: &[u8], age: u64| {
            let f = fs::File::create(d.join(name)).unwrap();
            io::Write::write_all(&mut &f, head).unwrap();
            // Arquivo esparso: 600 MB no tamanho, quase nada no disco.
            f.set_len(600_000_000).unwrap();
            f.set_modified(SystemTime::now() - std::time::Duration::from_secs(age)).unwrap();
        };
        make("novo.mp4", ours, 10);
        make("Jogo/medio.mp4", ours, 20);
        make("Jogo/velho.mp4", ours, 30);
        make("ferias.mp4", b"\0\0\0\x1cftypisom\0\0\x02\0isomiso6", 99);
        let names = |v: Vec<PathBuf>| v.iter().map(|p| p.file_name().unwrap().to_string_lossy().to_string()).collect::<Vec<_>>();
        assert_eq!(names(over_limit(&d, 1, None)), ["velho.mp4", "medio.mp4"], "do mais velho ao mais novo, sem o vídeo alheio");
        assert!(over_limit(&d, 2, None).is_empty());
        let now = d.join("novo.mp4");
        assert_eq!(names(over_limit(&d, 1, now.to_str())), ["velho.mp4"], "o que está gravando não conta");
        fs::remove_dir_all(&d).unwrap();
    }

    #[test]
    fn profiles_keep_what_belongs_to_the_pc() {
        let d = std::env::temp_dir().join(format!("lume-perfis-{}", std::process::id()));
        let _ = fs::remove_dir_all(&d);
        let p = d.join("config.json");
        let now = Config { lang: "pt".into(), folder: "D:/v".into(), ..Default::default() };
        assert_eq!(save_profile(&p, " Half-Life 2.5: ", &Config { fps: 120, lang: "en".into(), ..now.clone() }).unwrap(), "Half-Life 2.5");
        assert_eq!(profiles(&p), ["Half-Life 2.5"]);
        assert_eq!(load_profile(&p, "Half-Life 2.5", &now), Some(Config { fps: 120, ..now.clone() }));
        assert!(save_profile(&p, "???", &now).is_err());
        delete_profile(&p, "Half-Life 2.5");
        assert!(profiles(&p).is_empty());
        fs::remove_dir_all(&d).unwrap();
    }

    #[test]
    fn readable_numbers() {
        assert_eq!(size(1_234_000_000, true), "1,2 GB");
        assert_eq!(size(97_500_000, false), "98 MB");
        assert_eq!((clock(65.9), clock(3725.0)), ("01:05".into(), "1:02:05".into()));
    }
}
