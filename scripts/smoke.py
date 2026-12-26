"""Teste de ponta a ponta no Windows: grava uma janela de verdade e confere o arquivo com o ffmpeg.

Uso: python scripts/smoke.py target/release/lume-rec.exe
Precisa de ffmpeg e ffprobe no PATH. Não simula nada: se a captura não funcionar, falha.
"""
import json, os, re, shutil, subprocess, sys, tempfile, threading, time

EXE = os.path.abspath(sys.argv[1])
OUT = tempfile.mkdtemp(prefix="lume")
# Cores conhecidas: provam a conversão BGRA -> NV12 BT.709, não só "saiu imagem".
PATCHES = [(255, 0, 0), (0, 255, 0), (0, 0, 255), (128, 128, 128), (255, 255, 255), (0, 0, 0), (255, 178, 122), (154, 77, 255)]
FAILS = []

PATTERN = r"""
import tkinter as tk, sys, ctypes, io, math, struct, wave, winsound
ctypes.windll.shcore.SetProcessDpiAwareness(2)
P = %r
r = tk.Tk(); r.title("Alvo de Teste"); full = "full" in sys.argv
if full:
    W, H = r.winfo_screenwidth(), r.winfo_screenheight(); r.attributes("-fullscreen", True); r.attributes("-topmost", True)
else:
    W, H = 640, 360; r.geometry(f"{W}x{H}+80+60"); r.resizable(False, False)
c = tk.Canvas(r, width=W, height=H, highlightthickness=0, bg="black"); c.pack()
for i, (a, b, d) in enumerate(P):
    c.create_rectangle(i * W // 8, 0, (i + 1) * W // 8, H // 2, fill=f"#{a:02x}{b:02x}{d:02x}", width=0)
bar = c.create_rectangle(0, H * 3 // 4, W // 10, H, fill="#3FE3F2", width=0); x = 0
# A cada segundo: um clarão no meio da tela junto com um bipe de 100 ms.
flash = c.create_rectangle(0, H // 2, W, H * 5 // 8, fill="black", width=0)
b = io.BytesIO(); o = wave.open(b, "wb"); o.setnchannels(1); o.setsampwidth(2); o.setframerate(48000)
o.writeframes(b"".join(struct.pack("<h", int(20000 * math.sin(i * 0.131))) for i in range(4800))); o.close()
open(sys.argv[-1], "wb").write(b.getvalue())
def beat():
    r.after(1000, beat); winsound.PlaySound(sys.argv[-1], winsound.SND_FILENAME | winsound.SND_ASYNC | winsound.SND_NODEFAULT)
    c.itemconfig(flash, fill="white"); r.after(150, lambda: c.itemconfig(flash, fill="black"))
beat()
def tick():
    global x
    x = (x + 7) %% W; c.coords(bar, x, H * 3 // 4, x + W // 10, H); r.after(8, tick)
tick(); r.after(200, r.focus_force); r.mainloop()
""" % (PATCHES,)


def check(ok, what):
    print(("  ok    " if ok else "  FALHA ") + what, flush=True)
    if not ok:
        FAILS.append(what)


class Rec:
    def __init__(self, **cfg):
        cfg = {"folder": OUT, "fps": 30, "desktop": "off", "height": 0, "timing": "constant", **cfg}
        self.p = subprocess.Popen([EXE, "run"], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, encoding="utf-8")
        self.events, self.t = [], threading.Thread(target=self.read, daemon=True)
        self.t.start()
        self.send(cmd="open", config=cfg)

    def read(self):
        for line in self.p.stdout:
            e = json.loads(line)
            self.events.append(e)
            if e["event"] != "stats":
                print("   ", line.strip(), flush=True)

    def send(self, **m):
        self.p.stdin.write(json.dumps(m) + "\n")
        self.p.stdin.flush()

    def wait(self, kind, secs=15):
        end = time.time() + secs
        while time.time() < end:
            for e in self.events:
                if e["event"] == kind:
                    return e
                if e["event"] == "fatal":
                    return None
            time.sleep(0.02)
        return None

    def quit(self):
        self.p.stdin.close()
        self.p.wait(15)
        self.t.join(5)


def run(*a):
    return subprocess.run(a, capture_output=True, text=True, encoding="utf-8", errors="replace")


def probe(path):
    j = json.loads(run("ffprobe", "-v", "error", "-count_frames", "-show_streams", "-show_format", "-of", "json", path).stdout)
    v = next(s for s in j["streams"] if s["codec_type"] == "video")
    return j, v, float(j["format"]["duration"]), int(v["nb_read_frames"])


