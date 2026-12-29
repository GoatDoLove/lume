"""Teste do app inteiro no Windows: abre, grava pelo atalho global, salva replay, mede a memória.

Uso: python scripts/smoke_app.py <pasta com lume.exe e lume-rec.exe>
Usa a configuração real do usuário atual; rode em máquina de teste.
"""
import base64, ctypes, glob, io, json, os, subprocess, sys, time

BIN = os.path.abspath(sys.argv[1])
VID = os.path.join(os.environ["TEMP"], "lume-app")
CFG = os.path.join(os.environ["APPDATA"], "Lume", "config.json")
FAILS = []
TARGET = r"""
import tkinter as tk
r = tk.Tk(); r.title("Jogo Falso"); r.attributes("-fullscreen", True); c = tk.Canvas(r, bg="#3A1259", highlightthickness=0); c.pack(fill="both", expand=True)
b = c.create_rectangle(0, 100, 80, 200, fill="#FFB27A"); x = 0
def t():
    global x
    x = (x + 9) % 900; c.coords(b, x, 100, x + 80, 200); r.after(8, t)
t(); r.after(100, r.focus_force); r.mainloop()
"""


def check(ok, what):
    print(("  ok    " if ok else "  FALHA ") + what, flush=True)
    if not ok:
        FAILS.append(what)


def until(f, secs=15):
    end = time.time() + secs
    while time.time() < end:
        if f():
            return True
        time.sleep(0.1)
    return False


def key(vk):
    u = ctypes.windll.user32
    for v, up in ((0x12, 0), (vk, 0), (vk, 2), (0x12, 2)):
        u.keybd_event(v, 0, up, 0)
        time.sleep(0.03)


def procs():
    o = subprocess.run(["powershell", "-NoProfile", "-Command",
        "Get-Process lume,lume-rec -ErrorAction SilentlyContinue | ForEach-Object { \"$($_.ProcessName) $([math]::Round($_.PrivateMemorySize64/1MB,1)) $([math]::Round($_.WorkingSet64/1MB,1)) $([math]::Round($_.TotalProcessorTime.TotalMilliseconds))\" }"], capture_output=True, text=True).stdout
    return {l.split()[0]: tuple(map(float, l.split()[1:])) for l in o.splitlines() if l.strip()}


def report(name, secs=5):
    a = procs(); time.sleep(secs); b = procs()
    for p, (priv, ws, cpu) in b.items():
        used = (cpu - a.get(p, (0, 0, cpu))[2]) / (secs * 10)
        print(f"    {name}: {p}: {priv} MB privados, {ws} MB residentes, {used:.2f}% de um núcleo", flush=True)
    return b


def windows():
    """Janelas visíveis do app. A bandeja tem outra, invisível, com o mesmo nome."""
    u, out = ctypes.windll.user32, []

    @ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.c_void_p, ctypes.c_void_p)
    def each(h, _):
        t = ctypes.create_unicode_buffer(64)
        u.GetWindowTextW(ctypes.c_void_p(h), t, 64)
        if t.value == "Lume" and u.IsWindowVisible(ctypes.c_void_p(h)):
            out.append(h)
        return True
    u.EnumWindows(each, 0)
    return out


def files():
    return sorted(glob.glob(VID + "\\*.mp4"))


def launch(*args, **cfg):
    os.makedirs(os.path.dirname(CFG), exist_ok=True)
    json.dump({"folder": VID, "fps": 30, "desktop": "off", "lang": "pt", **cfg}, open(CFG, "w"))
    p = subprocess.Popen([BIN + "\\lume.exe", *args])
    time.sleep(3)
    return p


def shot(name):
    from PIL import ImageGrab
    im = ImageGrab.grab()
    im.save(os.path.join(os.environ.get("RUNNER_TEMP", "."), name + ".png"))
    if os.environ.get("TELA_NO_LOG"):
        b = io.BytesIO(); im.convert("RGB").save(b, "JPEG", quality=55)
        print("TELA " + base64.b64encode(b.getvalue()).decode())



