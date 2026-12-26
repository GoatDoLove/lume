//! "Testar este PC": roda o caminho de verdade (passada de GPU + encoder) o mais rápido que dá, em
//! cada formato, e mede quanto sobra. Uma linha JSON por formato.

use crate::{
    encoder::{Encoder, Msg},
    engine::{Shared, SinkMsg},
    gpu::{Converter, Gpu},
    sys,
};
use anyhow::{Context, Result};
use lume_core::{config::Config, proto::Trial, TICKS};
use std::{
    sync::mpsc::{channel, sync_channel},
    thread,
    time::Duration,
};
use windows::Win32::{
    Foundation::RECT,
    Graphics::{
        Direct3D11::*,
        Dxgi::Common::{DXGI_FORMAT_B8G8R8A8_UNORM, DXGI_SAMPLE_DESC},
    },
};

const W: u32 = 2048;
const H: u32 = 1152;

pub fn run() -> Result<()> {
    let monitor = sys::monitors().into_iter().next().context("nenhum monitor")?;
    let gpu = Gpu::for_monitor(monitor.handle)?;
    let scene = scene(&gpu)?;
    for (height, fps) in [(1080, 60), (1080, 30), (720, 60), (720, 30)] {
        let t = measure(&gpu, &scene, height, fps, false)?;
        println!("{}", serde_json::to_string(&t)?);
    }
    Ok(())
}

/// Imagem com ondas e grão fino: nem fácil nem impossível de comprimir.
fn scene(gpu: &Gpu) -> Result<ID3D11Texture2D> {
    let mut seed = 1u32;
    let mut px = Vec::with_capacity((W * H * 4) as usize);
    for y in 0..H {
        for x in 0..W {
            seed = seed.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            let grain = (seed >> 28) as f32;
            let (x, y) = (x as f32, y as f32);
            let v = 110.0 + 50.0 * (x / 37.0).sin() + 45.0 * (y / 23.0 + x / 91.0).cos() + grain;
            px.extend_from_slice(&[v as u8, (v * 0.8) as u8, (v * 0.6 + x / 32.0) as u8, 255]);
        }
    }
    let desc = D3D11_TEXTURE2D_DESC {
        Width: W,
        Height: H,
        MipLevels: 1,
        ArraySize: 1,
        Format: DXGI_FORMAT_B8G8R8A8_UNORM,
        SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
        BindFlags: D3D11_BIND_SHADER_RESOURCE.0 as u32,
        ..Default::default()
    };
    let data = D3D11_SUBRESOURCE_DATA { pSysMem: px.as_ptr() as _, SysMemPitch: W * 4, ..Default::default() };
    let mut t = None;
    unsafe { gpu.device.CreateTexture2D(&desc, Some(&data), Some(&mut t)) }?;
    t.context("textura")
}

fn measure(gpu: &Gpu, scene: &ID3D11Texture2D, height: u32, fps: u32, software: bool) -> Result<Trial> {
    let size = (height * 16 / 9, height);
    let c = Config { height, fps, software, ..Default::default() };
    let encoder = Encoder::open(gpu, &c, size)?;
    let hardware = encoder.hardware;
    let mut t = Trial { height, fps, encoder: encoder.name.clone(), hardware: encoder.hardware, ..Default::default() };
    let mut conv = Converter::new(gpu, size.0, size.1, encoder.bind)?;
    let shared = Shared {
        t0: sys::now(),
        quit: false.into(),
        idle: false.into(),
        frames: 0.into(),
        repeated: 0.into(),
        dropped: 0.into(),
        latency: 0.into(),
    };
    let (tx, rx) = channel();
    let (sink, out) = sync_channel(4096);
    let (result, working) = thread::scope(|s| {
        let (events, shared) = (tx.clone(), &shared);
        let worker = s.spawn(move || {
            crate::com_init();
            let mut working = false;
            let r = encoder.run(gpu, events, &rx, sink, shared, &mut working);
            (r, working)
        });
        let (mut sent, mut got) = (0i64, 0i64);
        // A primeira parte aquece encoder e placa e não conta.
        let (warm, end) = (sys::now() + TICKS * 4 / 10, sys::now() + TICKS * 18 / 10);
        let mut mark = None;
        while sys::now() < end && !worker.is_finished() {
            got += out.try_iter().filter(|m| matches!(m, SinkMsg::Packet(_))).count() as i64;
            if mark.is_none() && sys::now() >= warm {
                mark = Some((sys::now(), sys::cpu_ms(), got));
            }
            match conv.free_slot(gpu).filter(|_| sent - got < 8) {
                Some(slot) => {
                    let x = (sent * 3 % 120) as i32;
                    let crop = RECT { left: x, top: x / 3, right: x + 1920, bottom: x / 3 + 1080 };
                    conv.draw(gpu, scene, crop, &slot)?;
                    let _ = tx.send(Msg::Frame { slot, pts: sent * TICKS / fps as i64, at: sys::now() });
                    sent += 1;
                }
                None => thread::sleep(Duration::from_micros(300)),
            }
        }
        if let Some((at, cpu, before)) = mark {
            let n = (got - before).max(1) as f64;
            t.reach = (n * TICKS as f64 / (sys::now() - at) as f64) as f32;
            t.cpu = ((sys::cpu_ms() - cpu) / n * fps as f64 / 10.0 / sys::cores()) as f32;
        }
        let _ = tx.send(Msg::Quit);
        while !worker.is_finished() {
            // O encoder pode estar esperando lugar na fila.
            let _ = out.recv_timeout(Duration::from_millis(5));
        }
        worker.join().map_err(|_| anyhow::anyhow!("encoder"))
    })?;
    match result {
        // Como na gravação: se o encoder da placa nunca funcionou, é o processador que conta.
        Err(_) if hardware && !working => measure(gpu, scene, height, fps, true),
        r => r.map(|_| t),
    }
}
