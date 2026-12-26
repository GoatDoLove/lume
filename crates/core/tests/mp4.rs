//! Prova o MP4 com um leitor independente: ffmpeg gera os fluxos, nós montamos, ffmpeg confere.
//! Sem ffmpeg na máquina o teste falha de propósito: pular em silêncio esconderia regressões.

use lume_core::{bitstream::*, mp4::*, recording::Recording, timeline::to_ticks, Packet, TICKS};
use std::{fs, fs::File, path::PathBuf, process::Command};

const FPS: u32 = 60;

fn sh(cmd: &str, args: &[&str]) -> String {
    let o = Command::new(cmd)
        .args(args)
        .output()
        .unwrap_or_else(|e| panic!("{cmd}: {e}"));
    let err = String::from_utf8_lossy(&o.stderr).to_string();
    assert!(o.status.success(), "{cmd} {args:?}\n{err}");
    String::from_utf8_lossy(&o.stdout).to_string() + &err
}

fn dir(name: &str) -> PathBuf {
    let d = PathBuf::from(env!("CARGO_TARGET_TMPDIR")).join(name);
    let _ = fs::remove_dir_all(&d);
    fs::create_dir_all(&d).unwrap();
    d
}

/// Separa o fluxo elementar em unidades de acesso usando os delimitadores que pedimos ao ffmpeg.
fn access_units(codec: Codec, d: &[u8]) -> Vec<Vec<u8>> {
    let is_start = |n: &[u8]| match codec {
        Codec::H264 => n[0] & 31 == 9,
        _ => n[0] >> 1 & 63 == 35,
    };
    let mut out: Vec<Vec<u8>> = vec![];
    for n in nals(d) {
        if is_start(n) {
            out.push(vec![]);
        }
        let u = out.last_mut().unwrap();
        u.extend_from_slice(&[0, 0, 0, 1]);
        u.extend_from_slice(n);
    }
    out
}

/// Vídeo de `secs` segundos, um quadro-chave por segundo, mais um bipe AAC no segundo exato 1.
fn packets(d: &std::path::Path, codec: Codec, secs: u32) -> (Vec<Track>, Vec<Packet>) {
    let raw = d.join("v.bin");
    let src = format!("testsrc2=s=320x180:r={FPS}:d={secs}");
    let g = FPS.to_string();
    let mut a = vec![
        "-y", "-v", "error", "-f", "lavfi", "-i", &src, "-pix_fmt", "yuv420p", "-g", &g, "-bf", "0",
    ];
    a.extend(match codec {
        Codec::H264 => vec![
            "-c:v",
            "libx264",
            "-preset",
            "ultrafast",
            "-profile:v",
            "high",
            "-x264-params",
            "aud=1:scenecut=0",
            "-f",
            "h264",
        ],
        Codec::Hevc => vec![
            "-c:v",
            "libx265",
            "-preset",
            "ultrafast",
            "-x265-params",
            "aud=1:scenecut=0:repeat-headers=1:keyint=60:bframes=0:log-level=none",
            "-f",
            "hevc",
        ],
        Codec::Av1 => vec![
            "-c:v",
            "libsvtav1",
            "-preset",
            "12",
            "-svtav1-params",
            "pred-struct=1:keyint=60:scd=0",
            "-f",
            "ivf",
        ],
    });
    a.push(raw.to_str().unwrap());
    sh("ffmpeg", &a);
    let raw = fs::read(raw).unwrap();
    let units: Vec<Vec<u8>> = if codec == Codec::Av1 {
        let (mut p, mut v) = (32, vec![]);
        while p < raw.len() {
            let n = u32::from_le_bytes(raw[p..p + 4].try_into().unwrap()) as usize;
            v.push(raw[p + 12..p + 12 + n].to_vec());
            p += 12 + n;
        }
        v
    } else {
        access_units(codec, &raw)
    };
    assert_eq!(units.len() as u32, secs * FPS);
    let config = decoder_config(codec, &units[0]).expect("parâmetros no primeiro quadro");
    let mut out: Vec<Packet> = (0..)
        .zip(&units)
        .map(|(i, u)| Packet {
            track: 0,
            pts: i * TICKS / FPS as i64,
            key: i % FPS as i64 == 0,
            data: to_sample(codec, u).into(),
        })
        .collect();

    let adts = d.join("a.aac");
    let tone = format!(
        "sine=f=1000:r=48000:d={secs},volume='if(between(t,1,1.1),6,0)':eval=frame:precision=float"
    );
    // Quadros de 48 amostras para o filtro de volume ligar o bipe com precisão de 1 ms.
    let tone = tone.replace(",volume", ",asetnsamples=48,volume");
    sh(
        "ffmpeg",
        &[
            "-y",
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            &tone,
            "-ac",
            "2",
            "-c:a",
            "aac",
            "-b:a",
            "128k",
            "-f",
            "adts",
            adts.to_str().unwrap(),
        ],
    );
    let a = fs::read(adts).unwrap();
    let (mut p, mut i) = (0, 0i64);
    while p < a.len() {
        let n =
            ((a[p + 3] & 3) as usize) << 11 | (a[p + 4] as usize) << 3 | (a[p + 5] >> 5) as usize;
        // O encoder do ffmpeg atrasa 1024 amostras; o carimbo já desconta.
        let pts = to_ticks((i - 1) * 1024);
        for track in 1..=2 {
            out.push(Packet {
                track,
                pts,
                key: true,
                data: a[p + 7..p + n].into(),
            });
        }
        p += n;
        i += 1;
    }
    // Ordem de chegada realista: áudio ~100 ms atrás do vídeo.
    out.sort_by_key(|p| p.pts + if p.track > 0 { TICKS / 10 } else { 0 });
    let audio = |n: &str| Track::Audio {
        name: n.into(),
        asc: vec![0x11, 0x90],
        bitrate: 128_000,
    };
    (
        vec![
            Track::Video {
                codec,
                width: 320,
                height: 180,
                fps: FPS,
                config,
            },
            audio("Mix"),
            audio("Jogo"),
        ],
        out,
    )
}

