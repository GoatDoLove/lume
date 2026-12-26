//! Captura WASAPI e codificação AAC.
//!
//! Cada fonte tem sua thread e escreve em uma `Timeline`. A mixagem lê todas pelo relógio da
//! sessão, 200 ms atrás, então uma fonte que atrasa, some ou troca de dispositivo vira silêncio
//! naquela faixa e nunca desalinha as outras.

use crate::{
    engine::{Shared, SinkMsg},
    sys,
};
use anyhow::{bail, Context, Result};
use lume_core::{
    config::*,
    gate::Gate,
    mp4::{Track, AAC_FRAME},
    proto::Item,
    timeline::*,
    Packet, AUDIO_RATE, TICKS,
};
use std::{
    mem::ManuallyDrop,
    sync::{
        atomic::{AtomicBool, AtomicU32, Ordering},
        mpsc::{sync_channel, SyncSender},
        Arc, Mutex,
    },
    thread,
    time::Duration,
};
use windows::{
    core::{implement, Interface, Ref, HSTRING},
    Win32::{
        Devices::FunctionDiscovery::PKEY_Device_FriendlyName,
        Media::{Audio::*, MediaFoundation::*},
        System::{
            Com::{StructuredStorage::*, *},
            Threading::*,
            Variant::VT_BLOB,
        },
    },
};

const LAG: i64 = TICKS / 5;

#[derive(Clone, PartialEq, Debug)]
pub enum Kind {
    /// Tudo que o PC toca, menos este processo e os filhos dele (o próprio Lume).
    ///
    /// Não depende do dispositivo: o loopback comum vem mudo em algumas placas virtuais.
    AllExcept(u32),
    /// O loopback comum da saída padrão, se o Windows recusar o de cima.
    System,
    Process(u32),
    Mic(String),
}

pub struct Source {
    kind: Kind,
    pub muted: AtomicBool,
    /// Porta de ruído em dB; 0 = sem.
    gate: i32,
    line: Mutex<Timeline>,
    /// Bits de um f32: pico desde a última leitura.
    peak: AtomicU32,
}

impl Source {
    pub fn take_peak(&self) -> f32 {
        f32::from_bits(self.peak.swap(0, Ordering::Relaxed))
    }
    pub fn health(&self) -> (f32, u32) {
        let l = self.line.lock().unwrap();
        (l.max_drift as f32 * 1000.0 / AUDIO_RATE as f32, l.gaps)
    }

    /// Abre a fonte e só volta quando ela está gravando ou falhou.
    pub fn start(kind: Kind, gate: i32, shared: Arc<Shared>) -> Result<Arc<Self>> {
        let s = Arc::new(Self {
            kind,
            muted: false.into(),
            gate,
            line: Default::default(),
            peak: AtomicU32::new(0),
        });
        let (tx, rx) = sync_channel(1);
        let me = s.clone();
        thread::Builder::new().name("audio".into()).spawn(move || {
            crate::com_init();
            let mut task = 0;
            // Prioridade de áudio do Windows: bloco de 10 ms não pode esperar o jogo.
            let _ = unsafe { AvSetMmThreadCharacteristicsW(windows::core::w!("Audio"), &mut task) };
            let mut first = Some(tx);
            while !shared.quit.load(Ordering::Relaxed) {
                let r = me.capture(&shared, &mut first);
                if let Some(tx) = first.take() {
                    let _ = tx.send(r);
                    return;
                }
                // Dispositivo removido ou trocado: a faixa fica em silêncio até voltar.
                thread::sleep(Duration::from_millis(500));
            }
        })?;
        rx.recv()??;
        Ok(s)
    }

