//! Codificação de vídeo pelo Media Foundation.
//!
//! Um caminho só para NVIDIA, AMD, Intel e CPU: o próprio driver da placa registra o encoder no
//! Windows. Nada de FFmpeg para distribuir, nada de GPL. Texturas vão direto à GPU, sem passar
//! pela RAM; só o encoder por CPU recebe uma cópia.

use crate::{
    engine::{warn, Shared, SinkMsg},
    gpu::{Gpu, Readback, Slot},
    sys,
};
use anyhow::{anyhow, bail, Context, Result};
use lume_core::{bitstream::*, config::*, proto, Packet, TICKS};
use std::{
    collections::VecDeque,
    mem::ManuallyDrop,
    sync::{
        atomic::Ordering,
        mpsc::{Receiver, RecvTimeoutError, Sender, SyncSender},
        Arc,
    },
    time::Duration,
};
use windows::{
    core::{implement, Interface, Ref, GUID, PWSTR},
    Win32::{
        Media::MediaFoundation::*,
        System::{
            Com::CoTaskMemFree,
            Variant::{VARIANT, VARIANT_0, VARIANT_0_0, VARIANT_0_0_0, VT_BOOL, VT_UI4},
        },
    },
};
use windows_core::IUnknownImpl;

/// Sem nenhum quadro de volta por este tempo, o driver travou.
const STUCK: i64 = 8 * TICKS;
/// Antes do primeiro quadro, menos: ainda dá para começar com outro encoder.
const STUCK_AT_START: i64 = 5 * TICKS;

pub enum Msg {
    Frame {
        slot: Arc<Slot>,
        pts: i64,
        at: i64,
    },
    /// O próximo quadro deve ser chave (início ou retomada de gravação).
    Key,
    Event(u32),
    Quit,
}

fn subtype(c: Codec) -> GUID {
    match c {
        Codec::H264 => MFVideoFormat_H264,
        Codec::Hevc => MFVideoFormat_HEVC,
        Codec::Av1 => MFVideoFormat_AV1,
    }
}

fn enumerate(codec: Codec, hardware: bool, gpu: &Gpu) -> Vec<IMFActivate> {
    let input = MFT_REGISTER_TYPE_INFO {
        guidMajorType: MFMediaType_Video,
        guidSubtype: MFVideoFormat_NV12,
    };
    let output = MFT_REGISTER_TYPE_INFO {
        guidMajorType: MFMediaType_Video,
        guidSubtype: subtype(codec),
    };
    let flags = if hardware {
        MFT_ENUM_FLAG_HARDWARE | MFT_ENUM_FLAG_SORTANDFILTER
    } else {
        MFT_ENUM_FLAG_SYNCMFT | MFT_ENUM_FLAG_SORTANDFILTER
    };
    let (mut list, mut n) = (std::ptr::null_mut(), 0);
    unsafe {
        let mut attrs: Option<IMFAttributes> = None;
        if hardware && MFCreateAttributes(&mut attrs, 1).is_ok() {
            // Só encoders da placa que fez a captura: cruzar placas custaria uma cópia por quadro.
            let luid = std::slice::from_raw_parts(
                &gpu.luid as *const _ as *const u8,
                size_of_val(&gpu.luid),
            );
            let _ = attrs
                .as_ref()
                .unwrap()
                .SetBlob(&MFT_ENUM_ADAPTER_LUID, luid);
        }
        if MFTEnum2(
            MFT_CATEGORY_VIDEO_ENCODER,
            flags,
            Some(&input),
            Some(&output),
            attrs.as_ref(),
            &mut list,
            &mut n,
        )
        .is_err()
            || list.is_null()
        {
            return vec![];
        }
        let v = (0..n as usize)
            .filter_map(|i| (*list.add(i)).take())
            .collect();
        CoTaskMemFree(Some(list as _));
        v
    }
}

fn friendly_name(a: &IMFActivate) -> String {
    let (mut p, mut n) = (PWSTR::null(), 0);
    unsafe {
        if a.GetAllocatedString(&MFT_FRIENDLY_NAME_Attribute, &mut p, &mut n)
            .is_err()
        {
            return "Encoder".into();
        }
        let s = p.to_string().unwrap_or_default();
        CoTaskMemFree(Some(p.0 as _));
        s
    }
}

pub fn list(gpu: &Gpu) -> Vec<proto::Encoder> {
    let mut v = vec![];
    for hardware in [true, false] {
        for codec in [Codec::H264, Codec::Hevc, Codec::Av1] {
            v.extend(
                enumerate(codec, hardware, gpu)
                    .iter()
                    .map(|a| proto::Encoder {
                        name: friendly_name(a),
                        codec,
                        hardware,
                    }),
            );
        }
    }
    v
}

fn ui4(v: u32) -> VARIANT {
    VARIANT {
        Anonymous: VARIANT_0 {
            Anonymous: ManuallyDrop::new(VARIANT_0_0 {
                vt: VT_UI4,
                Anonymous: VARIANT_0_0_0 { ulVal: v },
                ..Default::default()
            }),
        },
    }
}
fn boolean(v: bool) -> VARIANT {
    VARIANT {
        Anonymous: VARIANT_0 {
            Anonymous: ManuallyDrop::new(VARIANT_0_0 {
                vt: VT_BOOL,
                Anonymous: VARIANT_0_0_0 { boolVal: v.into() },
                ..Default::default()
            }),
        },
    }
}
fn pack(hi: u32, lo: u32) -> u64 {
    (hi as u64) << 32 | lo as u64
}

