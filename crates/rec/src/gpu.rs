//! Direct3D 11: dispositivo e a única passada de GPU do gravador (recorte + escala + BGRA→NV12).

use crate::sys;
use anyhow::{anyhow, bail, Context, Result};
use std::sync::Arc;
use windows::{
    core::{s, Interface, PCSTR},
    Win32::{
        Foundation::{HMODULE, LUID, RECT},
        Graphics::{
            Direct3D::{Fxc::D3DCompile, *},
            Direct3D11::*,
            Dxgi::{Common::*, *},
            Gdi::HMONITOR,
        },
    },
};

pub struct Gpu {
    pub device: ID3D11Device,
    pub ctx: ID3D11DeviceContext,
    lock: ID3D11Multithread,
    pub name: String,
    pub luid: LUID,
    /// Saída (monitor) deste adaptador, quando ele é dono do monitor pedido.
    pub output: Option<IDXGIOutput1>,
}

impl Gpu {
    /// Usa a placa que é dona do monitor: em notebooks híbridos isso evita uma cópia pelo PCIe.
    pub fn for_monitor(monitor: HMONITOR) -> Result<Self> {
        let factory: IDXGIFactory1 = unsafe { CreateDXGIFactory1() }.context("DXGI")?;
        let mut first = None;
        for i in 0.. {
            let Ok(adapter) = (unsafe { factory.EnumAdapters1(i) }) else {
                break;
            };
            for o in 0.. {
                let Ok(out) = (unsafe { adapter.EnumOutputs(o) }) else {
                    break;
                };
                if unsafe { out.GetDesc() }.is_ok_and(|d| d.Monitor == monitor) {
                    return Self::open(&adapter, Some(out.cast()?));
                }
            }
            first.get_or_insert(adapter);
        }
        Self::open(
            &first.ok_or_else(|| anyhow!("nenhum adaptador de vídeo"))?,
            None,
        )
    }

    fn open(adapter: &IDXGIAdapter1, output: Option<IDXGIOutput1>) -> Result<Self> {
        let desc = unsafe { adapter.GetDesc1() }?;
        let (mut device, mut ctx) = (None, None);
        let levels = [D3D_FEATURE_LEVEL_11_1, D3D_FEATURE_LEVEL_11_0];
        let mut hr = Ok(());
        // Sem suporte a vídeo no driver ainda dá para gravar com o encoder por CPU.
        for flags in [
            D3D11_CREATE_DEVICE_BGRA_SUPPORT | D3D11_CREATE_DEVICE_VIDEO_SUPPORT,
            D3D11_CREATE_DEVICE_BGRA_SUPPORT,
        ] {
            hr = unsafe {
                D3D11CreateDevice(
                    adapter,
                    D3D_DRIVER_TYPE_UNKNOWN,
                    HMODULE::default(),
                    flags,
                    Some(&levels),
                    D3D11_SDK_VERSION,
                    Some(&mut device),
                    None,
                    Some(&mut ctx),
                )
            };
            if hr.is_ok() {
                break;
            }
        }
        hr.context("Direct3D 11")?;
        let (device, ctx): (ID3D11Device, ID3D11DeviceContext) = (device.unwrap(), ctx.unwrap());
        // O encoder usa o mesmo dispositivo em outra thread.
        let lock = ctx.cast::<ID3D11Multithread>()?;
        let _ = unsafe { lock.SetMultithreadProtected(true) };
        // Nossa passada é minúscula, mas espera na fila do jogo. Falha sem privilégio: tudo bem.
        let _ = unsafe { device.cast::<IDXGIDevice>()?.SetGPUThreadPriority(5) };
        let end = desc
            .Description
            .iter()
            .position(|c| *c == 0)
            .unwrap_or(desc.Description.len());
        Ok(Self {
            device,
            ctx,
            lock,
            name: String::from_utf16_lossy(&desc.Description[..end]),
            luid: desc.AdapterLuid,
            output,
        })
    }
}