def clean(path):
    e = run("ffmpeg", "-v", "warning", "-i", path, "-map", "0", "-f", "null", "-").stderr.strip()
    check(e == "", f"decodifica sem aviso {e[:200]}")


def colors(path):
    _, v, dur, _ = probe(path)
    w, h = v["width"], v["height"]
    raw = subprocess.run(["ffmpeg", "-v", "error", "-ss", str(dur / 2), "-i", path, "-frames:v", "1", "-vf", "scale=in_color_matrix=bt709:in_range=tv", "-pix_fmt", "rgb24", "-f", "rawvideo", "-"], capture_output=True).stdout
    worst = 0
    for i, want in enumerate(PATCHES):
        o = (h // 4 * w + int((i + 0.5) * w / 8)) * 3
        got = tuple(raw[o:o + 3])
        worst = max(worst, max(abs(a - b) for a, b in zip(got, want)))
    check(worst <= 12, f"cores fiéis (maior erro {worst}/255) em {w}x{h}")


def onsets(path, args, pattern):
    e = run("ffmpeg", "-hide_banner", "-i", path, *args, "-f", "null", "-").stderr
    return [float(x) for x in re.findall(pattern, e)]


def sync(path, stream="0:a:0"):
    """Distância entre cada clarão e o bipe seguinte. O bipe do Windows sai alguns ms depois do pedido."""
    v = onsets(path, ["-an", "-vf", "crop=iw/2:ih/16:iw/4:ih*17/32,negate,blackdetect=d=0.05:pix_th=0.3"], r"black_start:([\d.]+)")
    a = onsets(path, ["-vn", "-map", stream, "-af", "silencedetect=n=-35dB:d=0.3"], r"silence_end: ([\d.]+)")
    d = [min((y - x for y in a), key=abs) for x in v if a]
    d = sorted(x * 1000 for x in d if abs(x) < 0.5)
    print(f"    clarões {len(v)}, bipes {len(a)}, áudio - vídeo em ms: {[round(x) for x in d]}")
    return len(d) >= 3 and -20 <= d[len(d) // 2] <= 120


def target(full=False):
    p = subprocess.Popen([sys.executable, "-c", PATTERN] + (["full"] if full else []) + [os.path.join(OUT, "bipe.wav")])
    # A primeira abertura do Tk numa máquina fria passa de alguns segundos.
    for _ in range(40):
        time.sleep(0.5)
        if window_id():
            break
    time.sleep(1.5)
    return p


def window_id():
    j = json.loads(run(EXE, "probe").stdout)
    return next((int(w["id"]) for w in j["windows"] if w["name"].startswith("Alvo de Teste")), None)


def session(name, secs, full=False, **cfg):
    """Grava `secs`, com 1 s de pausa no meio, e salva um replay."""
    print(f"\n== {name}", flush=True)
    r = Rec(replay_secs=4, **cfg)
    ready = r.wait("ready")
    if not ready:
        check(False, "gravador ficou pronto")
        r.quit()
        return
    r.send(cmd="record")
    check(r.wait("recording"), "começou a gravar")
    time.sleep(secs / 2)
    r.send(cmd="pause"); time.sleep(1); r.send(cmd="resume")
    time.sleep(secs / 2)
    r.send(cmd="save_replay")
    r.send(cmd="stop")
    r.wait("saved")
    time.sleep(1.5)
    r.quit()
    check(r.p.returncode == 0, f"saiu limpo ({r.p.returncode})")
    saved = [e for e in r.events if e["event"] == "saved"]
    check(len(saved) == 2, "gravação e replay salvos")
    for e in saved:
        _, v, dur, n = probe(e["path"])
        fps = cfg.get("fps", 30)
        lo, hi = (3.5, 6.6) if e["replay"] else (secs - 1.2, secs + 0.6)
        kind = "replay" if e["replay"] else "gravação"
        check(lo <= dur <= hi, f"{kind}: {dur:.2f} s (esperado {lo}..{hi})")
        check(n >= dur * fps * 0.85, f"{kind}: {n} quadros, {n / dur:.1f} fps")
        clean(e["path"])
        colors(e["path"])
    last = [e for e in r.events if e["event"] == "stats"][-1]
    print("    saúde:", json.dumps(last["health"]), "captura/s:", [e["capture_fps"] for e in r.events if e["event"] == "stats"], flush=True)


print(run(EXE, "probe").stdout)
print("\n== Teste do PC", flush=True)
trials = [json.loads(l) for l in run(EXE, "trial").stdout.splitlines()]
check(len(trials) == 4 and all(t["reach"] > 1 and t["cpu"] > 0 for t in trials), f"mede quatro formatos: {trials}")
t = target()
w = window_id()
check(w, "a janela de teste aparece na lista")
if w:
    session("Janela, WGC, 30 fps", 6, target={"window": w}, backend="wgc")
    session("Janela, WGC, 60 fps, 240p", 4, target={"window": w}, backend="wgc", fps=60, height=240)
    session("Janela, automático, HEVC", 4, target={"window": w}, codec="hevc")

    print("\n== Ritmo variável, em partes, com modelo de nome e qualidade fixa", flush=True)
    r = Rec(target={"window": w}, timing="auto", fps=60, split_secs=3, rate="quality", quality_level=60, game_folders=True, name_template="{game} {size} {fps}")
    r.wait("ready"); r.send(cmd="record"); r.wait("recording"); time.sleep(8); r.send(cmd="stop"); time.sleep(1.5); r.quit()
    parts = [e for e in r.events if e["event"] == "saved"]
    check(len(parts) >= 2 and [e["part"] for e in parts] == [True] * (len(parts) - 1) + [False], f"{len(parts)} partes")
    total = 0
    for e in parts:
        _, v, dur, n = probe(e["path"]); total += dur
        print(f"    {os.path.relpath(e['path'], OUT)}: {dur:.2f} s, {n} quadros, {os.path.getsize(e['path'])} bytes")
        check(os.path.basename(os.path.dirname(e["path"])) == "Alvo de Teste" and " 640x360 60" in e["path"], "nome e pasta pelo modelo")
        clean(e["path"])
    check(7 <= total <= 9, f"as partes somam {total:.2f} s")
    s = [e for e in r.events if e["event"] == "stats"]
    check(s and s[-1]["memory_mb"] > 5 and max(e["cpu"] for e in s) > 0 and max(e["bitrate"] for e in s) > 0, "o gravador mede o próprio consumo")
    check(s[-1]["memory_mb"] < s[2]["memory_mb"] + 15, "a memória não cresce durante a gravação")
    print("    CPU % do PC:", [round(e["cpu"], 1) for e in s], "MB:", [round(e["memory_mb"]) for e in s])

    print("\n== App morre (stdin fecha): o arquivo é salvo", flush=True)
    r = Rec(target={"window": w}); r.wait("ready"); r.send(cmd="record"); r.wait("recording"); time.sleep(3); r.quit()
    e = r.wait("saved", 1)
    check(e and probe(e["path"])[2] > 2, "arquivo completo")

    print("\n== Gravador morto à força: o arquivo abre", flush=True)
    r = Rec(target={"window": w}); r.wait("ready"); r.send(cmd="record"); e = r.wait("recording"); time.sleep(7); r.p.kill(); r.p.wait()
    n = probe(e["path"])[3]
    check(n >= 90, f"{n} quadros recuperados de ~210")
    if "--audio" in sys.argv:
        print("\n== Som do PC e só do jogo", flush=True)
        for mode in ("system", "game"):
            for attempt in (1, 2, 3):
                r = Rec(target={"window": w}, desktop=mode, fps=60)
                e = r.wait("ready")
                check(e and e["desktop_audio"], f"{mode}: áudio aberto")
                r.send(cmd="record"); r.wait("recording"); time.sleep(6); r.send(cmd="stop")
                e = r.wait("saved"); r.quit()
                check(e and not any(x["event"] == "warning" and "audio" in x["code"] for x in r.events), f"{mode}: sem aviso de áudio")
                if not e:
                    break
                clean(e["path"]); good = sync(e["path"]); h = e["health"]
                print("    pico:", max(x["desktop_peak"] for x in r.events if x["event"] == "stats"), "saúde:", json.dumps(h))
                # A medida inclui o tempo que o Windows leva para tocar o bipe. Se nem a janela de
                # teste conseguiu se desenhar no ritmo dela, a máquina engasgou: mede de novo.
                slow = h["repeated"] > h["frames"] * 0.1
                if good or not slow or attempt == 3:
                    check(good, f"som e imagem juntos ({mode}, tentativa {attempt})")
                    break
                print(f"    máquina lenta ({h['repeated']} de {h['frames']} quadros sem imagem nova): medindo de novo")
t.kill()

t = target(True)
session("Tela cheia, automático", 5, full=True)
session("Monitor, DDA", 4, target={"monitor": 0}, backend="dda")
t.kill()

print("\n== Alvo inexistente", flush=True)
r = Rec(target={"window": 1}); r.p.wait(10); time.sleep(0.3)
check(any(e["event"] == "fatal" for e in r.events), "erro claro em vez de travar")

shutil.rmtree(OUT, ignore_errors=True)
print(f"\n{len(FAILS)} falha(s)", *FAILS, sep="\n  - ")
sys.exit(bool(FAILS))