/// Ajustes finos do encoder. `None` deixa o padrão do driver.
#[derive(Clone, Debug)]
struct Tune {
    /// 0 = mais rápido, 100 = melhor compressão.
    effort: u32,
    /// Codificação aritmética do H.264.
    cabac: Option<bool>,
    gop_secs: u32,
    low_latency: bool,
    threads: Option<u32>,
    refs: Option<u32>,
}

impl Tune {
    fn new(hardware: bool, c: &Config, (w, h): (u32, u32)) -> Self {
        // Mais threads terminam antes, mas gastam mais processador no total. Só vale quando
        // duas não dariam conta.
        let light = w as u64 * h as u64 * c.fps as u64 <= 1280 * 720 * 60;
        Self {
            // Medido: na CPU, acima do mínimo o custo dobra e o arquivo quase não encolhe.
            effort: match (c.effort, hardware) {
                (Effort::Auto, false) | (Effort::Fast, _) => 0,
                (Effort::Auto, true) | (Effort::Balanced, _) => 50,
                (Effort::Best, false) => 70,
                (Effort::Best, true) => 100,
            },
            // O encoder da Microsoft vem com CABAC desligado: ~10% do arquivo por ~5% de CPU.
            cabac: Some(c.profile != Profile::Baseline),
            gop_secs: c.keyframe_secs,
            low_latency: true,
            threads: (!hardware && light).then_some(2),
            refs: None,
        }
    }
}

pub struct Encoder {
    mft: IMFTransform,
    api: Option<ICodecAPI>,
    _manager: Option<IMFDXGIDeviceManager>,
    pub name: String,
    pub codec: Codec,
    pub hardware: bool,
    pub bitrate: u32,
    events: Option<IMFMediaEventGenerator>,
    out_type: IMFMediaType,
    out_size: u32,
    provides_samples: bool,
    size: (u32, u32),
    fps: u32,
    /// Intervalo pedido entre quadros-chave.
    gop: i64,
    /// Buffers de RAM reaproveitados pelo encoder por CPU: pedir 3 MB novos por quadro custa caro.
    pool: Vec<(IMFMediaBuffer, Arc<()>)>,
    /// Amostras que o encoder ainda pode estar lendo.
    lent: Vec<Lent>,
    pub bind: u32,
    /// Carimbo do último quadro-chave recebido, e se já pedimos outro.
    last_key: Option<(i64, bool)>,
}
// SAFETY: criado em uma thread e movido inteiro para a do encoder; MTA, sem afinidade.
unsafe impl Send for Encoder {}

impl Encoder {
    /// Tenta os encoders em ordem até um aceitar de verdade as configurações: nome de placa não
    /// garante nada (há placas novas sem encoder e notebooks com HEVC desligado de fábrica).
    pub fn open(gpu: &Gpu, c: &Config, size: (u32, u32)) -> Result<Self> {
        let codecs: &[Codec] = match c.codec {
            Some(Codec::Av1) => &[Codec::Av1, Codec::Hevc, Codec::H264],
            Some(Codec::Hevc) => &[Codec::Hevc, Codec::H264],
            // Encoders H.264 de placa costumam parar em 4096 px (ultrawide 5K passa disso).
            None if size.0 > 4096 || size.1 > 4096 => &[Codec::Hevc, Codec::H264],
            // Automático é H.264: abre em qualquer lugar. HEVC/AV1 são escolha consciente.
            _ => &[Codec::H264],
        };
        let mut errors = vec![];
        for hardware in [true, false] {
            if hardware && c.software {
                continue;
            }
            for &codec in codecs {
                for a in enumerate(codec, hardware, gpu) {
                    match Self::start(&a, codec, hardware, gpu, c, size, &Tune::new(hardware, c, size)) {
                        Ok(e) => return Ok(e),
                        Err(e) => {
                            errors.push(format!("{}: {e:#}", friendly_name(&a)));
                            let _ = unsafe { a.ShutdownObject() };
                        }
                    }
                }
            }
        }
        bail!("nenhum encoder funcionou. {}", errors.join("; "))
    }