/// Reserva o contexto da GPU para uma sequência de comandos.
pub struct Alone<'a>(&'a ID3D11Multithread);
impl Drop for Alone<'_> {
    fn drop(&mut self) {
        unsafe { self.0.Leave() }
    }
}
impl Gpu {
    fn alone(&self) -> Alone<'_> {
        unsafe { self.lock.Enter() };
        Alone(&self.lock)
    }

    /// Driver reiniciado, placa removida.
    pub fn lost(&self) -> bool {
        unsafe { self.device.GetDeviceRemovedReason() }.is_err()
    }

    /// Saída do monitor como ela está agora: a guardada envelhece quando a resolução muda.
    pub fn output_of(&self, monitor: HMONITOR) -> Option<IDXGIOutput1> {
        unsafe {
            let a = self.device.cast::<IDXGIDevice>().ok()?.GetAdapter().ok()?;
            (0..)
                .map_while(|i| a.EnumOutputs(i).ok())
                .find(|o| o.GetDesc().is_ok_and(|d| d.Monitor == monitor))?
                .cast()
                .ok()
        }
    }
}

/// Textura NV12 de destino. Está livre quando só o conjunto a referencia.
pub struct Slot {
    pub tex: ID3D11Texture2D,
    y: ID3D11RenderTargetView,
    uv: ID3D11RenderTargetView,
}

const SHADER: &str = r#"
cbuffer C : register(b0) { float4 src; float2 tap; float chroma; float pad; };
Texture2D t : register(t0);
SamplerState s : register(s0);
struct V { float4 pos : SV_Position; float2 uv : TEXCOORD; };
V vs(uint id : SV_VertexID) {
    V o; float2 p = float2((id << 1) & 2, id & 2);
    o.pos = float4(p * float2(2, -2) + float2(-1, 1), 0, 1); o.uv = p; return o;
}
// Quatro amostras bilineares: filtro de caixa quando reduz. Sem redução as quatro cairiam no mesmo
// ponto, e COPY lê uma só: é o caso comum, e poupa a memória da placa.
float3 fetch(float2 uv) {
#ifdef COPY
    return t.Sample(s, src.xy + uv * src.zw).rgb;
#else
    float2 p = src.xy + uv * src.zw;
    return (t.Sample(s, p + tap * float2(-1, -1)).rgb + t.Sample(s, p + tap * float2(1, -1)).rgb
          + t.Sample(s, p + tap * float2(-1, 1)).rgb + t.Sample(s, p + tap * float2(1, 1)).rgb) * 0.25;
#endif
}
// BT.709, faixa limitada.
float py(V i) : SV_Target { return dot(fetch(i.uv), float3(0.2126, 0.7152, 0.0722)) * (219.0/255) + 16.0/255; }
float2 puv(V i) : SV_Target {
    float3 c = fetch(i.uv - float2(chroma, 0));
    float y = dot(c, float3(0.2126, 0.7152, 0.0722));
    return float2((c.b - y) / 1.8556, (c.r - y) / 1.5748) * (224.0/255) + 128.0/255;
}
"#;

pub struct Converter {
    slots: Vec<Arc<Slot>>,
    vs: ID3D11VertexShader,
    /// Luma e croma, reduzindo e sem reduzir.
    shrink: [ID3D11PixelShader; 2],
    copy: [ID3D11PixelShader; 2],
    sampler: ID3D11SamplerState,
    cb: ID3D11Buffer,
    /// Última textura de origem e sua view: a duplicação devolve sempre a mesma.
    view: Option<(ID3D11Texture2D, ID3D11ShaderResourceView)>,
    bind: u32,
    width: u32,
    height: u32,
}

const MIN_SLOTS: usize = 6;
/// Encoders que seguram muitos quadros fazem o conjunto crescer até aqui.
const MAX_SLOTS: usize = 20;