    fn capture(&self, shared: &Shared, first: &mut Option<SyncSender<Result<()>>>) -> Result<()> {
        unsafe {
            let ready = sys::event()?;
            let mut device_id = None;
            let mut flags = AUDCLNT_STREAMFLAGS_EVENTCALLBACK;
            let client: IAudioClient = match &self.kind {
                Kind::Process(pid) | Kind::AllExcept(pid) => {
                    flags |= AUDCLNT_STREAMFLAGS_LOOPBACK;
                    activate_process(*pid, matches!(self.kind, Kind::Process(_)))?
                }
                k => {
                    let e: IMMDeviceEnumerator =
                        CoCreateInstance(&MMDeviceEnumerator, None, CLSCTX_ALL)?;
                    let d = match k {
                        Kind::Mic(id) if !id.is_empty() => {
                            e.GetDevice(&HSTRING::from(id.as_str()))?
                        }
                        Kind::Mic(_) => e.GetDefaultAudioEndpoint(eCapture, eConsole)?,
                        _ => {
                            flags |= AUDCLNT_STREAMFLAGS_LOOPBACK;
                            e.GetDefaultAudioEndpoint(eRender, eConsole)?
                        }
                    };
                    if !matches!(k, Kind::Mic(id) if !id.is_empty()) {
                        device_id = Some((e, id_of(&d)?));
                    }
                    d.Activate(CLSCTX_ALL, None)?
                }
            };
            // Sempre 48 kHz estéreo float; o Windows converte se o dispositivo for diferente.
            flags |= AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY;
            let fmt = WAVEFORMATEX {
                wFormatTag: 3, /* WAVE_FORMAT_IEEE_FLOAT */
                nChannels: 2,
                nSamplesPerSec: AUDIO_RATE,
                nAvgBytesPerSec: AUDIO_RATE * 8,
                nBlockAlign: 8,
                wBitsPerSample: 32,
                cbSize: 0,
            };
            client
                .Initialize(AUDCLNT_SHAREMODE_SHARED, flags, TICKS / 10, 0, &fmt, None)
                .context("abrir áudio")?;
            client.SetEventHandle(ready.0)?;
            let cap: IAudioCaptureClient = client.GetService()?;
            client.Start()?;
            if let Some(tx) = first.take() {
                let _ = tx.send(Ok(()));
            }
            let mut gate = Gate::new(self.gate);
            let mut block: Vec<Frame> = Vec::with_capacity(4800);
            let mut check = sys::now() + 2 * TICKS;
            while !shared.quit.load(Ordering::Relaxed) {
                WaitForSingleObject(ready.0, 100);
                while cap.GetNextPacketSize()? > 0 {
                    let (mut p, mut n, mut f, mut at) = (std::ptr::null_mut(), 0, 0, 0u64);
                    cap.GetBuffer(&mut p, &mut n, &mut f, None, Some(&mut at))?;
                    let f = f as i32;
                    block.clear();
                    let silent = f & AUDCLNT_BUFFERFLAGS_SILENT.0 != 0 || p.is_null();
                    if silent || self.muted.load(Ordering::Relaxed) {
                        block.resize(n as usize, [0.0; 2]);
                    } else {
                        block.extend_from_slice(std::slice::from_raw_parts(p as *const Frame, n as usize));
                    }
                    if let Some(g) = &mut gate {
                        g.process(&mut block);
                    }
                    let frames = &block[..];
                    let at = if f & AUDCLNT_BUFFERFLAGS_TIMESTAMP_ERROR.0 != 0 || at == 0 {
                        sys::now() - to_ticks(n as i64)
                    } else {
                        at as i64
                    };
                    let peak = frames
                        .iter()
                        .fold(0f32, |m, f| m.max(f[0].abs()).max(f[1].abs()));
                    // Para f32 não negativos, comparar os bits é comparar os valores.
                    self.peak.fetch_max(peak.to_bits(), Ordering::Relaxed);
                    if at >= shared.t0 {
                        self.line.lock().unwrap().push(at - shared.t0, frames);
                    }
                    cap.ReleaseBuffer(n)?;
                }
                if sys::now() > check {
                    check = sys::now() + 2 * TICKS;
                    if let Some((e, id)) = &device_id {
                        // O usuário ligou o fone no meio do jogo: segue o novo padrão do Windows.
                        let flow = if matches!(self.kind, Kind::Mic(_)) {
                            eCapture
                        } else {
                            eRender
                        };
                        if e.GetDefaultAudioEndpoint(flow, eConsole)
                            .and_then(|d| d.GetId())
                            .is_ok_and(|p| take(p) != *id)
                        {
                            break;
                        }
                    }
                }
            }
            let _ = client.Stop();
            Ok(())
        }
    }
}

unsafe fn take(p: windows::core::PWSTR) -> String {
    let s = p.to_string().unwrap_or_default();
    CoTaskMemFree(Some(p.0 as _));
    s
}
unsafe fn id_of(d: &IMMDevice) -> Result<String> {
    Ok(take(d.GetId()?))
}

