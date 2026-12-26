//! Relógio, janelas, monitores e outras miudezas do Win32.

use anyhow::{Context, Result};
use lume_core::{config::Priority, proto::Item, TICKS};
use std::sync::OnceLock;
use windows::{
    core::{BOOL, HSTRING, PWSTR},
    Win32::{
        Foundation::*,
        Graphics::{Dwm::*, Gdi::*},
        Storage::FileSystem::GetDiskFreeSpaceExW,
        System::{Performance::*, Power::*, ProcessStatus::*, SystemInformation::GetLocalTime, Threading::*},
        UI::WindowsAndMessaging::*,
    },
};

/// Relógio mestre: QPC em ticks de 100 ns, a mesma base dos carimbos do WASAPI.
pub fn now() -> i64 {
    static FREQ: OnceLock<i64> = OnceLock::new();
    let f = *FREQ.get_or_init(|| {
        let mut f = 0;
        let _ = unsafe { QueryPerformanceFrequency(&mut f) };
        f.max(1)
    });
    let mut c = 0;
    let _ = unsafe { QueryPerformanceCounter(&mut c) };
    (c as i128 * TICKS as i128 / f as i128) as i64
}

/// HANDLE que fecha sozinho.
pub struct Owned(pub HANDLE);
// SAFETY: eventos, temporizadores e processos podem ser usados de qualquer thread.
unsafe impl Send for Owned {}
unsafe impl Sync for Owned {}
impl Drop for Owned {
    fn drop(&mut self) {
        let _ = unsafe { CloseHandle(self.0) };
    }
}

pub fn event() -> Result<Owned> {
    Ok(Owned(unsafe { CreateEventW(None, false, false, None) }?))
}

/// Temporizador de alta resolução: acorda na hora sem mudar o relógio do sistema inteiro
/// (o velho `timeBeginPeriod(1)` gasta bateria e afeta os outros programas).
pub struct Timer(Owned);
impl Timer {
    pub fn new() -> Result<Self> {
        let h = unsafe {
            CreateWaitableTimerExW(
                None,
                None,
                CREATE_WAITABLE_TIMER_HIGH_RESOLUTION,
                TIMER_ALL_ACCESS.0,
            )
            .or_else(|_| CreateWaitableTimerExW(None, None, 0, TIMER_ALL_ACCESS.0))
        }
        .context("temporizador")?;
        Ok(Self(Owned(h)))
    }
    pub fn sleep_until(&self, at: i64) {
        let left = at - now();
        if left > 0 && unsafe { SetWaitableTimer(self.0 .0, &-left, 0, None, None, false) }.is_ok()
        {
            unsafe { WaitForSingleObject(self.0 .0, 1000) };
        }
    }
}

/// CPU gasta por este processo desde que nasceu, em ms, somando todos os núcleos.
pub fn cpu_ms() -> f64 {
    let mut t = [FILETIME::default(); 4];
    let [a, b, k, u] = &mut t;
    let _ = unsafe { GetProcessTimes(GetCurrentProcess(), a, b, k, u) };
    let v = |f: &FILETIME| (f.dwHighDateTime as u64) << 32 | f.dwLowDateTime as u64;
    (v(k) + v(u)) as f64 / 1e4
}

/// Memória que só este processo usa, em MB.
pub fn memory_mb() -> f32 {
    let mut m = PROCESS_MEMORY_COUNTERS_EX::default();
    let n = size_of_val(&m) as u32;
    let _ = unsafe { K32GetProcessMemoryInfo(GetCurrentProcess(), &mut m as *mut _ as _, n) };
    m.PrivateUsage as f32 / 1e6
}

pub fn cores() -> f64 {
    std::thread::available_parallelism().map_or(1.0, |n| n.get() as f64)
}