print("== Janela aberta", flush=True)
p = launch()
check(p.poll() is None, "app abriu")
check(len(windows()) == 1, f"a janela existe {windows()}")
r, a = (ctypes.c_long * 4)(), (ctypes.c_long * 4)()
ctypes.windll.user32.GetWindowRect(ctypes.c_void_p((windows() or [0])[0]), r)
ctypes.windll.user32.SystemParametersInfoW(0x30, 0, a, 0)
# O Windows conta 8 px de borda invisível de cada lado.
check(r[0] >= a[0] - 8 and r[1] >= a[1] and r[2] <= a[2] + 8 and r[3] <= a[3] + 8, f"a janela cabe na tela {list(r)} em {list(a)}")
shot("janela")
report("janela aberta")
second = subprocess.run([BIN + "\\lume.exe"], timeout=10)
check(second.returncode == 0 and p.poll() is None, "segunda cópia só chama a primeira")
for h in windows():
    ctypes.windll.user32.PostMessageW(ctypes.c_void_p(h), 0x10, 0, 0)  # WM_CLOSE
time.sleep(2)
check(p.poll() is None and not windows(), "fechar a janela mantém o app na bandeja")
idle = report("só na bandeja")

subprocess.run([BIN + "\\lume.exe"], timeout=10); time.sleep(2)
check(len(windows()) == 1, "abrir de novo traz a janela de volta")
for h in windows():
    ctypes.windll.user32.PostMessageW(ctypes.c_void_p(h), 0x10, 0, 0)

print("== Replay ligado nos ajustes, sem jogo nenhum", flush=True)
p.kill(); time.sleep(1)
p = launch("--tray", replay_secs=15)
check(until(lambda: "lume-rec" in procs()), "o replay ligou sozinho, sem gravar antes")
time.sleep(5)
report("replay da tela", 3)
key(0x79)  # Alt+F10
check(until(lambda: any("Replay" in x for x in files())), f"salvou a tela {files()}")
p.kill()
check(until(lambda: "lume-rec" not in procs()), "gravador saiu com o app")
for x in files():
    os.remove(x)
p = launch("--tray")

print("== Atalho global com um jogo em tela cheia", flush=True)
game = subprocess.Popen([sys.executable, "-c", TARGET]); time.sleep(3)
key(0x78)  # Alt+F9
check(until(lambda: files()), "Alt+F9 começou a gravar")
time.sleep(4)
report("gravando", 3)
key(0x78)
check(until(lambda: "lume-rec" not in procs()), "gravador saiu depois de salvar")
f = files()
check(len(f) == 1 and "Jogo Falso" in f[0] and os.path.getsize(f[0]) > 20000, f"arquivo {f}")
p.kill(); time.sleep(1)

print("== Só o replay, sem gravar e sem janela", flush=True)
p = launch("--tray")
check("lume-rec" not in procs(), "o replay começa desligado")
key(0x79)  # Alt+F10
check(until(lambda: "lume-rec" in procs()), "Alt+F10 ligou o replay")
time.sleep(5)
check(len(files()) == 1 and not windows(), "nada foi gravado e nenhuma janela abriu")
key(0x79)
check(until(lambda: len(files()) == 2) and any("Replay" in x for x in files()), "Alt+F10 de novo salvou o replay")
check("lume-rec" in procs(), "o replay continua ligado")
p.kill()
check(until(lambda: "lume-rec" not in procs()), "gravador saiu com o app")
for x in files():
    if "Replay" in x:
        os.remove(x)

print("== Replay e gravação automática", flush=True)
p = launch("--tray", replay_secs=15, auto_record=True)
check(until(lambda: len(files()) == 2), "gravou sozinho ao ver o jogo")
time.sleep(3)
key(0x79)  # Alt+F10
check(until(lambda: any("Replay" in x for x in files())), "Alt+F10 salvou o replay")
game.kill()
check(until(lambda: len(files()) == 3), f"a gravação fechou com o jogo {files()}")
time.sleep(5)
check("lume-rec" in procs(), "o replay voltou para a tela")

print("== App morto no meio de uma gravação", flush=True)
game = subprocess.Popen([sys.executable, "-c", TARGET])
check(until(lambda: len(files()) == 4), "gravando de novo")
time.sleep(3)
p.kill()
check(until(lambda: "lume-rec" not in procs()), "gravador salvou e saiu sozinho")
game.kill()
for x in files():
    r = subprocess.run(["ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", x], capture_output=True, text=True)
    check(r.stdout.strip() and float(r.stdout) > 1, f"{os.path.basename(x)}: {r.stdout.strip()} s {r.stderr.strip()}")
print(f"\n{len(FAILS)} falha(s)", *FAILS, sep="\n  - ")
sys.exit(bool(FAILS))
