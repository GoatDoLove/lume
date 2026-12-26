//! Duas formas de ver a tela, nenhuma toca no processo do jogo:
//!
//! * Desktop Duplication (DDA): lê o monitor. Relatos públicos indicam que preserva a apresentação
//!   direta (G-Sync/FreeSync) em tela cheia; funciona acima de 60 fps em qualquer Windows 10.
//! * Windows Graphics Capture (WGC): lê uma janela, mesmo encoberta por outras.

use crate::{gpu::Gpu, sys};
use anyhow::{bail, Context, Result};
use lume_core::{config::*, TICKS};
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc,
};
use windows::{
    core::{h, IInspectable, Interface, HSTRING},
    Foundation::{Metadata::ApiInformation, TypedEventHandler},
    Graphics::{
        Capture::*, DirectX::Direct3D11::IDirect3DDevice, DirectX::DirectXPixelFormat, SizeInt32,
    },
    Win32::{
        Foundation::{HWND, RECT},
        Graphics::{
            Direct3D11::*,
            Dxgi::{Common::*, *},
        },
        System::WinRT::{
            Direct3D11::{CreateDirect3D11DeviceFromDXGIDevice, IDirect3DDxgiInterfaceAccess},
            Graphics::Capture::IGraphicsCaptureItemInterop,
        },
        UI::WindowsAndMessaging::{GetForegroundWindow, IsWindow},
    },
};

/// Alvo já resolvido.
#[derive(Clone)]
pub struct Subject {
    pub hwnd: Option<HWND>,
    pub monitor: sys::Monitor,
    pub name: String,
}

impl Subject {
    pub fn resolve(target: Target) -> Result<Self> {
        let all = sys::monitors();
        let primary = all.first().cloned().context("nenhum monitor")?;
        let window = |h: HWND| -> Option<Self> {
            Some(Self {
                hwnd: Some(h),
                monitor: sys::monitor_of(h)?,
                name: sys::title(h),
            })
        };
        let screen = |m: sys::Monitor| Self {
            hwnd: None,
            monitor: m,
            name: String::new(),
        };
        Ok(match target {
            Target::Monitor(i) => screen(all.get(i).cloned().unwrap_or(primary)),
            Target::Window(h) => {
                let h = HWND(h as _);
                if !unsafe { IsWindow(Some(h)) }.as_bool() {
                    bail!("window_closed");
                }
                window(h).context("janela sem monitor")?
            }
            // A primeira da ordem Z é a que está na frente; nossa própria janela nunca entra na lista.
            Target::Foreground => sys::windows()
                .first()
                .and_then(|h| window(*h))
                .unwrap_or_else(|| screen(primary)),
        })
    }

    pub fn size(&self) -> (u32, u32) {
        let r = self
            .hwnd
            .and_then(sys::client_rect)
            .unwrap_or(self.monitor.rect);
        (sys::width(&r), sys::height(&r))
    }

    pub fn gone(&self) -> bool {
        self.hwnd
            .is_some_and(|h| !unsafe { IsWindow(Some(h)) }.as_bool())
    }

    /// Ordem de preferência; o motor tenta a próxima se a primeira não abrir ou não der quadros.
    pub fn backends(&self, c: &Config) -> Vec<Backend> {
        use Backend::*;
        match c.backend {
            Wgc => vec![Wgc],
            Dda => vec![Dda],
            // O DDA não desenha o cursor no quadro; quem quer cursor vai de WGC.
            Auto if c.cursor => vec![Wgc, Dda],
            Auto if self.hwnd.is_none_or(sys::covers_monitor) => vec![Dda, Wgc],
            Auto => vec![Wgc, Dda],
        }
    }
}

pub enum Capture {
    Wgc(Wgc),
    Dda(Dda),
}

impl Capture {
    pub fn open(backend: Backend, gpu: &Gpu, s: &Subject, c: &Config) -> Result<Self> {
        Ok(match backend {
            Backend::Dda => Self::Dda(Dda::new(gpu, s)?),
            _ => Self::Wgc(Wgc::new(gpu, s, c)?),
        })
    }
    pub fn name(&self) -> &'static str {
        match self {
            Self::Wgc(_) => "Windows Graphics Capture",
            Self::Dda(_) => "Desktop Duplication",
        }
    }
    /// Entrega o quadro mais novo a `f`, se houver. A textura só vale durante a chamada.
    pub fn grab(
        &mut self,
        gpu: &Gpu,
        f: &mut dyn FnMut(&ID3D11Texture2D, RECT) -> Result<()>,
    ) -> Result<bool> {
        match self {
            Self::Wgc(c) => c.grab(f),
            Self::Dda(c) => c.grab(gpu, f),
        }
    }
    pub fn closed(&self) -> bool {
        matches!(self, Self::Wgc(c) if c.closed.load(Ordering::Relaxed))
    }
    /// O jogo foi para outro monitor, que esta captura não enxerga.
    pub fn moved(&self) -> bool {
        matches!(self, Self::Dda(c) if c.moved)
    }
}