/// Com encoder de placa a CPU mal é usada, então vale passar na frente. Codificando na CPU,
/// passar na frente seria tirar do jogo.
pub fn set_priority(p: Priority, hardware: bool) {
    let class = match p {
        Priority::Auto if hardware => ABOVE_NORMAL_PRIORITY_CLASS,
        Priority::Auto | Priority::Normal => NORMAL_PRIORITY_CLASS,
        Priority::Low => BELOW_NORMAL_PRIORITY_CLASS,
        Priority::High => HIGH_PRIORITY_CLASS,
    };
    let _ = unsafe { SetPriorityClass(GetCurrentProcess(), class) };
}

/// Enquanto grava, o PC não dorme e a tela não apaga: jogar no controle não conta como atividade.
/// Vale para a thread que chamou.
pub fn stay_awake(on: bool) {
    let extra = if on { ES_SYSTEM_REQUIRED | ES_DISPLAY_REQUIRED } else { EXECUTION_STATE(0) };
    unsafe { SetThreadExecutionState(ES_CONTINUOUS | extra) };
}

pub fn free_space(dir: &str) -> Option<u64> {
    let mut free = 0;
    unsafe { GetDiskFreeSpaceExW(&HSTRING::from(dir), Some(&mut free), None, None) }.ok()?;
    Some(free)
}

/// ("2026-12-22", "14-30-05"), na hora local.
pub fn stamp() -> (String, String) {
    let t = unsafe { GetLocalTime() };
    (
        format!("{:04}-{:02}-{:02}", t.wYear, t.wMonth, t.wDay),
        format!("{:02}-{:02}-{:02}", t.wHour, t.wMinute, t.wSecond),
    )
}

#[derive(Clone)]
pub struct Monitor {
    pub handle: HMONITOR,
    pub rect: RECT,
    pub primary: bool,
}

pub fn monitors() -> Vec<Monitor> {
    unsafe extern "system" fn cb(m: HMONITOR, _: HDC, _: *mut RECT, out: LPARAM) -> BOOL {
        let out = &mut *(out.0 as *mut Vec<Monitor>);
        let mut i = MONITORINFO {
            cbSize: size_of::<MONITORINFO>() as u32,
            ..Default::default()
        };
        if GetMonitorInfoW(m, &mut i).as_bool() {
            out.push(Monitor {
                handle: m,
                rect: i.rcMonitor,
                primary: i.dwFlags & 1 != 0,
            });
        }
        true.into()
    }
    let mut v: Vec<Monitor> = vec![];
    let _ = unsafe { EnumDisplayMonitors(None, None, Some(cb), LPARAM(&mut v as *mut _ as isize)) };
    v.sort_by_key(|m| (!m.primary, m.rect.left, m.rect.top));
    v
}

pub fn monitor_of(hwnd: HWND) -> Option<Monitor> {
    let h = unsafe { MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST) };
    monitors().into_iter().find(|m| m.handle == h)
}

pub fn width(r: &RECT) -> u32 {
    (r.right - r.left).max(0) as u32
}
pub fn height(r: &RECT) -> u32 {
    (r.bottom - r.top).max(0) as u32
}

/// Área útil da janela (sem barra de título) em coordenadas de tela.
pub fn client_rect(hwnd: HWND) -> Option<RECT> {
    let (mut r, mut p) = (RECT::default(), POINT::default());
    unsafe {
        GetClientRect(hwnd, &mut r).ok()?;
        ClientToScreen(hwnd, &mut p).ok().ok()?;
    }
    (r.right > 0 && r.bottom > 0).then_some(RECT {
        left: p.x,
        top: p.y,
        right: p.x + r.right,
        bottom: p.y + r.bottom,
    })
}

/// Retângulo que a captura de janela devolve (sem a sombra).
pub fn frame_rect(hwnd: HWND) -> Option<RECT> {
    let mut r = RECT::default();
    unsafe {
        DwmGetWindowAttribute(
            hwnd,
            DWMWA_EXTENDED_FRAME_BOUNDS,
            &mut r as *mut _ as _,
            size_of::<RECT>() as u32,
        )
    }
    .ok()?;
    Some(r)
}