pub fn mics() -> Result<Vec<Item>> {
    unsafe {
        let e: IMMDeviceEnumerator = CoCreateInstance(&MMDeviceEnumerator, None, CLSCTX_ALL)?;
        let c = e.EnumAudioEndpoints(eCapture, DEVICE_STATE_ACTIVE)?;
        (0..c.GetCount()?)
            .map(|i| {
                let d = c.Item(i)?;
                let mut v = d
                    .OpenPropertyStore(STGM_READ)?
                    .GetValue(&PKEY_Device_FriendlyName)?;
                let name = PropVariantToStringAlloc(&v)
                    .map(|p| take(p))
                    .unwrap_or_default();
                let _ = PropVariantClear(&mut v);
                Ok(Item {
                    id: id_of(&d)?,
                    name,
                })
            })
            .collect()
    }
}

/// Áudio de um processo e de seus filhos (ou de todos os outros), sem tocar no processo.
fn activate_process(pid: u32, include: bool) -> Result<IAudioClient> {
    #[implement(IActivateAudioInterfaceCompletionHandler)]
    struct Done(SyncSender<()>);
    impl IActivateAudioInterfaceCompletionHandler_Impl for Done_Impl {
        fn ActivateCompleted(
            &self,
            _: Ref<IActivateAudioInterfaceAsyncOperation>,
        ) -> windows::core::Result<()> {
            let _ = self.0.send(());
            Ok(())
        }
    }
    let mut params = AUDIOCLIENT_ACTIVATION_PARAMS {
        ActivationType: AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK,
        Anonymous: AUDIOCLIENT_ACTIVATION_PARAMS_0 {
            ProcessLoopbackParams: AUDIOCLIENT_PROCESS_LOOPBACK_PARAMS {
                TargetProcessId: pid,
                ProcessLoopbackMode: if include {
                    PROCESS_LOOPBACK_MODE_INCLUDE_TARGET_PROCESS_TREE
                } else {
                    PROCESS_LOOPBACK_MODE_EXCLUDE_TARGET_PROCESS_TREE
                },
            },
        },
    };
    // O blob aponta para a pilha: `ManuallyDrop` impede que alguém tente liberá-lo.
    let mut prop = ManuallyDrop::new(PROPVARIANT::default());
    let (tx, rx) = sync_channel(1);
    unsafe {
        let v = &mut *prop.Anonymous.Anonymous;
        v.vt = VT_BLOB;
        v.Anonymous.blob = BLOB {
            cbSize: size_of_val(&params) as u32,
            pBlobData: &mut params as *mut _ as *mut u8,
        };
        let op = ActivateAudioInterfaceAsync(
            VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK,
            &IAudioClient::IID,
            Some(&*prop),
            &IActivateAudioInterfaceCompletionHandler::from(Done(tx)),
        )?;
        if rx.recv_timeout(Duration::from_secs(3)).is_err() {
            bail!("o Windows não respondeu ao pedido de áudio do jogo");
        }
        let (mut hr, mut client) = (windows::core::HRESULT(0), None);
        op.GetActivateResult(&mut hr, &mut client)?;
        hr.ok()?;
        Ok(client.context("sem cliente de áudio")?.cast()?)
    }
}

/// Uma faixa do arquivo: quais fontes entram, com que volume.
struct Channel {
    parts: Vec<(usize, f32)>,
    encoder: Aac,
}

pub struct Mixer {
    sources: Vec<Arc<Source>>,
    channels: Vec<Channel>,
}

impl Mixer {
    /// A primeira faixa é sempre a mixagem: é a única que os players tocam.
    pub fn new(
        desktop: Option<Arc<Source>>,
        mic: Option<Arc<Source>>,
        c: &Config,
    ) -> Result<(Self, Vec<Track>)> {
        let mut parts = vec![];
        let mut sources = vec![];
        for (s, vol, name) in [
            (desktop, c.desktop_volume, "Jogo"),
            (mic, c.mic_volume, "Microfone"),
        ] {
            if let Some(s) = s {
                parts.push((sources.len(), vol, name));
                sources.push(s);
            }
        }
        let mut plan = vec![];
        if !parts.is_empty() {
            plan.push(("Mix", parts.iter().map(|p| (p.0, p.1)).collect::<Vec<_>>()));
        }
        if parts.len() > 1 && c.separate_tracks {
            // Faixas separadas saem sem ajuste de volume: quem edita quer o sinal original.
            plan.extend(parts.iter().map(|p| (p.2, vec![(p.0, 1.0)])));
        }
        let (mut channels, mut tracks) = (vec![], vec![]);
        for (name, parts) in plan {
            let bitrate = c.audio_kbps * 1000;
            let encoder = Aac::new(bitrate)?;
            tracks.push(Track::Audio {
                name: name.into(),
                asc: encoder.asc.clone(),
                bitrate,
            });
            channels.push(Channel { parts, encoder });
        }
        Ok((Self { sources, channels }, tracks))
    }

