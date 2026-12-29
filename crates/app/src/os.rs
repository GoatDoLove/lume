//! Tudo que o app pede ao Windows. Em outros sistemas há só o mínimo para compilar os testes.

#[cfg(windows)]
pub use win::*;

#[cfg(not(windows))]
pub use other::*;

#[cfg(windows)]
mod win {
    use crate::{control::Cue, keys};
    pub use lume_rec::sys::{free_space, fullscreen_game};
    use lume_rec::sys::{height, monitors, width};
    use std::{
        ffi::OsStr,
        os::windows::{ffi::OsStrExt, process::CommandExt},
        path::{Path, PathBuf},
        process::Command,
        sync::{mpsc::sync_channel, OnceLock},
    };
    use windows::{
        core::{h, w, HSTRING, PCWSTR},
        ApplicationModel::{Activation::ActivationKind, AppInstance, StartupTask},
        Win32::{
            Foundation::*,
            Media::Audio::{PlaySoundW, SND_ASYNC, SND_MEMORY, SND_NODEFAULT},
            Storage::Packaging::Appx::GetCurrentPackageFullName,
            System::{Com::*, Registry::*, Threading::*},
            UI::{Input::KeyboardAndMouse::*, Shell::*, WindowsAndMessaging::*},
        },
    };

    fn known(id: *const windows::core::GUID) -> PathBuf {
        unsafe {
            let Ok(p) = SHGetKnownFolderPath(id, KNOWN_FOLDER_FLAG(0), None) else { return PathBuf::from("C:\\") };
            let s = p.to_string().unwrap_or_default();
            CoTaskMemFree(Some(p.0 as _));
            s.into()
        }
    }
    pub fn config_path() -> PathBuf {
        known(&FOLDERID_RoamingAppData).join("Lume").join("config.json")
    }
    /// Configuração de quando o programa se chamava Arrebol.
    pub fn old_config() -> PathBuf {
        known(&FOLDERID_RoamingAppData).join("Arrebol").join("config.json")
    }
    /// Devolve ao Windows a memória que a janela usou e ninguém mais toca.
    pub fn trim() {
        let _ = unsafe { SetProcessWorkingSetSize(GetCurrentProcess(), usize::MAX, usize::MAX) };
    }
    pub fn default_folder() -> PathBuf {
        known(&FOLDERID_Videos).join("Lume")
    }

    pub fn screen_size() -> (u32, u32) {
        monitors().first().map_or((1920, 1080), |m| (width(&m.rect), height(&m.rect)))
    }

    /// Tela principal sem a barra de tarefas: x, y, largura, altura.
    pub fn work_area() -> (i32, i32, u32, u32) {
        let mut r = RECT::default();
        let _ = unsafe { SystemParametersInfoW(SPI_GETWORKAREA, 0, Some(&mut r as *mut _ as _), SYSTEM_PARAMETERS_INFO_UPDATE_FLAGS(0)) };
        (r.left, r.top, width(&r), height(&r))
    }

    pub fn scale() -> f32 {
        unsafe { windows::Win32::UI::HiDpi::GetDpiForSystem() as f32 / 96.0 }
    }

    pub fn locale() -> String {
        let mut b = [0u16; 85];
        let n = unsafe { windows::Win32::Globalization::GetUserDefaultLocaleName(&mut b) };
        String::from_utf16_lossy(&b[..(n - 1).max(0) as usize])
    }

    pub fn recorder() -> Command {
        let exe = std::env::current_exe().unwrap_or_default().with_file_name("lume-rec.exe");
        let mut c = Command::new(exe);
        c.creation_flags(CREATE_NO_WINDOW.0);
        c
    }