impl Converter {
    /// `bind`: usos extras que o encoder pediu para as texturas de entrada.
    pub fn new(gpu: &Gpu, width: u32, height: u32, bind: u32) -> Result<Self> {
        let d = &gpu.device;
        // Nem todo driver aceita a combinação pedida; sem ela o encoder copia por conta própria.
        let bind = if Self::slot(d, width, height, bind).is_ok() { bind } else { 0 };
        let slots = (0..MIN_SLOTS)
            .map(|_| Self::slot(d, width, height, bind).map(Arc::new))
            .collect::<Result<_>>()?;
        let (mut vs, mut sampler, mut cb) = (None, None, None);
        let pixel = |entry, copy| -> Result<ID3D11PixelShader> {
            let mut p = None;
            unsafe { d.CreatePixelShader(&compile(entry, s!("ps_4_0"), copy)?, None, Some(&mut p)) }?;
            Ok(p.unwrap())
        };
        unsafe {
            d.CreateVertexShader(&compile(s!("vs"), s!("vs_4_0"), false)?, None, Some(&mut vs))?;
            let c = D3D11_TEXTURE_ADDRESS_CLAMP;
            d.CreateSamplerState(
                &D3D11_SAMPLER_DESC {
                    Filter: D3D11_FILTER_MIN_MAG_LINEAR_MIP_POINT,
                    AddressU: c,
                    AddressV: c,
                    AddressW: c,
                    MaxLOD: f32::MAX,
                    ComparisonFunc: D3D11_COMPARISON_NEVER,
                    ..Default::default()
                },
                Some(&mut sampler),
            )?;
            d.CreateBuffer(
                &D3D11_BUFFER_DESC {
                    ByteWidth: 32,
                    Usage: D3D11_USAGE_DEFAULT,
                    BindFlags: D3D11_BIND_CONSTANT_BUFFER.0 as u32,
                    ..Default::default()
                },
                None,
                Some(&mut cb),
            )?;
        }
        Ok(Self {
            slots,
            vs: vs.unwrap(),
            shrink: [pixel(s!("py"), false)?, pixel(s!("puv"), false)?],
            copy: [pixel(s!("py"), true)?, pixel(s!("puv"), true)?],
            sampler: sampler.unwrap(),
            cb: cb.unwrap(),
            view: None,
            bind,
            width,
            height,
        })
    }

    fn slot(d: &ID3D11Device, width: u32, height: u32, bind: u32) -> Result<Slot> {
        let desc = D3D11_TEXTURE2D_DESC {
            Width: width,
            Height: height,
            MipLevels: 1,
            ArraySize: 1,
            Format: DXGI_FORMAT_NV12,
            SampleDesc: DXGI_SAMPLE_DESC {
                Count: 1,
                Quality: 0,
            },
            Usage: D3D11_USAGE_DEFAULT,
            BindFlags: (D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE).0 as u32 | bind,
            ..Default::default()
        };
        let mut tex = None;
        unsafe { d.CreateTexture2D(&desc, None, Some(&mut tex)) }.context("textura NV12")?;
        let tex: ID3D11Texture2D = tex.unwrap();
        let view = |format| -> Result<ID3D11RenderTargetView> {
            let desc = D3D11_RENDER_TARGET_VIEW_DESC {
                Format: format,
                ViewDimension: D3D11_RTV_DIMENSION_TEXTURE2D,
                ..Default::default()
            };
            let mut v = None;
            unsafe { d.CreateRenderTargetView(&tex, Some(&desc), Some(&mut v)) }
                .context("plano NV12")?;
            Ok(v.unwrap())
        };
        Ok(Slot {
            y: view(DXGI_FORMAT_R8_UNORM)?,
            uv: view(DXGI_FORMAT_R8G8_UNORM)?,
            tex,
        })
    }