    pub fn is_empty(&self) -> bool {
        self.channels.is_empty()
    }

    pub fn run(mut self, sink: SyncSender<SinkMsg>, shared: &Shared) -> Result<()> {
        const N: usize = AAC_FRAME as usize;
        let mut pos = 0i64;
        while !shared.quit.load(Ordering::Relaxed) {
            let ready = to_samples(sys::now() - shared.t0 - LAG);
            while pos + N as i64 <= ready {
                let blocks: Vec<Vec<Frame>> = self
                    .sources
                    .iter()
                    .map(|s| s.line.lock().unwrap().read(pos, N))
                    .collect();
                for (i, c) in self.channels.iter_mut().enumerate() {
                    let mut out = [[0f32; 2]; N];
                    for (s, gain) in &c.parts {
                        mix(&mut out, &blocks[*s], *gain);
                    }
                    c.encoder.encode(&out, |n, data| {
                        let p = Packet {
                            track: i + 1,
                            pts: to_ticks(n * N as i64),
                            key: true,
                            data: data.into(),
                        };
                        sink.send(SinkMsg::Packet(p)).map_err(Into::into)
                    })?;
                }
                pos += N as i64;
            }
            let before = sys::now();
            thread::sleep(Duration::from_millis(20));
            if sys::now() - before > crate::engine::ASLEEP {
                // O PC dormiu: não codifica horas de silêncio.
                anyhow::bail!("suspended");
            }
        }
        Ok(())
    }
}

/// Encoder AAC-LC do próprio Windows.
struct Aac {
    mft: IMFTransform,
    asc: Vec<u8>,
    frames: i64,
    fed: i64,
}
// SAFETY: movido inteiro para a thread da mixagem; MTA, sem afinidade.
unsafe impl Send for Aac {}