    fn shell(file: &str, params: &str) {
        let (f, p) = (HSTRING::from(file), HSTRING::from(params));
        unsafe { ShellExecuteW(None, w!("open"), &f, &p, None, SW_SHOWNORMAL) };
    }
    pub fn open(path: &Path) {
        shell(&path.to_string_lossy(), "");
    }
    pub fn reveal(path: &Path) {
        // Caminho inteiro: pelo nome, o Windows aceitaria um "explorer.exe" plantado em outra pasta.
        let explorer = known(&FOLDERID_Windows).join("explorer.exe");
        shell(&explorer.to_string_lossy(), &format!("/select,\"{}\"", path.display()));
    }

    /// Diálogos do Windows em uma thread própria: na da interface, os atalhos parariam de responder.
    pub fn with_dialogs(f: impl FnOnce() + Send + 'static) {
        std::thread::spawn(move || unsafe {
            let _ = CoInitializeEx(None, COINIT_APARTMENTTHREADED);
            f();
            CoUninitialize();
        });
    }

    /// Manda para a Lixeira. Se não couber lá (pendrive, rede), o Windows pergunta antes de apagar;
    /// com `quiet`, usado pelo limite de espaço, nada pode aparecer sobre o jogo.
    pub fn trash(path: &Path, quiet: bool) -> bool {
        let extra = if quiet { FOF_NOERRORUI } else { FOF_WANTNUKEWARNING };
        let from: Vec<u16> = OsStr::new(path).encode_wide().chain([0, 0]).collect();
        let mut op = SHFILEOPSTRUCTW {
            hwnd: unsafe { GetForegroundWindow() },
            wFunc: FO_DELETE,
            pFrom: PCWSTR(from.as_ptr()),
            fFlags: (FOF_ALLOWUNDO | FOF_NOCONFIRMATION | extra | FOF_SILENT).0 as u16,
            ..Default::default()
        };
        unsafe { SHFileOperationW(&mut op) == 0 && !op.fAnyOperationsAborted.as_bool() }
    }

    pub fn pick_folder(current: &str) -> Option<String> {
        unsafe {
            let d: IFileOpenDialog = CoCreateInstance(&FileOpenDialog, None, CLSCTX_ALL).ok()?;
            d.SetOptions(d.GetOptions().ok()? | FOS_PICKFOLDERS | FOS_FORCEFILESYSTEM).ok()?;
            if let Ok(i) = SHCreateItemFromParsingName::<_, _, IShellItem>(&HSTRING::from(current), None) {
                let _ = d.SetFolder(&i);
            }
            let owner = GetForegroundWindow();
            d.Show(Some(owner)).ok()?;
            let p = d.GetResult().ok()?.GetDisplayName(SIGDN_FILESYSPATH).ok()?;
            let s = p.to_string().ok();
            CoTaskMemFree(Some(p.0 as _));
            s
        }
    }

    /// Traz nossa janela para a frente. Só na thread da interface.
    pub fn raise() {
        unsafe extern "system" fn each(h: HWND, _: LPARAM) -> windows::core::BOOL {
            if IsWindowVisible(h).as_bool() && lume_rec::sys::title(h) == "Lume" {
                let _ = SetForegroundWindow(h);
                return false.into();
            }
            true.into()
        }
        let _ = unsafe { EnumThreadWindows(GetCurrentThreadId(), Some(each), LPARAM(0)) };
    }

    /// Instalado pela Microsoft Store: lá o registro do app é só dele, e o Windows não lê o `Run`.
    fn packaged() -> bool {
        let mut n = 0;
        unsafe { GetCurrentPackageFullName(&mut n, None) != APPMODEL_ERROR_NO_PACKAGE }
    }

    /// O Windows abriu o app sozinho, ao ligar o PC.
    pub fn at_startup() -> bool {
        std::env::args().any(|a| a == "--tray")
            || packaged()
                && AppInstance::GetActivatedEventArgs().and_then(|a| a.Kind()).is_ok_and(|k| k == ActivationKind::StartupTask)
    }

    /// A janela que o usuário está usando, fora as do Lume e do próprio Windows.
    pub fn front_window() -> Option<isize> {
        lume_rec::sys::windows().first().map(|h| h.0 as isize)
    }