fn count(file: &str, stream: &str) -> usize {
    sh(
        "ffprobe",
        &[
            "-v",
            "error",
            "-select_streams",
            stream,
            "-count_frames",
            "-show_entries",
            "stream=nb_read_frames",
            "-of",
            "csv=p=0",
            file,
        ],
    )
    .trim()
    .trim_end_matches(',')
    .parse()
    .unwrap()
}
fn decode_clean(file: &str) {
    let o = sh(
        "ffmpeg",
        &["-v", "warning", "-i", file, "-map", "0", "-f", "null", "-"],
    );
    assert_eq!(o.trim(), "", "o decodificador reclamou de {file}");
}
fn beep_at(file: &str, stream: &str) -> f64 {
    let o = sh(
        "ffmpeg",
        &[
            "-i",
            file,
            "-map",
            stream,
            "-af",
            "aresample=async=1:first_pts=0,silencedetect=n=-20dB:d=0.3",
            "-f",
            "null",
            "-",
        ],
    );
    let l = o
        .lines()
        .find(|l| l.contains("silence_end"))
        .unwrap_or_else(|| panic!("sem bipe:\n{o}"));
    l.split("silence_end: ")
        .nth(1)
        .unwrap()
        .split(' ')
        .next()
        .unwrap()
        .parse()
        .unwrap()
}

#[test]
fn every_codec_round_trips() {
    for codec in [Codec::H264, Codec::Hevc, Codec::Av1] {
        let d = dir(&format!("rt_{codec:?}"));
        let f = d.join("out.mp4");
        let (tracks, pk) = packets(&d, codec, 3);
        let mut r = Recording::new(File::create(&f).unwrap(), tracks, FPS).unwrap();
        pk.iter().for_each(|p| r.push(p).unwrap());
        let (_, dur) = r.finish().unwrap();
        assert_eq!(dur, 3 * TICKS);
        assert!(is_ours(File::open(&f).unwrap()));
        let f = f.to_str().unwrap();
        decode_clean(f);
        assert_eq!(count(f, "v:0"), 180, "{codec:?}");
        let info = sh("ffprobe", &["-v", "error", "-show_entries", "stream=codec_name,avg_frame_rate,width,height:stream_disposition=default:format=duration:stream_tags=name,handler_name", f]);
        assert!(
            info.contains("avg_frame_rate=60/1")
                && info.contains("width=320")
                && info.contains("Jogo"),
            "{info}"
        );
        for s in ["0:a:0", "0:a:1"] {
            let t = beep_at(f, s);
            assert!((t - 1.0).abs() < 0.012, "{codec:?} {s}: bipe em {t}");
        }
    }
}

#[test]
fn truncated_recording_is_still_playable() {
    let d = dir("crash");
    let (tracks, pk) = packets(&d, Codec::H264, 5);
    let f = d.join("out.mp4");
    let mut r = Recording::new(File::create(&f).unwrap(), tracks, FPS).unwrap();
    pk.iter().for_each(|p| r.push(p).unwrap());
    drop(r); // processo morto: nada de finish()
    let bytes = fs::read(&f).unwrap();
    // Corta no meio do último fragmento, como uma queda de energia.
    fs::write(&f, &bytes[..bytes.len() - 5000]).unwrap();
    let n = sh(
        "ffprobe",
        &[
            "-v",
            "quiet",
            "-select_streams",
            "v:0",
            "-count_frames",
            "-show_entries",
            "stream=nb_read_frames",
            "-of",
            "csv=p=0",
            f.to_str().unwrap(),
        ],
    );
    let n: usize = n.trim().trim_end_matches(',').parse().unwrap();
    assert!(n >= 180, "só {n} de 300 quadros sobreviveram");
}