impl Aac {
    fn new(bitrate: u32) -> Result<Self> {
        unsafe {
            let mft: IMFTransform = CoCreateInstance(&AACMFTEncoder, None, CLSCTX_ALL)
                .context("encoder AAC do Windows")?;
            let t = |sub| -> windows::core::Result<IMFMediaType> {
                let t = MFCreateMediaType()?;
                t.SetGUID(&MF_MT_MAJOR_TYPE, &MFMediaType_Audio)?;
                t.SetGUID(&MF_MT_SUBTYPE, &sub)?;
                t.SetUINT32(&MF_MT_AUDIO_BITS_PER_SAMPLE, 16)?;
                t.SetUINT32(&MF_MT_AUDIO_SAMPLES_PER_SECOND, AUDIO_RATE)?;
                t.SetUINT32(&MF_MT_AUDIO_NUM_CHANNELS, 2)?;
                Ok(t)
            };
            let inp = t(MFAudioFormat_PCM)?;
            inp.SetUINT32(&MF_MT_AUDIO_BLOCK_ALIGNMENT, 4)?;
            inp.SetUINT32(&MF_MT_AUDIO_AVG_BYTES_PER_SECOND, AUDIO_RATE * 4)?;
            mft.SetInputType(0, &inp, 0)?;
            let out = t(MFAudioFormat_AAC)?;
            out.SetUINT32(&MF_MT_AUDIO_AVG_BYTES_PER_SECOND, bitrate / 8)?;
            out.SetUINT32(&MF_MT_AAC_PAYLOAD_TYPE, 0)?;
            mft.SetOutputType(0, &out, 0)?;
            let t = mft.GetOutputCurrentType(0)?;
            let mut b = vec![0; t.GetBlobSize(&MF_MT_USER_DATA)? as usize];
            t.GetBlob(&MF_MT_USER_DATA, &mut b, None)?;
            // Os 12 primeiros bytes são da HEAACWAVEINFO; o resto é o AudioSpecificConfig.
            let asc = b.get(12..14).context("configuração AAC")?.to_vec();
            mft.ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0)?;
            Ok(Self {
                mft,
                asc,
                frames: 0,
                fed: 0,
            })
        }
    }

    fn encode(
        &mut self,
        pcm: &[Frame],
        mut out: impl FnMut(i64, &[u8]) -> Result<()>,
    ) -> Result<()> {
        unsafe {
            let n = pcm.len() as u32 * 4;
            let b = MFCreateMemoryBuffer(n)?;
            let mut p = std::ptr::null_mut();
            b.Lock(&mut p, None, None)?;
            for (d, s) in std::slice::from_raw_parts_mut(p as *mut [i16; 2], pcm.len())
                .iter_mut()
                .zip(pcm)
            {
                *d = [to_i16(s[0]), to_i16(s[1])];
            }
            b.Unlock()?;
            b.SetCurrentLength(n)?;
            let s = MFCreateSample()?;
            s.AddBuffer(&b)?;
            // O encoder recusa amostras sem carimbo. A posição real vem da contagem de quadros.
            s.SetSampleTime(to_ticks(self.fed))?;
            s.SetSampleDuration(to_ticks(pcm.len() as i64))?;
            self.fed += pcm.len() as i64;
            self.mft.ProcessInput(0, &s, 0).context("AAC")?;
            loop {
                let s = MFCreateSample()?;
                s.AddBuffer(&MFCreateMemoryBuffer(8192)?)?;
                let mut o = [MFT_OUTPUT_DATA_BUFFER {
                    pSample: ManuallyDrop::new(Some(s)),
                    ..Default::default()
                }];
                let r = self.mft.ProcessOutput(0, &mut o, &mut 0);
                let [o] = o;
                drop(ManuallyDrop::into_inner(o.pEvents));
                let s = ManuallyDrop::into_inner(o.pSample);
                match r {
                    Ok(()) => {}
                    Err(e) if e.code() == MF_E_TRANSFORM_NEED_MORE_INPUT => return Ok(()),
                    Err(e) => return Err(e).context("AAC"),
                }
                let b = s.context("AAC vazio")?.ConvertToContiguousBuffer()?;
                let (mut p, mut n) = (std::ptr::null_mut(), 0);
                b.Lock(&mut p, None, Some(&mut n))?;
                let r = out(self.frames, std::slice::from_raw_parts(p, n as usize));
                b.Unlock()?;
                r?;
                self.frames += 1;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use lume_core::{bitstream::Codec, mp4::Mp4Writer};
    use std::process::Command;

    /// O encoder AAC do Windows não atrasa o som: o quadro n traz as amostras n × 1024. Um tom que começa na amostra 48000 precisa
    /// voltar em 1,000 s depois de codificar, empacotar e decodificar com o ffmpeg.
    #[test]
    fn aac_timestamps_match_the_input() {
        crate::com_init();
        unsafe { MFStartup(MF_VERSION, MFSTARTUP_LITE) }.unwrap();
        let mut aac = Aac::new(192_000).unwrap();
        let video = Track::Video { codec: Codec::H264, width: 16, height: 16, fps: 30, config: vec![1, 100, 0, 10, 255, 224, 0] };
        let track = Track::Audio { name: "Mix".into(), asc: aac.asc.clone(), bitrate: 192_000 };
        let path = std::env::temp_dir().join("lume-aac.mp4");
        let mut w = Mp4Writer::new(std::fs::File::create(&path).unwrap(), vec![video, track]).unwrap();
        for b in 0..100i64 {
            let pcm: Vec<Frame> = (0..AAC_FRAME as i64)
                .map(|i| b * AAC_FRAME as i64 + i)
                .map(|n| if n < 48_000 { [0.0; 2] } else { [((n as f32) * 0.131).sin() * 0.7; 2] })
                .collect();
            aac.encode(&pcm, |n, d| {
                w.push(1, to_ticks(n * AAC_FRAME as i64), true, d)?;
                Ok(())
            })
            .unwrap();
        }
        w.finish().unwrap();
        let o = Command::new("ffmpeg")
            .args(["-hide_banner", "-i", path.to_str().unwrap(), "-map", "0:a", "-af", "aresample=async=1:first_pts=0,silencedetect=n=-20dB:d=0.3", "-f", "null", "-"])
            .output()
            .expect("ffmpeg no PATH");
        let text = String::from_utf8_lossy(&o.stderr).to_string();
        let at: f64 = text.split("silence_end: ").nth(1).unwrap_or_else(|| panic!("{text}")).split(' ').next().unwrap().parse().unwrap();
        println!("tom em {at} s");
        assert!((at - 1.0).abs() < 0.003, "tom em {at} s: {} amostras fora do lugar", ((at - 1.0) * 48_000.0) as i64);
    }
}