    #[allow(clippy::too_many_arguments)]
    fn start(
        a: &IMFActivate,
        codec: Codec,
        hardware: bool,
        gpu: &Gpu,
        c: &Config,
        (w, h): (u32, u32),
        tune: &Tune,
    ) -> Result<Self> {
        let bitrate = c.bitrate(codec, w, h);
        unsafe {
            let mft: IMFTransform = a.ActivateObject().context("ativar")?;
            let mut manager = None;
            let mut events = None;
            if let Ok(attrs) = mft.GetAttributes() {
                if attrs.GetUINT32(&MF_TRANSFORM_ASYNC).unwrap_or(0) != 0 {
                    attrs.SetUINT32(&MF_TRANSFORM_ASYNC_UNLOCK, 1)?;
                    events = Some(mft.cast::<IMFMediaEventGenerator>()?);
                }
                let _ = attrs.SetUINT32(&MF_LOW_LATENCY, tune.low_latency as u32);
            }
            if hardware {
                let mut token = 0;
                MFCreateDXGIDeviceManager(&mut token, &mut manager)?;
                let m = manager.as_ref().unwrap();
                m.ResetDevice(&gpu.device, token)?;
                mft.ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER, m.as_raw() as usize)
                    .context("não aceita Direct3D 11")?;
            }
            let api = mft.cast::<ICodecAPI>().ok();
            let set =
                |k: &GUID, v: u32| api.as_ref().is_some_and(|a| a.SetValue(k, &ui4(v)).is_ok());
            // VBR com teto: cenas paradas gastam pouco e explosões não estouram o arquivo.
            let mode = |m: eAVEncCommonRateControlMode| {
                set(&CODECAPI_AVEncCommonRateControlMode, m.0 as u32)
            };
            let fixed = match c.rate {
                Rate::Vbr => false,
                Rate::Cbr => mode(eAVEncCommonRateControlMode_CBR),
                Rate::Quality => {
                    mode(eAVEncCommonRateControlMode_Quality)
                        && set(&CODECAPI_AVEncCommonQuality, c.quality_level)
                }
            };
            // Driver que recusa o modo pedido cai aqui também.
            if !fixed && mode(eAVEncCommonRateControlMode_PeakConstrainedVBR) {
                set(
                    &CODECAPI_AVEncCommonMaxBitRate,
                    bitrate.saturating_mul(3) / 2,
                );
            }
            if let Some(a) = &api {
                // Alguns drivers só escutam o pedido por aqui: sem ele, seguram vários quadros.
                let _ = a.SetValue(&CODECAPI_AVLowLatencyMode, &boolean(tune.low_latency));
            }
            set(&CODECAPI_AVEncCommonMeanBitRate, bitrate);
            set(&CODECAPI_AVEncMPVGOPSize, c.fps * tune.gop_secs);
            // Sem B-frames: replay corta em qualquer chave e o MP4 não precisa reordenar.
            set(&CODECAPI_AVEncMPVDefaultBPictureCount, 0);
            set(&CODECAPI_AVEncCommonQualityVsSpeed, tune.effort);
            if let (Some(a), Some(on), Codec::H264) = (&api, tune.cabac, codec) {
                let _ = a.SetValue(&CODECAPI_AVEncH264CABACEnable, &boolean(on));
            }
            if let Some(n) = tune.threads {
                set(&CODECAPI_AVEncNumWorkerThreads, n);
            }
            if let Some(n) = tune.refs {
                set(&CODECAPI_AVEncVideoMaxNumRefFrame, n);
            }

            let ids = (&mut [0u32], &mut [0u32]);
            // E_NOTIMPL é a resposta normal para "os fluxos são 0 e 0", única forma que tratamos.
            let _ = mft.GetStreamIDs(ids.0, ids.1);
            if (ids.0[0], ids.1[0]) != (0, 0) {
                bail!("identificadores de fluxo incomuns");
            }
            let common = |t: &IMFMediaType, sub: GUID| -> windows::core::Result<()> {
                t.SetGUID(&MF_MT_MAJOR_TYPE, &MFMediaType_Video)?;
                t.SetGUID(&MF_MT_SUBTYPE, &sub)?;
                t.SetUINT64(&MF_MT_FRAME_SIZE, pack(w, h))?;
                t.SetUINT64(&MF_MT_FRAME_RATE, pack(c.fps, 1))?;
                t.SetUINT64(&MF_MT_PIXEL_ASPECT_RATIO, pack(1, 1))?;
                t.SetUINT32(&MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive.0 as u32)?;
                t.SetUINT32(&MF_MT_VIDEO_NOMINAL_RANGE, MFNominalRange_16_235.0 as u32)?;
                t.SetUINT32(&MF_MT_YUV_MATRIX, MFVideoTransferMatrix_BT709.0 as u32)?;
                t.SetUINT32(&MF_MT_VIDEO_PRIMARIES, MFVideoPrimaries_BT709.0 as u32)?;
                t.SetUINT32(&MF_MT_TRANSFER_FUNCTION, MFVideoTransFunc_709.0 as u32)
            };
            let out = MFCreateMediaType()?;
            common(&out, subtype(codec))?;
            out.SetUINT32(&MF_MT_AVG_BITRATE, bitrate)?;
            let profile = match codec {
                Codec::H264 => match c.profile {
                    Profile::High => eAVEncH264VProfile_High.0 as u32,
                    Profile::Main => eAVEncH264VProfile_Main.0 as u32,
                    Profile::Baseline => eAVEncH264VProfile_Base.0 as u32,
                },
                Codec::Hevc => eAVEncH265VProfile_Main_420_8.0 as u32,
                Codec::Av1 => eAVEncAV1VProfile_Main_420_8.0 as u32,
            };
            out.SetUINT32(&MF_MT_MPEG2_PROFILE, profile)?;
            mft.SetOutputType(0, &out, 0).context("formato de saída")?;
            let inp = MFCreateMediaType()?;
            common(&inp, MFVideoFormat_NV12)?;
            mft.SetInputType(0, &inp, 0).context("formato de entrada")?;
            // Usos de textura que o encoder prefere na entrada.
            let bind = mft
                .GetInputStreamAttributes(0)
                .and_then(|a| a.GetUINT32(&MF_SA_D3D11_BINDFLAGS))
                .unwrap_or(0);
            let info = mft.GetOutputStreamInfo(0)?;
            mft.ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0)?;
            mft.ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0)?;
            Ok(Self {
                out_type: mft.GetOutputCurrentType(0).unwrap_or(out),
                mft,
                api,
                _manager: manager,
                name: friendly_name(a),
                codec,
                hardware,
                bitrate,
                events,
                out_size: info.cbSize.max(w * h * 3 / 2),
                provides_samples: info.dwFlags
                    & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES.0
                        | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES.0) as u32
                    != 0,
                size: (w, h),
                fps: c.fps,
                gop: tune.gop_secs as i64 * TICKS,
                pool: vec![],
                lent: Vec::with_capacity(32),
                bind,
                last_key: None,
            })
        }
    }

    /// Há driver que aceita a configuração e falha ao receber o primeiro quadro. Ainda não há nada
    /// gravado, então o processador assume, no mesmo formato, e o usuário é avisado.
    pub fn run_or_cpu(
        self,
        gpu: &Gpu,
        c: &Config,
        tx: Sender<Msg>,
        rx: &Receiver<Msg>,
        sink: SyncSender<SinkMsg>,
        shared: &Shared,
    ) -> Result<()> {
        let (hardware, codec, size) = (self.hardware, self.codec, self.size);
        let mut working = false;
        let error = match self.run(gpu, tx.clone(), rx, sink.clone(), shared, &mut working) {
            Err(e) if hardware && !working => e,
            r => return r,
        };
        let c = Config { software: true, codec: Some(codec), ..c.clone() };
        let cpu = match Self::open(gpu, &c, size) {
            // O destino já espera pacotes neste formato.
            Ok(e) if e.codec == codec => e,
            _ => return Err(error),
        };
        sys::set_priority(c.priority, false);
        warn("software_encoder", format!("{error:#}"));
        cpu.run(gpu, tx, rx, sink, shared, &mut working)
    }

    /// Laço do encoder. `configured` vira verdadeiro quando o primeiro quadro sai. Dorme enquanto não há trabalho; acorda uma vez por segundo só para vigiar.
    pub fn run(
        mut self,
        gpu: &Gpu,
        tx: Sender<Msg>,
        rx: &Receiver<Msg>,
        sink: SyncSender<SinkMsg>,
        shared: &Shared,
        configured: &mut bool,
    ) -> Result<()> {
        if let Some(g) = &self.events {
            let cb: IMFAsyncCallback = Events {
                source: AnyThread(g.clone()),
                tx,
            }
            .into();
            unsafe { g.BeginGetEvent(&cb, None) }?;
        }
        let mut readback = if self.hardware {
            None
        } else {
            Some(Readback::new(gpu, self.size.0, self.size.1)?)
        };
        let mut waiting: VecDeque<(Arc<Slot>, i64, i64)> = VecDeque::new();
        // Só os horários, para medir atraso: quem segura a textura é a amostra.
        let mut in_flight: VecDeque<(i64, i64)> = VecDeque::new();
        let mut progress = sys::now();
        // Encoder por CPU: quadro já copiado da placa, à espera do próximo para ser lido.
        let mut copied: Option<(i64, i64)> = None;
        let mut credits = 0u32;
        let mut newest = i64::MIN / 2;
        loop {
            let mut have_output = false;
            let asleep = sys::now();
            let msg = match rx.recv_timeout(Duration::from_secs(1)) {
                Ok(m) => Some(m),
                Err(RecvTimeoutError::Timeout) => None,
                Err(e) => return Err(e.into()),
            };
            let now = sys::now();
            if (waiting.is_empty() && in_flight.is_empty())
                || now - asleep > 3 * TICKS
                || shared.idle.load(Ordering::Relaxed)
            {
                // Nada pendente, o PC que congelou, ou uma pausa: sem quadro novo, o encoder pode
                // segurar o último sem estar travado.
                progress = now;
            } else if now - progress > if *configured { STUCK } else { STUCK_AT_START } {
                // Desmontar um encoder travado pode travar também: o processo vai sair mesmo.
                std::mem::forget(self);
                bail!("o encoder parou de responder");
            }
            let Some(msg) = msg else { continue };
            match msg {
                Msg::Quit => return Ok(()),
                Msg::Frame { slot, pts, at } => {
                    if pts - newest > TICKS / 2 {
                        // Voltou de uma pausa: o quadro de antes dela viraria o começo do trecho novo,
                        // e o tempo parado contaria como atraso.
                        copied = None;
                        in_flight.clear();
                    }
                    newest = pts;
                    waiting.push_back((slot, pts, at));
                }
                Msg::Key => self.force_key(),
                Msg::Event(e) if e == METransformNeedInput.0 as u32 => credits += 1,
                Msg::Event(e) if e == METransformHaveOutput.0 as u32 => have_output = true,
                // Sem `events`, é a despedida do encoder de placa que este substituiu.
                Msg::Event(e) if e == MEError.0 as u32 && self.events.is_some() => bail!("o encoder parou de responder"),
                Msg::Event(_) => {}
            }
            self.lent.retain(|l| !l.back());
            while !waiting.is_empty() && (self.events.is_none() || credits > 0) {
                let (slot, mut pts, mut at) = waiting.pop_front().unwrap();
                let sample = match &mut readback {
                    None => self.sample(slot, pts)?,
                    Some(r) => {
                        // Lê sempre o quadro anterior, que a placa já terminou: ler este agora
                        // faria a placa parar para esperar, e o jogo junto.
                        r.copy(gpu, &slot.tex);
                        drop(slot);
                        let Some(before) = copied.replace((pts, at)) else { continue };
                        (pts, at) = before;
                        self.memory_sample(gpu, r, pts)?
                    }
                };
                unsafe { self.mft.ProcessInput(0, &sample, 0) }.context("enviar quadro")?;
                credits = credits.saturating_sub(1);
                in_flight.push_back((pts, at));
                if self.events.is_none() {
                    while self.output(&mut in_flight, &sink, shared, configured)? {}
                }
            }
            if have_output {
                self.output(&mut in_flight, &sink, shared, configured)?;
                progress = sys::now();
            } else if self.events.is_none() {
                progress = sys::now();
            }
        }
    }

    fn force_key(&self) {
        if let Some(a) = &self.api {
            let _ = unsafe { a.SetValue(&CODECAPI_AVEncVideoForceKeyFrame, &ui4(1)) };
        }
    }

    /// Amostra que aponta direto para a textura.
    fn sample(&mut self, slot: Arc<Slot>, pts: i64) -> Result<IMFSample> {
        unsafe {
            let b = MFCreateDXGISurfaceBuffer(
                &<windows::Win32::Graphics::Direct3D11::ID3D11Texture2D as Interface>::IID,
                &slot.tex,
                0,
                false,
            )?;
            b.SetCurrentLength(b.cast::<IMF2DBuffer>()?.GetContiguousLength()?)?;
            self.lend(b, slot, pts)
        }
    }

    /// Amostra em RAM com o quadro copiado antes do último.
    fn memory_sample(&mut self, gpu: &Gpu, r: &Readback, pts: i64) -> Result<IMFSample> {
        let n = self.size.0 * self.size.1 * 3 / 2;
        unsafe {
            let free = self.pool.iter().position(|(_, used)| Arc::strong_count(used) == 1);
            let i = match free {
                Some(i) => i,
                None => {
                    self.pool.push((MFCreateMemoryBuffer(n)?, Arc::new(())));
                    self.pool.len() - 1
                }
            };
            let (b, used) = &self.pool[i];
            let mut p = std::ptr::null_mut();
            b.Lock(&mut p, None, None)?;
            let done = r.read(gpu, std::slice::from_raw_parts_mut(p, n as usize));
            b.Unlock()?;
            done?;
            b.SetCurrentLength(n)?;
            let (b, used) = (b.clone(), used.clone());
            self.lend(b, used, pts)
        }
    }

    /// Devolver a saída não prova que o encoder largou a entrada: a placa pode ainda usá-la como
    /// referência. Por isso guardamos cada amostra até ele soltar a dele.
    unsafe fn lend(&mut self, buffer: IMFMediaBuffer, hold: Arc<impl Send + Sync + 'static>, pts: i64) -> Result<IMFSample> {
        let sample = MFCreateSample()?;
        sample.AddBuffer(&buffer)?;
        sample.SetSampleTime(pts)?;
        sample.SetSampleDuration(TICKS / self.fps as i64)?;
        let alone = refs(&buffer);
        self.lent.push(Lent { sample: sample.clone(), buffer, alone, _hold: hold });
        Ok(sample)
    }

    /// `false` quando não há nada pronto.
    fn output(
        &mut self,
        in_flight: &mut VecDeque<(i64, i64)>,
        sink: &SyncSender<SinkMsg>,
        shared: &Shared,
        configured: &mut bool,
    ) -> Result<bool> {
        let sample = unsafe {
            let mut out = [MFT_OUTPUT_DATA_BUFFER::default()];
            if !self.provides_samples {
                let s = MFCreateSample()?;
                s.AddBuffer(&MFCreateMemoryBuffer(self.out_size)?)?;
                out[0].pSample = ManuallyDrop::new(Some(s));
            }
            let mut status = 0;
            let r = self.mft.ProcessOutput(0, &mut out, &mut status);
            let [o] = out;
            drop(ManuallyDrop::into_inner(o.pEvents));
            let s = ManuallyDrop::into_inner(o.pSample);
            match r {
                Ok(()) => s.ok_or_else(|| anyhow!("o encoder não devolveu dados"))?,
                Err(e) if e.code() == MF_E_TRANSFORM_NEED_MORE_INPUT => return Ok(false),
                Err(e) if e.code() == MF_E_TRANSFORM_STREAM_CHANGE => {
                    self.out_type = self.mft.GetOutputAvailableType(0, 0)?;
                    self.mft.SetOutputType(0, &self.out_type, 0)?;
                    return Ok(true);
                }
                Err(e) => return Err(e).context("receber quadro"),
            }
        };
        let (data, pts, key) = unsafe {
            let b = sample.ConvertToContiguousBuffer()?;
            let (mut p, mut n) = (std::ptr::null_mut(), 0);
            b.Lock(&mut p, None, Some(&mut n))?;
            let v = std::slice::from_raw_parts(p, n as usize).to_vec();
            b.Unlock()?;
            (
                v,
                sample.GetSampleTime()?,
                sample.GetUINT32(&MFSampleExtension_CleanPoint).unwrap_or(0) != 0,
            )
        };
        while let Some((_, at)) = in_flight.pop_front_if(|f| f.0 <= pts) {
            shared
                .latency
                .fetch_max((sys::now() - at).max(0) as u64, Ordering::Relaxed);
        }
        // O encoder pode ignorar o intervalo pedido; replay e recuperação dependem dele.
        match &mut self.last_key {
            _ if key => self.last_key = Some((pts, false)),
            Some((at, asked @ false)) if pts - *at > self.gop + TICKS / 2 => {
                *asked = true;
                self.force_key();
            }
            _ => {}
        }
        if !*configured && key {
            let config = decoder_config(self.codec, &data)
                .or_else(|| decoder_config(self.codec, &self.header()?))
                .context("o encoder não informou os parâmetros do vídeo")?;
            sink.send(SinkMsg::VideoConfig(config))?;
            *configured = true;
        }
        if *configured {
            sink.send(SinkMsg::Packet(Packet {
                track: 0,
                pts,
                key,
                data: to_sample(self.codec, &data).into(),
            }))?;
        }
        Ok(true)
    }

    fn header(&self) -> Option<Vec<u8>> {
        unsafe {
            let t = self
                .mft
                .GetOutputCurrentType(0)
                .unwrap_or_else(|_| self.out_type.clone());
            let mut b = vec![0; t.GetBlobSize(&MF_MT_MPEG_SEQUENCE_HEADER).ok()? as usize];
            t.GetBlob(&MF_MT_MPEG_SEQUENCE_HEADER, &mut b, None).ok()?;
            Some(b)
        }
    }
}