pub struct Wgc {
    device: IDirect3DDevice,
    pool: Direct3D11CaptureFramePool,
    session: GraphicsCaptureSession,
    size: SizeInt32,
    hwnd: Option<HWND>,
    closed: Arc<AtomicBool>,
}

impl Wgc {
    fn new(gpu: &Gpu, s: &Subject, c: &Config) -> Result<Self> {
        if !GraphicsCaptureSession::IsSupported().unwrap_or(false) {
            bail!("Windows Graphics Capture indisponível");
        }
        let interop = windows::core::factory::<GraphicsCaptureItem, IGraphicsCaptureItemInterop>()?;
        let item: GraphicsCaptureItem = match s.hwnd {
            Some(h) => unsafe { interop.CreateForWindow(h) },
            None => unsafe { interop.CreateForMonitor(s.monitor.handle) },
        }
        .context("item de captura")?;
        let device: IDirect3DDevice =
            unsafe { CreateDirect3D11DeviceFromDXGIDevice(&gpu.device.cast::<IDXGIDevice>()?) }?
                .cast()?;
        let size = item.Size()?;
        let pool = Direct3D11CaptureFramePool::CreateFreeThreaded(
            &device,
            DirectXPixelFormat::B8G8R8A8UIntNormalized,
            2,
            size,
        )?;
        let session = pool.CreateCaptureSession(&item)?;
        let closed = Arc::new(AtomicBool::new(false));
        let flag = closed.clone();
        item.Closed(
            &TypedEventHandler::<GraphicsCaptureItem, IInspectable>::new(move |_, _| {
                flag.store(true, Ordering::Relaxed);
                Ok(())
            }),
        )?;
        // Propriedades que só existem em alguns Windows: pergunta antes, nunca olha o número da versão.
        let has = |p: &HSTRING| {
            ApiInformation::IsPropertyPresent(
                h!("Windows.Graphics.Capture.GraphicsCaptureSession"),
                p,
            )
            .unwrap_or(false)
        };
        if has(h!("IsCursorCaptureEnabled")) {
            let _ = session.SetIsCursorCaptureEnabled(c.cursor);
        }
        if has(h!("IsBorderRequired")) {
            let _ = session.SetIsBorderRequired(false);
        }
        if has(h!("MinUpdateInterval")) {
            // Metade do intervalo: pedir o intervalo exato faz perder quadros por arredondamento.
            let half = (TICKS / c.fps as i64 / 2).max(10_000);
            let _ = session.SetMinUpdateInterval(windows::Foundation::TimeSpan { duration: half });
        }
        session.StartCapture()?;
        Ok(Self {
            device,
            pool,
            session,
            size,
            hwnd: s.hwnd,
            closed,
        })
    }

    fn grab(&mut self, f: &mut dyn FnMut(&ID3D11Texture2D, RECT) -> Result<()>) -> Result<bool> {
        let mut last = None;
        while let Ok(n) = self.pool.TryGetNextFrame() {
            last = Some(n);
        }
        let Some(frame) = last else { return Ok(false) };
        let content = frame.ContentSize()?;
        let tex: ID3D11Texture2D = unsafe {
            frame
                .Surface()?
                .cast::<IDirect3DDxgiInterfaceAccess>()?
                .GetInterface()
        }?;
        let full = RECT {
            left: 0,
            top: 0,
            right: content.Width.min(self.size.Width),
            bottom: content.Height.min(self.size.Height),
        };
        // Janela sendo criada ou minimizada: sem imagem, mas ainda refaz o tamanho abaixo.
        let usable = full.right >= 16 && full.bottom >= 16;
        if usable {
            f(&tex, self.crop(full))?;
        }
        drop((tex, frame));
        if content != self.size && content.Width > 0 && content.Height > 0 {
            self.size = content;
            self.pool.Recreate(
                &self.device,
                DirectXPixelFormat::B8G8R8A8UIntNormalized,
                2,
                content,
            )?;
        }
        Ok(usable)
    }

    /// Tira barra de título e bordas.
    fn crop(&self, full: RECT) -> RECT {
        let Some((c, o)) = self
            .hwnd
            .and_then(|h| Some((sys::client_rect(h)?, sys::frame_rect(h)?)))
        else {
            return full;
        };
        let r = RECT {
            left: (c.left - o.left).clamp(0, full.right),
            top: (c.top - o.top).clamp(0, full.bottom),
            right: (c.right - o.left).clamp(0, full.right),
            bottom: (c.bottom - o.top).clamp(0, full.bottom),
        };
        if sys::width(&r) < 16 || sys::height(&r) < 16 {
            full
        } else {
            r
        }
    }
}