    /// `None` quando o encoder segura todas as texturas.
    pub fn free_slot(&mut self, gpu: &Gpu) -> Option<Arc<Slot>> {
        let free = self.slots.iter().find(|s| Arc::strong_count(s) == 1).cloned();
        if free.is_none() && self.slots.len() < MAX_SLOTS {
            let s = Self::slot(&gpu.device, self.width, self.height, self.bind).ok()?;
            self.slots.push(Arc::new(s));
            return self.slots.last().cloned();
        }
        free
    }

    /// Desenha `crop` de `src` centralizado no destino, com barras pretas se a proporção mudou.
    pub fn draw(
        &mut self,
        gpu: &Gpu,
        src: &ID3D11Texture2D,
        crop: RECT,
        slot: &Slot,
    ) -> Result<()> {
        if self.view.as_ref().map(|v| &v.0) != Some(src) {
            let mut v = None;
            unsafe { gpu.device.CreateShaderResourceView(src, None, Some(&mut v)) }
                .context("leitura da captura")?;
            self.view = Some((src.clone(), v.unwrap()));
        }
        let mut d = D3D11_TEXTURE2D_DESC::default();
        unsafe { src.GetDesc(&mut d) };
        let (cw, ch) = (sys::width(&crop) as f32, sys::height(&crop) as f32);
        if cw < 1.0 || ch < 1.0 {
            bail!("recorte vazio");
        }
        let scale = (self.width as f32 / cw).min(self.height as f32 / ch);
        // Alinhado a 2 px: os planos de luma e croma precisam concordar.
        let even = |v: f32| (v / 2.0).round() * 2.0;
        let (w, h) = (
            even(cw * scale).min(self.width as f32),
            even(ch * scale).min(self.height as f32),
        );
        let (x, y) = (
            even((self.width as f32 - w) / 2.0),
            even((self.height as f32 - h) / 2.0),
        );
        let (tw, th) = (d.Width as f32, d.Height as f32);
        let tap = |out: f32, inp: f32, tex: f32| {
            if inp > out * 1.01 {
                0.25 * inp / out / tex
            } else {
                0.0
            }
        };
        let c: [f32; 8] = [
            crop.left as f32 / tw,
            crop.top as f32 / th,
            cw / tw,
            ch / th,
            tap(w, cw, tw),
            tap(h, ch, th),
            0.5 / w,
            0.0,
        ];
        let [ps_y, ps_uv] = if c[4] == 0.0 && c[5] == 0.0 { &self.copy } else { &self.shrink };
        let ctx = &gpu.ctx;
        // O encoder usa o mesmo contexto em outra thread: a sequência inteira precisa ser só nossa.
        let _alone = gpu.alone();
        unsafe {
            ctx.UpdateSubresource(&self.cb, 0, None, c.as_ptr() as _, 0, 0);
            ctx.IASetPrimitiveTopology(D3D11_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
            ctx.VSSetShader(&self.vs, None);
            ctx.PSSetSamplers(0, Some(&[Some(self.sampler.clone())]));
            ctx.PSSetConstantBuffers(0, Some(&[Some(self.cb.clone())]));
            ctx.PSSetShaderResources(0, Some(&[Some(self.view.as_ref().unwrap().1.clone())]));
            for (rtv, ps, div, black) in [
                (&slot.y, ps_y, 1.0, [16.0 / 255.0, 0.0, 0.0, 0.0]),
                (
                    &slot.uv,
                    ps_uv,
                    2.0,
                    [128.0 / 255.0, 128.0 / 255.0, 0.0, 0.0],
                ),
            ] {
                ctx.OMSetRenderTargets(Some(&[Some(rtv.clone())]), None);
                if w < self.width as f32 || h < self.height as f32 {
                    ctx.ClearRenderTargetView(rtv, &black);
                }
                ctx.RSSetViewports(Some(&[D3D11_VIEWPORT {
                    TopLeftX: x / div,
                    TopLeftY: y / div,
                    Width: w / div,
                    Height: h / div,
                    MinDepth: 0.0,
                    MaxDepth: 1.0,
                }]));
                ctx.PSSetShader(ps, None);
                ctx.Draw(3, 0);
            }
            ctx.OMSetRenderTargets(None, None);
            ctx.PSSetShaderResources(0, Some(&[None]));
            ctx.Flush();
        }
        Ok(())
    }
}

fn compile(entry: PCSTR, target: PCSTR, copy: bool) -> Result<Vec<u8>> {
    let (mut code, mut err): (Option<ID3DBlob>, Option<ID3DBlob>) = (None, None);
    let bytes = |b: &ID3DBlob| {
        unsafe { std::slice::from_raw_parts(b.GetBufferPointer() as *const u8, b.GetBufferSize()) }
            .to_vec()
    };
    // A lista de definições acaba em uma entrada vazia.
    let defines = [
        D3D_SHADER_MACRO { Name: s!("COPY"), Definition: s!("1") },
        D3D_SHADER_MACRO::default(),
    ];
    let r = unsafe {
        D3DCompile(
            SHADER.as_ptr() as _,
            SHADER.len(),
            None,
            Some(defines[!copy as usize..].as_ptr()),
            None,
            entry,
            target,
            0,
            0,
            &mut code,
            Some(&mut err),
        )
    };
    if let Err(e) = r {
        bail!(
            "shader: {e} {}",
            err.map(|b| String::from_utf8_lossy(&bytes(&b)).to_string())
                .unwrap_or_default()
        );
    }
    Ok(bytes(&code.unwrap()))
}

/// Cópia de uma textura NV12 para a RAM, para o encoder por CPU.
pub struct Readback {
    /// Uma recebe a cópia nova enquanto a outra é lida.
    staging: [ID3D11Texture2D; 2],
    newest: usize,
    width: usize,
    height: usize,
}

impl Readback {
    pub fn new(gpu: &Gpu, width: u32, height: u32) -> Result<Self> {
        let desc = D3D11_TEXTURE2D_DESC {
            Width: width,
            Height: height,
            MipLevels: 1,
            ArraySize: 1,
            Format: DXGI_FORMAT_NV12,
            SampleDesc: DXGI_SAMPLE_DESC {
                Count: 1,
                Quality: 0,
            },
            Usage: D3D11_USAGE_STAGING,
            CPUAccessFlags: D3D11_CPU_ACCESS_READ.0 as u32,
            ..Default::default()
        };
        let new = || -> Result<ID3D11Texture2D> {
            let mut t = None;
            unsafe { gpu.device.CreateTexture2D(&desc, None, Some(&mut t)) }
                .context("textura de leitura")?;
            Ok(t.unwrap())
        };
        Ok(Self {
            staging: [new()?, new()?],
            newest: 0,
            width: width as usize,
            height: height as usize,
        })
    }

    /// Pede a cópia; ela acontece na placa, sem esperar.
    pub fn copy(&mut self, gpu: &Gpu, src: &ID3D11Texture2D) {
        self.newest ^= 1;
        unsafe {
            gpu.ctx.CopyResource(&self.staging[self.newest], src);
            gpu.ctx.Flush();
        }
    }

    /// Lê a penúltima cópia. `dst` recebe NV12 compacto: `width * height * 3 / 2` bytes.
    pub fn read(&self, gpu: &Gpu, dst: &mut [u8]) -> Result<()> {
        let staging = &self.staging[self.newest ^ 1];
        let mut m = D3D11_MAPPED_SUBRESOURCE::default();
        unsafe {
            gpu.ctx
                .Map(staging, 0, D3D11_MAP_READ, 0, Some(&mut m))?;
            let pitch = m.RowPitch as usize;
            for (row, out) in dst
                .chunks_exact_mut(self.width)
                .take(self.height * 3 / 2)
                .enumerate()
            {
                std::ptr::copy_nonoverlapping(
                    (m.pData as *const u8).add(row * pitch),
                    out.as_mut_ptr(),
                    self.width,
                );
            }
            gpu.ctx.Unmap(staging, 0);
        }
        Ok(())
    }
}