impl Drop for Encoder {
    fn drop(&mut self) {
        unsafe {
            let _ = self.mft.ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
            let _ = self.mft.ProcessMessage(MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
            if let Ok(s) = self.mft.cast::<IMFShutdown>() {
                let _ = s.Shutdown();
            }
        }
    }
}

/// Quantas referências um objeto COM tem agora.
fn refs(o: &impl Interface) -> u32 {
    let one = ManuallyDrop::new(o.clone());
    // SAFETY: devolve exatamente a referência que o `clone` acima acrescentou.
    unsafe { (o.assume_vtable::<windows::core::IUnknown>().Release)(one.as_raw()) }
}

/// Amostra entregue ao encoder e o que ela não deixa reaproveitar (textura ou buffer).
struct Lent {
    sample: IMFSample,
    buffer: IMFMediaBuffer,
    /// Referências do buffer antes de o encoder ver a amostra.
    alone: u32,
    _hold: Arc<dyn std::any::Any + Send + Sync>,
}
impl Lent {
    /// Só nós temos a amostra e ninguém mais tem o buffer: o encoder largou os dois.
    /// `MFCreateTrackedSample` avisaria sozinha, mas com o encoder por CPU o aviso nunca veio.
    fn back(&self) -> bool {
        refs(&self.sample) == 1 && refs(&self.buffer) <= self.alone
    }
}

/// O gerador de eventos do Media Foundation é chamado de threads do próprio Windows.
struct AnyThread<T>(T);
// SAFETY: a documentação do Media Foundation define IMFMediaEventGenerator como livre de thread.
unsafe impl<T> Send for AnyThread<T> {}
unsafe impl<T> Sync for AnyThread<T> {}

/// Repassa os eventos do encoder de hardware para a mesma fila dos quadros.
#[implement(IMFAsyncCallback)]
struct Events {
    source: AnyThread<IMFMediaEventGenerator>,
    tx: Sender<Msg>,
}
impl IMFAsyncCallback_Impl for Events_Impl {
    fn GetParameters(&self, _: *mut u32, _: *mut u32) -> windows::core::Result<()> {
        Err(windows::Win32::Foundation::E_NOTIMPL.into())
    }
    fn Invoke(&self, r: Ref<IMFAsyncResult>) -> windows::core::Result<()> {
        unsafe {
            let kind = self
                .source
                .0
                .EndGetEvent(r.as_ref())
                .and_then(|e| e.GetType())
                .unwrap_or(MEError.0 as u32);
            if self.tx.send(Msg::Event(kind)).is_ok() && kind != MEError.0 as u32 {
                let me: IMFAsyncCallback = self.to_interface();
                self.source.0.BeginGetEvent(&me, None)?;
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// O encoder por CPU precisa devolver cada buffer; senão a memória cresce um quadro por quadro.
    #[test]
    fn every_buffer_comes_back() {
        crate::com_init();
        unsafe { MFStartup(MF_VERSION, MFSTARTUP_LITE) }.unwrap();
        let gpu = Gpu::for_monitor(sys::monitors()[0].handle).unwrap();
        let c = Config { software: true, fps: 30, ..Default::default() };
        let mut e = Encoder::open(&gpu, &c, (640, 360)).unwrap();
        let mut r = Readback::new(&gpu, 640, 360).unwrap();
        let mut conv = crate::gpu::Converter::new(&gpu, 640, 360, e.bind).unwrap();
        let slot = conv.free_slot(&gpu).unwrap();
        let shared = Shared { t0: 0, quit: false.into(), idle: false.into(), frames: 0.into(), repeated: 0.into(), dropped: 0.into(), latency: 0.into() };
        let (tx, rx) = std::sync::mpsc::sync_channel(4096);
        let (mut flight, mut configured) = (VecDeque::new(), false);
        for i in 0..90 {
            e.lent.retain(|l| !l.back());
            r.copy(&gpu, &slot.tex);
            let s = e.memory_sample(&gpu, &r, i * TICKS / 30).unwrap();
            unsafe { e.mft.ProcessInput(0, &s, 0) }.unwrap();
            drop(s);
            while e.output(&mut flight, &tx, &shared, &mut configured).unwrap() {}
        }
        drop(tx);
        assert!(rx.iter().filter(|m| matches!(m, SinkMsg::Packet(_))).count() > 60);
        println!("buffers: {}, emprestados: {}", e.pool.len(), e.lent.len());
        assert!(e.pool.len() <= 12, "{} buffers para 90 quadros", e.pool.len());
    }

    /// O driver aceita tudo e falha no primeiro quadro: a gravação começa mesmo assim.
    #[test]
    fn the_cpu_takes_over_a_broken_encoder() {
        crate::com_init();
        unsafe { MFStartup(MF_VERSION, MFSTARTUP_LITE) }.unwrap();
        let gpu = Gpu::for_monitor(sys::monitors()[0].handle).unwrap();
        let c = Config { software: true, fps: 30, ..Default::default() };
        let mut e = Encoder::open(&gpu, &c, (640, 360)).unwrap();
        e.hardware = true;
        unsafe { e.mft.SetInputType(0, None, 0) }.unwrap();
        let mut conv = crate::gpu::Converter::new(&gpu, 640, 360, e.bind).unwrap();
        let shared = Shared { t0: 0, quit: false.into(), idle: false.into(), frames: 0.into(), repeated: 0.into(), dropped: 0.into(), latency: 0.into() };
        let (tx, rx) = std::sync::mpsc::channel();
        let (sink, out) = std::sync::mpsc::sync_channel(4096);
        let slot = conv.free_slot(&gpu).unwrap();
        for i in 0..30 {
            tx.send(Msg::Frame { slot: slot.clone(), pts: i * TICKS / 30, at: 0 }).unwrap();
        }
        tx.send(Msg::Quit).unwrap();
        e.run_or_cpu(&gpu, &c, tx, &rx, sink, &shared).unwrap();
        let n = out.iter().filter(|m| matches!(m, SinkMsg::Packet(_))).count();
        assert!(n > 15, "{n} pacotes de 30 quadros");
    }

    /// Compara ajustes do encoder por CPU em uma cena sintética. Demorado: só com `--ignored`.
    /// `cargo test --release -p lume-rec bench -- --ignored --nocapture`
    #[test]
    #[ignore]
    fn bench_software_h264() {
        use std::{io::Write, process::Command, time::Instant};
        crate::com_init();
        unsafe { MFStartup(MF_VERSION, MFSTARTUP_LITE) }.unwrap();
        let gpu = Gpu::for_monitor(sys::monitors()[0].handle).unwrap();
        let dir = std::env::temp_dir();
        for (w, h, fps, frames) in [(1280u32, 720u32, 60u32, 240usize), (1920, 1080, 60, 240)] {
            let raw = dir.join("bench.yuv");
            // Parecida com um jogo: cenário com detalhe em várias escalas (como na natureza) correndo
            // para o lado, um personagem que se mexe e um painel parado por cima.
            let layer = |n: u32, k: u32| format!(
                "color=gray:s={}x{}:r={fps},noise=c0s=70:c1s=18:c2s=18:allf=p:all_seed={k},scale={w}x{h}:flags=bicubic,setsar=1,format=yuv420p[l{k}]",
                (w / n) & !1, (h / n) & !1
            );
            let scene = format!(
                "{};{};{};{};[l1][l2]blend=all_mode=average[a];[l3][l4]blend=all_mode=average[b];[a][b]blend=all_mode=average,eq=contrast=2.2,\
                 trim=end_frame=1,loop=-1:1:0,setpts=N/{fps}/TB,scroll=h=0.004:v=0.0007[m];\
                 testsrc2=s={}x{}:r={fps}[p];smptebars=s={}x{}:r={fps}[u];\
                 [m][p]overlay=x='(W-w)/2+W/4*sin(t*2)':y='(H-h)/2'[o];[o][u]overlay=20:H-h-20,format=nv12",
                layer(2, 1), layer(8, 2), layer(32, 3), layer(120, 4),
                (w / 8) & !1, (h / 5) & !1, (w / 4) & !1, (h / 8) & !1
            );
            let ok = Command::new("ffmpeg")
                .args(["-v", "error", "-y", "-filter_complex", &scene, "-frames:v", &frames.to_string(), "-f", "rawvideo"])
                .arg(&raw).status().unwrap().success();
            assert!(ok);
            let yuv = std::fs::read(&raw).unwrap();
            let size = (w * h * 3 / 2) as usize;
            let base = Tune { threads: None, ..Tune::new(false, &Config::default(), (w, h)) };
            let mut cases = vec![];
            for kbps in [6000u32, 10000] {
                for (name, t) in [
                    ("padrão", base.clone()),
                    ("1 thread", Tune { threads: Some(1), ..base.clone() }),
                    ("2 threads", Tune { threads: Some(2), ..base.clone() }),
                    ("3 threads", Tune { threads: Some(3), ..base.clone() }),
                ] {
                    cases.push((name, kbps, t));
                }
            }
            println!("== {w}x{h} {fps} fps, {frames} quadros");
            for (name, kbps, tune) in cases {
                let c = Config { fps, bitrate_kbps: kbps, ..Default::default() };
                let a = enumerate(Codec::H264, false, &gpu).remove(0);
                let mut e = Encoder::start(&a, Codec::H264, false, &gpu, &c, (w, h), &tune).unwrap();
                let shared = Shared { t0: 0, quit: false.into(), idle: false.into(), frames: 0.into(), repeated: 0.into(), dropped: 0.into(), latency: 0.into() };
                let (tx, rx) = std::sync::mpsc::sync_channel(4096);
                let (mut flight, mut configured) = (VecDeque::new(), false);
                let (wall, cpu) = (Instant::now(), sys::cpu_ms());
                for (i, f) in yuv.chunks_exact(size).enumerate() {
                    unsafe {
                        let b = MFCreateMemoryBuffer(size as u32).unwrap();
                        let mut p = std::ptr::null_mut();
                        b.Lock(&mut p, None, None).unwrap();
                        std::ptr::copy_nonoverlapping(f.as_ptr(), p, size);
                        b.Unlock().unwrap();
                        b.SetCurrentLength(size as u32).unwrap();
                        let s = MFCreateSample().unwrap();
                        s.AddBuffer(&b).unwrap();
                        s.SetSampleTime(i as i64 * TICKS / fps as i64).unwrap();
                        s.SetSampleDuration(TICKS / fps as i64).unwrap();
                        e.mft.ProcessInput(0, &s, 0).unwrap();
                    }
                    while e.output(&mut flight, &tx, &shared, &mut configured).unwrap() {}
                }
                unsafe { e.mft.ProcessMessage(MFT_MESSAGE_COMMAND_DRAIN, 0) }.unwrap();
                while e.output(&mut flight, &tx, &shared, &mut configured).unwrap() {}
                let (wall, cpu) = (wall.elapsed().as_secs_f64(), sys::cpu_ms() - cpu);
                drop(tx);
                let mp4 = dir.join("bench.mp4");
                let mut file = None;
                let mut n = 0;
                let mut bytes = 0;
                for m in rx {
                    match m {
                        SinkMsg::VideoConfig(config) => {
                            let t = lume_core::mp4::Track::Video { codec: Codec::H264, width: w, height: h, fps, config };
                            file = Some(lume_core::mp4::Mp4Writer::new(std::fs::File::create(&mp4).unwrap(), vec![t]).unwrap());
                        }
                        SinkMsg::Packet(p) => {
                            n += 1;
                            bytes += p.data.len();
                            file.as_mut().unwrap().push(0, p.pts, p.key, &p.data).unwrap();
                        }
                        _ => {}
                    }
                }
                file.unwrap().finish().unwrap();
                let o = Command::new("ffmpeg")
                    .args(["-hide_banner", "-i", mp4.to_str().unwrap(), "-f", "rawvideo", "-pix_fmt", "nv12", "-s", &format!("{w}x{h}"), "-r", &fps.to_string(), "-i", raw.to_str().unwrap()])
                    .args(["-lavfi", "[0:v]format=yuv420p,split[a][b];[1:v]format=yuv420p,split[c][d];[a][c]ssim;[b][d]psnr", "-f", "null", "-"])
                    .output().unwrap();
                let text = String::from_utf8_lossy(&o.stderr).to_string();
                let get = |k: &str| text.rsplit(k).next().unwrap().split_whitespace().next().unwrap().to_string();
                println!(
                    "BENCH {name:<20} pedido {kbps:>5} real {:>5} kbps  psnr {} ssim {}  {:.1} ms/quadro CPU {:.1}  quadros {n}",
                    (bytes * 8) as f64 as u64 * fps as u64 / n.max(1) as u64 / 1000,
                    get("average:"), get("All:"), wall * 1000.0 / frames as f64, cpu / frames as f64
                );
                std::io::stdout().flush().unwrap();
            }
        }
    }
}