    pub fn autostart(on: bool) {
        if packaged() {
            // Em outra thread: a resposta não pode ser esperada na da interface.
            std::thread::spawn(move || {
                // O nome é o de `installer/msix/AppxManifest.xml`.
                let task = StartupTask::GetAsync(h!("Lume")).and_then(|t| t.join());
                let r = task.and_then(|t| if on { t.RequestEnableAsync()?.join().map(|_| ()) } else { t.Disable() });
                if let Err(e) = r {
                    eprintln!("abrir com o Windows: {e}");
                }
            });
            return;
        }
        let key = w!("Software\\Microsoft\\Windows\\CurrentVersion\\Run");
        unsafe {
            if on {
                let exe = std::env::current_exe().unwrap_or_default();
                let v: Vec<u16> = OsStr::new(&format!("\"{}\" --tray", exe.display())).encode_wide().chain([0]).collect();
                let _ = RegSetKeyValueW(HKEY_CURRENT_USER, key, w!("Lume"), REG_SZ.0, Some(v.as_ptr() as _), v.len() as u32 * 2);
            } else {
                let _ = RegDeleteKeyValueW(HKEY_CURRENT_USER, key, w!("Lume"));
            }
        }
    }

    /// Dois tons curtos, gerados aqui: subindo ao começar, descendo ao parar.
    pub fn cue(c: Cue) {
        static WAVS: OnceLock<[Vec<u8>; 5]> = OnceLock::new();
        let all = WAVS.get_or_init(|| [tone(&[660.0, 880.0]), tone(&[880.0, 587.0]), tone(&[988.0, 1319.0]), tone(&[523.0]), tone(&[523.0, 784.0])]);
        let wav = &all[c as usize];
        let _ = unsafe { PlaySoundW(PCWSTR(wav.as_ptr() as _), None, SND_MEMORY | SND_ASYNC | SND_NODEFAULT) };
    }

    fn tone(notes: &[f32]) -> Vec<u8> {
        const RATE: u32 = 24_000;
        let n = RATE as usize / 11;
        let mut pcm = vec![];
        for f in notes {
            for i in 0..n {
                let fade = (i.min(n - i) as f32 / 240.0).min(1.0) * (1.0 - i as f32 / n as f32 * 0.6);
                let s = (i as f32 / RATE as f32 * f * std::f32::consts::TAU).sin() * fade * 0.16;
                pcm.extend_from_slice(&((s * 32767.0) as i16).to_le_bytes());
            }
        }
        let mut w = b"RIFF".to_vec();
        w.extend_from_slice(&(36 + pcm.len() as u32).to_le_bytes());
        w.extend_from_slice(b"WAVEfmt \x10\0\0\0\x01\0\x01\0");
        w.extend_from_slice(&RATE.to_le_bytes());
        w.extend_from_slice(&(RATE * 2).to_le_bytes());
        w.extend_from_slice(b"\x02\0\x10\0data");
        w.extend_from_slice(&(pcm.len() as u32).to_le_bytes());
        w.extend_from_slice(&pcm);
        w
    }