pub fn covers_monitor(hwnd: HWND) -> bool {
    let (Some(m), Some(c)) = (monitor_of(hwnd), client_rect(hwnd)) else {
        return false;
    };
    let r = m.rect;
    c.left <= r.left && c.top <= r.top && c.right >= r.right && c.bottom >= r.bottom
}

pub fn pid_of(hwnd: HWND) -> u32 {
    let mut pid = 0;
    unsafe { GetWindowThreadProcessId(hwnd, Some(&mut pid)) };
    pid
}

pub fn title(hwnd: HWND) -> String {
    let mut b = [0u16; 256];
    let n = unsafe { GetWindowTextW(hwnd, &mut b) };
    String::from_utf16_lossy(&b[..n.max(0) as usize])
        .trim()
        .to_string()
}

fn exe(pid: u32) -> Option<String> {
    // Só o necessário para ler o caminho: funciona com jogo elevado e não incomoda anti-cheat.
    let h = Owned(unsafe { OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid) }.ok()?);
    let (mut b, mut n) = ([0u16; 1024], 1024);
    unsafe { QueryFullProcessImageNameW(h.0, PROCESS_NAME_WIN32, PWSTR(b.as_mut_ptr()), &mut n) }
        .ok()?;
    let path = String::from_utf16_lossy(&b[..n as usize]);
    Some(path.rsplit('\\').next()?.to_string())
}

/// Programas que ocupam a tela inteira sem serem jogos.
const NOT_GAMES: &[&str] = &[
    "chrome.exe", "msedge.exe", "firefox.exe", "opera.exe", "brave.exe", "vivaldi.exe", "vlc.exe", "mpc-hc64.exe", "mpv.exe",
    "powerpnt.exe", "video.ui.exe", "microsoft.media.player.exe", "applicationframehost.exe", "windowsterminal.exe", "code.exe",
    "discord.exe", "obs64.exe", "mstsc.exe", "lockapp.exe", "steamwebhelper.exe",
];

/// O jogo em tela cheia à frente agora, se houver.
pub fn fullscreen_game() -> Option<isize> {
    let h = unsafe { GetForegroundWindow() };
    let game = windows().first() == Some(&h)
        && covers_monitor(h)
        && !exe(pid_of(h)).is_some_and(|e| NOT_GAMES.contains(&e.to_lowercase().as_str()));
    game.then_some(h.0 as isize)
}

/// Janelas que faz sentido gravar, da mais à frente para a mais ao fundo.
pub fn windows() -> Vec<HWND> {
    unsafe extern "system" fn cb(h: HWND, out: LPARAM) -> BOOL {
        (*(out.0 as *mut Vec<HWND>)).push(h);
        true.into()
    }
    let mut v: Vec<HWND> = vec![];
    let _ = unsafe { EnumWindows(Some(cb), LPARAM(&mut v as *mut _ as isize)) };
    v.retain(|&h| {
        let style = unsafe { GetWindowLongPtrW(h, GWL_EXSTYLE) } as u32;
        let mut cloaked = 0u32;
        let _ = unsafe { DwmGetWindowAttribute(h, DWMWA_CLOAKED, &mut cloaked as *mut _ as _, 4) };
        let shown = unsafe { IsWindowVisible(h).as_bool() && !IsIconic(h).as_bool() };
        shown
            && cloaked == 0
            && style & WS_EX_TOOLWINDOW.0 == 0
            && !title(h).is_empty()
            && client_rect(h).is_some_and(|r| width(&r) >= 64 && height(&r) >= 64)
            && !exe(pid_of(h)).is_some_and(|e| {
                let e = e.to_lowercase();
                e.starts_with("lume")
                    || matches!(
                        e.as_str(),
                        "explorer.exe" | "textinputhost.exe" | "searchhost.exe"
                    )
            })
    });
    v
}

pub fn window_items() -> Vec<Item> {
    windows()
        .into_iter()
        .map(|h| {
            let t = title(h);
            let name = match exe(pid_of(h)) {
                Some(e) => format!("{t} ({e})"),
                None => t,
            };
            Item {
                id: (h.0 as isize).to_string(),
                name,
            }
        })
        .collect()
}