#[test]
fn pause_cuts_time_and_keeps_sync() {
    let d = dir("pause");
    let (tracks, pk) = packets(&d, Codec::H264, 6);
    let f = d.join("out.mp4");
    let mut r = Recording::new(File::create(&f).unwrap(), tracks, FPS).unwrap();
    // Começa em 0,5 s (só vale a partir do quadro-chave de 1 s); pausa de 2,5 a 3,2 s (volta em 4 s).
    for p in pk.iter().filter(|p| p.pts > TICKS / 2) {
        if p.track == 0 && p.pts >= 25 * TICKS / 10 && p.pts < 3 * TICKS {
            r.pause();
        }
        if p.track == 0 && p.pts >= 32 * TICKS / 10 {
            r.resume();
        }
        r.push(p).unwrap();
    }
    let (_, dur) = r.finish().unwrap();
    assert_eq!(dur, 35 * TICKS / 10); // 1..2,5 + 4..6
    let f = f.to_str().unwrap();
    decode_clean(f);
    assert_eq!(count(f, "v:0"), 210);
    let len: f64 = sh(
        "ffprobe",
        &[
            "-v",
            "error",
            "-select_streams",
            "a:0",
            "-show_entries",
            "stream=duration",
            "-of",
            "csv=p=0",
            f,
        ],
    )
    .trim()
    .parse()
    .unwrap();
    assert!((len - 3.5).abs() < 0.05, "áudio com {len} s");
}

/// Corte com a tela parada: o último quadro é de 1,9 s e a próxima parte começa em 2 s.
#[test]
fn parts_share_the_audio_with_no_hole() {
    let d = dir("parts");
    let (tracks, pk) = packets(&d, Codec::H264, 4);
    let out = |n: &str| Recording::new(File::create(d.join(n)).unwrap(), tracks.clone(), FPS).unwrap();
    let (mut a, mut b) = (out("a.mp4"), None);
    for p in pk.iter().filter(|p| p.track != 0 || !(19 * TICKS / 10..2 * TICKS).contains(&p.pts)) {
        if p.track == 0 && p.key && p.pts >= 2 * TICKS && b.is_none() {
            a.cut(p.pts);
            b = Some(out("b.mp4"));
        }
        a.push(p).unwrap();
        if let Some(b) = &mut b {
            b.push(p).unwrap();
        }
    }
    a.finish().unwrap();
    b.unwrap().finish().unwrap();
    let audio = |n: &str| count(d.join(n).to_str().unwrap(), "a:0");
    // O AAC traz um bloco de aquecimento antes do primeiro quadro, que nunca entra.
    let all = pk.iter().filter(|p| p.track == 1 && p.pts >= 0).count();
    // O bloco que atravessa o corte fica na primeira parte.
    assert_eq!(audio("a.mp4") + audio("b.mp4"), all, "blocos de áudio");
    decode_clean(d.join("a.mp4").to_str().unwrap());
}

/// Disco que falha uma vez, na enésima escrita, deixando metade dela gravada.
struct Flaky {
    out: File,
    fail_at: usize,
}
impl std::io::Write for Flaky {
    fn write(&mut self, b: &[u8]) -> std::io::Result<usize> {
        self.fail_at = self.fail_at.wrapping_sub(1);
        if self.fail_at == 0 {
            self.out.write_all(&b[..b.len() / 2])?;
            return Err(std::io::Error::other("cabo solto"));
        }
        self.out.write(b)
    }
    fn flush(&mut self) -> std::io::Result<()> {
        Ok(())
    }
}
impl std::io::Seek for Flaky {
    fn seek(&mut self, p: std::io::SeekFrom) -> std::io::Result<u64> {
        self.out.seek(p)
    }
}

#[test]
fn a_failed_write_never_ruins_the_file() {
    let d = dir("flaky");
    let (tracks, pk) = packets(&d, Codec::H264, 5);
    for fail_at in [5, 6, 7, 8, 9] {
        let f = d.join(format!("out{fail_at}.mp4"));
        let out = Flaky { out: File::create(&f).unwrap(), fail_at };
        let mut r = Recording::new(out, tracks.clone(), FPS).unwrap();
        // Como o gravador faz: no primeiro erro, fecha o arquivo.
        let bad = pk.iter().position(|p| r.push(p).is_err()).expect("a falha não aconteceu");
        r.pause();
        r.finish().unwrap();
        let f = f.to_str().unwrap();
        decode_clean(f);
        let sent = pk[..bad].iter().filter(|p| p.track == 0).count();
        assert_eq!(count(f, "v:0"), sent, "falha na escrita {fail_at}");
    }
}