    /// Atalhos globais em uma thread própria, que dorme até uma tecla registrada.
    pub struct Hotkeys(u32);
    static WANTED: std::sync::Mutex<Vec<String>> = std::sync::Mutex::new(vec![]);
    impl Hotkeys {
        /// `pressed` recebe a posição do atalho; `busy`, o texto de um que outro programa já usa.
        pub fn start(pressed: impl Fn(usize) + Send + 'static, busy: impl Fn(String) + Send + 'static) -> Self {
            let (tx, rx) = sync_channel(1);
            std::thread::spawn(move || unsafe {
                let mut m = MSG::default();
                // Cria a fila de mensagens antes de alguém postar nela.
                let _ = PeekMessageW(&mut m, None, 0, 0, PM_NOREMOVE);
                let _ = tx.send(GetCurrentThreadId());
                let mut active = 0;
                while GetMessageW(&mut m, None, 0, 0).0 > 0 {
                    match m.message {
                        WM_HOTKEY => pressed(m.wParam.0),
                        WM_APP => {
                            for i in 0..active {
                                let _ = UnregisterHotKey(None, i);
                            }
                            let wanted = WANTED.lock().unwrap().clone();
                            active = wanted.len() as i32;
                            for (i, k) in wanted.iter().enumerate() {
                                let Some((mods, vk)) = keys::parse(k) else { continue };
                                if RegisterHotKey(None, i as i32, HOT_KEY_MODIFIERS(mods) | MOD_NOREPEAT, vk).is_err() {
                                    busy(k.clone());
                                }
                            }
                        }
                        _ => {}
                    }
                }
            });
            Self(rx.recv().unwrap_or(0))
        }
        pub fn set(&self, keys: Vec<String>) {
            *WANTED.lock().unwrap() = keys;
            let _ = unsafe { PostThreadMessageW(self.0, WM_APP, WPARAM(0), LPARAM(0)) };
        }
    }

    /// `false` se já há um Lume aberto; nesse caso ele é avisado para aparecer.
    pub fn single_instance(show: impl Fn() + Send + 'static) -> bool {
        unsafe {
            let Ok(e) = CreateEventW(None, false, false, w!("Local\\LumeMostrar")) else { return true };
            if GetLastError() == ERROR_ALREADY_EXISTS {
                // Sem isto o Windows não deixa o outro processo vir para a frente.
                let _ = AllowSetForegroundWindow(ASFW_ANY);
                let _ = SetEvent(e);
                return false;
            }
            let e = e.0 as isize;
            std::thread::spawn(move || {
                while WaitForSingleObject(HANDLE(e as _), INFINITE) == WAIT_OBJECT_0 {
                    show();
                }
            });
            true
        }
    }
}

#[cfg(not(windows))]
mod other {
    use crate::control::Cue;
    use std::path::{Path, PathBuf};
    pub fn config_path() -> PathBuf {
        std::env::temp_dir().join("lume/config.json")
    }
    pub fn default_folder() -> PathBuf {
        std::env::temp_dir().join("lume/videos")
    }
    pub fn screen_size() -> (u32, u32) {
        (1920, 1080)
    }
    pub fn scale() -> f32 {
        1.0
    }
    pub fn work_area() -> (i32, i32, u32, u32) {
        (0, 0, 1920, 1080)
    }
    pub fn recorder() -> std::process::Command {
        std::process::Command::new("lume-rec")
    }
    pub fn free_space(_: &str) -> Option<u64> {
        None
    }
    pub fn fullscreen_game() -> Option<isize> {
        None
    }
    pub fn open(_: &Path) {}
    pub fn reveal(_: &Path) {}
    pub fn trash(_: &Path, _: bool) -> bool {
        false
    }
    pub fn raise() {}
    pub fn trim() {}
    pub fn old_config() -> PathBuf {
        std::env::temp_dir().join("lume/antigo.json")
    }
    pub fn with_dialogs(f: impl FnOnce() + Send + 'static) {
        f()
    }
    pub fn pick_folder(_: &str) -> Option<String> {
        None
    }
    pub fn autostart(_: bool) {}
    pub fn front_window() -> Option<isize> {
        None
    }
    pub fn at_startup() -> bool {
        std::env::args().any(|a| a == "--tray")
    }
    pub fn cue(_: Cue) {}
    pub struct Hotkeys;
    impl Hotkeys {
        pub fn start(_: impl Fn(usize) + Send + 'static, _: impl Fn(String) + Send + 'static) -> Self {
            Self
        }
        pub fn set(&self, _: Vec<String>) {}
    }
    pub fn single_instance(_: impl Fn() + Send + 'static) -> bool {
        true
    }
}