impl Drop for Wgc {
    fn drop(&mut self) {
        let _ = self.session.Close();
        let _ = self.pool.Close();
    }
}

pub struct Dda {
    dup: Option<IDXGIOutputDuplication>,
    retry_at: i64,
    /// O primeiro quadro após abrir vale mesmo sem apresentação nova (tela parada).
    first: bool,
    subject: Subject,
    moved: bool,
}

impl Dda {
    fn new(gpu: &Gpu, s: &Subject) -> Result<Self> {
        let output = gpu
            .output
            .clone()
            .context("o monitor não pertence a esta placa")?;
        let dup = unsafe { output.DuplicateOutput(&gpu.device) }.context("Desktop Duplication")?;
        let rot = unsafe { dup.GetDesc() }.Rotation;
        if rot != DXGI_MODE_ROTATION_IDENTITY && rot != DXGI_MODE_ROTATION_UNSPECIFIED {
            bail!("monitor girado"); // o WGC já entrega a imagem na orientação certa
        }
        Ok(Self {
            dup: Some(dup),
            retry_at: 0,
            first: true,
            subject: s.clone(),
            moved: false,
        })
    }

    fn grab(
        &mut self,
        gpu: &Gpu,
        f: &mut dyn FnMut(&ID3D11Texture2D, RECT) -> Result<()>,
    ) -> Result<bool> {
        let m = self.subject.monitor.rect;
        let mut crop = RECT {
            left: 0,
            top: 0,
            right: m.right - m.left,
            bottom: m.bottom - m.top,
        };
        if let Some(h) = self.subject.hwnd {
            // Gravando um jogo pelo monitor: se ele perde o foco, congela em vez de gravar
            // conversas e notificações que o usuário não pediu.
            if sys::pid_of(unsafe { GetForegroundWindow() }) != sys::pid_of(h) {
                return Ok(false);
            }
            // Sempre a posição atual: outra tela mudando de resolução desloca esta.
            let Some(now) = sys::monitor_of(h) else {
                return Ok(false);
            };
            if now.handle != self.subject.monitor.handle {
                self.moved = true;
                return Ok(false);
            }
            let m = now.rect;
            crop.right = m.right - m.left;
            crop.bottom = m.bottom - m.top;
            let Some(c) = sys::client_rect(h) else {
                return Ok(false);
            };
            crop = RECT {
                left: (c.left - m.left).clamp(0, crop.right),
                top: (c.top - m.top).clamp(0, crop.bottom),
                right: (c.right - m.left).clamp(0, crop.right),
                bottom: (c.bottom - m.top).clamp(0, crop.bottom),
            };
            if sys::width(&crop) < 16 || sys::height(&crop) < 16 {
                return Ok(false);
            }
        }
        if self.dup.is_none() {
            // Troca de resolução, UAC, tela de bloqueio: tenta de novo a cada 250 ms.
            if sys::now() < self.retry_at {
                return Ok(false);
            }
            self.retry_at = sys::now() + TICKS / 4;
            // A resolução pode ter mudado: o recorte deste quadro usou a antiga, vale do próximo.
            let handle = self.subject.monitor.handle;
            if let Some(m) = sys::monitors().into_iter().find(|m| m.handle == handle) {
                self.subject.monitor = m;
            }
            self.dup = gpu
                .output_of(handle)
                .and_then(|o| unsafe { o.DuplicateOutput(&gpu.device) }.ok());
            self.first = true;
            return Ok(false);
        }
        let Some(dup) = &self.dup else {
            return Ok(false);
        };
        let (mut info, mut res) = (DXGI_OUTDUPL_FRAME_INFO::default(), None);
        match unsafe { dup.AcquireNextFrame(0, &mut info, &mut res) } {
            Ok(()) => {}
            Err(e) if e.code() == DXGI_ERROR_WAIT_TIMEOUT => return Ok(false),
            Err(_) => {
                self.dup = None;
                return Ok(false);
            }
        }
        let mut done = Ok(());
        // LastPresentTime zerado: só o mouse se mexeu.
        let fresh = (info.LastPresentTime != 0 || self.first) && res.is_some();
        if fresh {
            self.first = false;
            done = res
                .unwrap()
                .cast::<ID3D11Texture2D>()
                .map_err(Into::into)
                .and_then(|t| f(&t, crop));
        }
        let _ = unsafe { dup.ReleaseFrame() };
        done.map(|_| fresh)
    }
}
