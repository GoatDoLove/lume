//! Atalhos globais como texto ("Ctrl+Alt+F9") e de volta.

use slint::{platform::Key, SharedString};

/// Nome, código virtual do Windows, tecla do Slint. `alone`: pode ser usada sem modificador.
const NAMED: &[(&str, u32, Key)] = &[
    ("Insert", 0x2D, Key::Insert),
    ("Home", 0x24, Key::Home),
    ("End", 0x23, Key::End),
    ("PageUp", 0x21, Key::PageUp),
    ("PageDown", 0x22, Key::PageDown),
    ("Pause", 0x13, Key::Pause),
    ("ScrollLock", 0x91, Key::ScrollLock),
];

fn function_keys() -> impl Iterator<Item = (String, u32, SharedString)> {
    use Key::*;
    [F1, F2, F3, F4, F5, F6, F7, F8, F9, F10, F11, F12, F13, F14, F15, F16, F17, F18, F19, F20, F21, F22, F23, F24]
        .into_iter()
        .enumerate()
        .map(|(i, k)| (format!("F{}", i + 1), 0x70 + i as u32, k.into()))
}

/// Modificadores no formato do `RegisterHotKey` e o código da tecla.
pub fn parse(s: &str) -> Option<(u32, u32)> {
    let mut mods = 0;
    let mut parts = s.split('+').map(str::trim).peekable();
    while let Some(p) = parts.next() {
        if parts.peek().is_some() {
            mods |= match p.to_lowercase().as_str() {
                "alt" => 1,
                "ctrl" => 2,
                "shift" => 4,
                "win" => 8,
                _ => return None,
            };
            continue;
        }
        let named = NAMED.iter().find(|k| k.0.eq_ignore_ascii_case(p)).map(|k| k.1);
        let function = || function_keys().find(|k| k.0.eq_ignore_ascii_case(p)).map(|k| k.1);
        if let Some(vk) = named.or_else(function) {
            return Some((mods, vk));
        }
        // Letra ou número sozinho roubaria a digitação do PC inteiro.
        let c = p.chars().next()?.to_ascii_uppercase();
        return (p.len() == 1 && c.is_ascii_alphanumeric() && mods & 0b1011 != 0).then_some((mods, c as u32));
    }
    None
}

/// Traduz a tecla apertada na tela de ajustes. `None` se ela não serve de atalho.
pub fn from_event(text: &str, ctrl: bool, alt: bool, shift: bool) -> Option<String> {
    let named = NAMED.iter().find(|k| SharedString::from(k.2) == text).map(|k| k.0.to_string());
    let name = named.or_else(|| function_keys().find(|k| k.2 == text).map(|k| k.0)).or_else(|| Some(text.to_uppercase()))?;
    let mut s = String::new();
    for (on, m) in [(ctrl, "Ctrl+"), (alt, "Alt+"), (shift, "Shift+")] {
        if on {
            s += m;
        }
    }
    s += &name;
    parse(&s).map(|_| s)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip_and_rejections() {
        assert_eq!(parse("Alt+F9"), Some((1, 0x78)));
        assert_eq!(parse("ctrl + shift + r"), Some((6, 'R' as u32)));
        assert_eq!(parse("Insert"), Some((0, 0x2D)));
        for bad in ["R", "Shift+R", "", "Alt+", "Foo+F1", "Ctrl+Ç"] {
            assert_eq!(parse(bad), None, "{bad}");
        }
        let f10: SharedString = Key::F10.into();
        assert_eq!(from_event(&f10, false, true, false).as_deref(), Some("Alt+F10"));
        assert_eq!(from_event("r", true, false, true).as_deref(), Some("Ctrl+Shift+R"));
        assert_eq!(from_event("r", false, false, false), None);
        let control: SharedString = Key::Control.into();
        assert_eq!(from_event(&control, true, false, false), None, "só o modificador ainda não é atalho");
    }
}
