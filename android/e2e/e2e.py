#!/usr/bin/env python3
"""Teste de ponta a ponta do Lume no Android, de fora: usa a interface real por adb e confere os vídeos com o ffmpeg.

Uso: python3 android/e2e/e2e.py --app Lume.apk --probe probe-debug.apk [--so gravar,replay] [--saida pasta]
Precisa de adb, ffmpeg e ffprobe no PATH e de um aparelho ou emulador ligado, em inglês.
APAGA o Lume instalado no aparelho e os ajustes dele (os vídeos ficam). Não simula nada.
"""
import argparse, json, os, re, shutil, sys, time, traceback

import analyze
from device import APP, PROBE, REASON, REPLAY_TILE, TILE, Device, Failure, find

SCENARIOS = {}
SYNC_MS = (-150, 250)  # folga de emulador; o número medido é sempre impresso
SLACK = 3.0  # segundos: quanto um toque por adb demora a chegar em máquina lenta
now = time.monotonic


def scenario(name):
    def add(f):
        SCENARIOS[name] = f
        return f
    return add


class Run:
    """Um cenário: passos, conferências e as provas que ficam na pasta."""

    def __init__(self, device, name, folder, mute_ok):
        self.d, self.name, self.mute_ok = device, name, mute_ok
        self.folder = os.path.join(folder, name)
        self.failures, self.untested, self.notes = [], [], []
        shutil.rmtree(self.folder, ignore_errors=True)
        os.makedirs(self.folder)

    def check(self, ok, what):
        print(("  ok    " if ok else "  FALHA ") + what, flush=True)
        if not ok:
            self.failures.append(what)
        return ok

    def note(self, what):
        print("    " + what, flush=True)
        self.notes.append(what)

    def picture(self, name):
        try:
            self.d.binary("screencap -p", os.path.join(self.folder, name + ".png"))
        except Exception as e:
            print(f"    sem foto da tela: {e}")

    # --- passos comuns

    def begin(self, replay=False):
        """Começa pela tela do app. Devolve (o mais cedo, o mais tarde) que a gravação pode ter começado."""
        d = self.d
        d.open_app()
        if replay:
            self.turn_on_replay()
        button = d.look_for("o botão de gravar", lambda nodes: find(nodes, "record"))
        tapped = d.tap(button)
        return self.started(tapped)

    def started(self, tapped):
        accepted = self.d.answer_dialogs(lambda: self.d.has_action("pause"))
        seen = now()
        self.check(accepted is not None, "o sistema pediu permissão de captura e ela foi aceita")
        self.check(self.d.service_alive(), "gravando, com serviço em primeiro plano e botão de pausa na notificação")
        return accepted or tapped, seen

    def turn_on_replay(self):
        d = self.d
        def switch(nodes):
            node = find(nodes, "replay")
            if not node or node.checkable:
                return node
            # O texto e a chave podem ser nós separados na mesma linha.
            y = node.center[1]
            return next((n for n in nodes if n.checkable and n.box[1] <= y <= n.box[3]), None)
        found = d.look_for("a chave do replay", switch)
        if not found.checked:
            d.tap(found)
            d.wait("o replay ligado", lambda: (s := switch(d.nodes())) and s.checked, 15)

    def play(self, orientation, seconds):
        """Joga por `seconds` depois que o jogo apareceu."""
        self.d.open_probe(orientation)
        time.sleep(seconds)

    def stop(self):
        return self.d.tap_notification("stop")

    def saved(self, before, count=1, seconds=60):
        """Espera os vídeos novos na galeria e os traz."""
        old = {r["_id"] for r in before}
        new = lambda: [r for r in self.d.gallery() if r["_id"] not in old]
        try:
            self.d.wait(f"{count} vídeo(s) novo(s) em Movies/Lume", lambda: len(new()) >= count, seconds)
        except Failure:
            self.note("em Movies/Lume: " + " | ".join(self.d.sh("ls -la /sdcard/Movies/Lume").splitlines()))
            raise
        videos = []
        for row in new():
            path = os.path.join(self.folder, re.sub(r"[^\w.\-]+", "_", row["_display_name"]))
            self.d.adb("pull", row["_data"], path, timeout=120, check=True)
            try:
                videos.append(analyze.Video(path))
            except ValueError as e:
                raise Failure(f"{row['_display_name']}: {e}")
        return videos

    def closed(self, seconds=30):
        self.d.wait("o serviço encerrado", lambda: not self.d.service_alive(), seconds)
        self.check(True, "o serviço saiu do primeiro plano")

    def video(self, v, low, high, what="gravação", sound=True):
        """Tudo que todo vídeo precisa ter."""
        self.note(f"{what}: {v}")
        self.check(low <= v.duration <= high, f"{what}: dura {v.duration:.1f} s (esperado {low:.1f} a {high:.1f})")
        errors = v.decode_errors()
        self.check(not errors, f"{what}: decodifica sem erro {errors[:200]}")
        self.check(v.ordered, f"{what}: tempos dos quadros sempre crescentes")
        self.check(min(v.width, v.height) >= 360 and v.width % 2 == v.height % 2 == 0, f"{what}: tamanho {v.width}x{v.height}")
        rates = [int(x) for x in re.findall(r"LumeProbe: fps=(\d+)", self.d.sh("logcat -d -s LumeProbe:I"))]
        drawn = analyze.median(rates) or 0
        # O justo é comparar com o gravador do próprio Android, no mesmo aparelho e no mesmo jogo.
        want = self.d.reference * 0.7 if self.d.reference else max(5, min(30, drawn) * 0.5)
        self.check(v.steady_fps >= want, f"{what}: {v.steady_fps:.0f} quadros por segundo com o jogo sozinho (o jogo desenhou {drawn:.0f}; "
                   f"o gravador do Android, {self.d.reference or 'sem medida'}; mínimo aceito {want:.0f})")
        self.check(v.largest_gap <= 2, f"{what}: maior intervalo sem quadro {v.largest_gap * 1000:.0f} ms")
        errors, matrix = v.colors()
        good = sum(e <= analyze.COLOR_TOLERANCE for e in errors)
        self.check(good >= min(3, v.duration // 2), f"{what}: cores do jogo de teste em {good} de {len(errors)} s, menor erro {min(errors, default=255)}/255 (matriz {matrix})")
        if sound:
            self.sound(v, what)

    def sound(self, v, what):
        peak = v.peak_db()
        if peak is None or peak < analyze.SILENCE_DB:
            said = [t for n in self.d.notifications() for t in n["texts"] if re.search(REASON["silent"], t, re.I)]
            why = f"{what}: SEM SOM DO JOGO ({'nenhuma faixa de som' if peak is None else f'faixa muda, pico {peak:.0f} dB'}); aviso do app: {said or 'nenhum'}"
            if self.mute_ok:
                self.untested.append(why)
                print("  ????  NÃO TESTADO: " + why, flush=True)
            else:
                self.check(False, why)
            return
        self.check(True, f"{what}: tem o som do jogo (pico {peak:.0f} dB)")
        gap = v.track_mismatch
        self.check(gap is None or gap < 1, f"{what}: som e imagem terminam juntos (diferença {gap if gap is None else round(gap, 2)} s)")
        pairs = v.sync()
        delays = [round(d) for _, d in pairs]
        middle = analyze.median(delays)
        self.note(f"{what}: atraso do bipe em relação ao clarão, ms: {delays}, mediana {middle}")
        if self.check(len(pairs) >= 3, f"{what}: {len(pairs)} pares de clarão e bipe"):
            self.check(SYNC_MS[0] <= middle <= SYNC_MS[1], f"{what}: som e imagem juntos (mediana {middle:.0f} ms, aceito {SYNC_MS[0]} a {SYNC_MS[1]})")
            half = len(delays) // 2
            if half >= 3:
                drift = analyze.median(delays[half:]) - analyze.median(delays[:half])
                self.check(abs(drift) <= 120, f"{what}: o atraso não muda do começo ao fim ({drift:+.0f} ms)")

    # --- antes e depois

    def prepare(self):
        d = self.d
        d.sh(f"am force-stop {PROBE}; am force-stop {APP}; pm clear {APP}")
        d.unlock()
        if self.name != "gravar":  # este responde aos pedidos de permissão de verdade
            d.grant()
        if d.api >= 33:
            d.sh(f"cmd locale set-app-locales {APP} --locales en-US")
        d.sh("logcat -b main,system,crash -c")

    def finish(self):
        """Guarda as provas. Nada aqui pode esconder o resultado."""
        d = self.d
        for what, command in (("logcat.txt", "logcat -b all -d -v threadtime -t 20000"), ("notificacoes.txt", "dumpsys notification --noredact"),
                              ("servicos.txt", f"dumpsys activity services {APP}")):
            if what == "logcat.txt" or self.failures:
                try:
                    with open(os.path.join(self.folder, what), "w", encoding="utf-8") as f:
                        f.write(d.sh(command))
                except Exception as e:
                    print(f"    sem {what}: {e}")
        try:
            crash = d.sh("logcat -b crash -d")
            died = re.search(rf"Process: {re.escape(APP)},", crash) or re.search(rf">>> {re.escape(APP)} <<<", crash)
            if died:
                self.check(False, "o app travou: " + " / ".join(re.findall(r"AndroidRuntime: (?!FATAL|Process)(.*)", crash)[:3]))
            if re.search(rf"ANR in {re.escape(APP)}\b", d.sh("logcat -d -s ActivityManager:E")):
                self.check(False, "o app parou de responder (ANR)")
            d.sh(f"am force-stop {PROBE}; am force-stop {APP}")
            d.unlock()
        except Failure as e:
            self.check(False, str(e))


# --- cenários


@scenario("gravar")
def record(r):
    """Instalação limpa, permissões respondidas na tela, 10 s de jogo, parar pela notificação."""
    d = r.d
    before = d.gallery()
    first, last = r.begin()
    r.picture("gravando_no_app")
    r.play("portrait", 10)
    r.picture("gravando_no_jogo")
    during = [t for n in d.notifications() for t in n["texts"]]
    end = r.stop()
    (v, *more) = r.saved(before)
    r.check(not more, "um vídeo só")
    r.closed()
    r.video(v, end - last - SLACK, end - first + SLACK)
    r.check(v.width < v.height, f"em pé, como a tela ({v.width}x{v.height})")
    used = d.encoders_used()
    r.note(f"encoder segundo o sistema: {', '.join(used) or 'não informado'}")
    d.open_app()
    d.look_for("a tela pronta para gravar", lambda nodes: find(nodes, "record"))
    r.picture("app_depois")
    texts = [n.text for n in d.nodes() if n.package == APP and n.text]
    warned = sorted({t for t in texts + during if re.search(REASON["software"], t, re.I)})
    r.note(f"aviso de encoder de software: {warned or 'não visto'}")


@scenario("pausar")
def pause(r):
    """O trecho pausado não entra no vídeo, e som e imagem continuam juntos depois dele."""
    d = r.d
    before = d.gallery()
    first, last = r.begin()
    r.play("portrait", 5)
    paused = d.tap_notification("pause")
    d.wait("o botão de continuar na notificação", lambda: d.has_action("resume"))
    time.sleep(8)
    resumed = d.tap_notification("resume")
    d.wait("o botão de pausar de volta", lambda: d.has_action("pause"))
    time.sleep(6)
    end = r.stop()
    (v, *_) = r.saved(before)
    r.closed()
    active = (paused - last) + (end - resumed)
    r.note(f"pausado por {resumed - paused:.1f} s; gravando por {active:.1f} s ou pouco mais")
    r.video(v, active - SLACK, active + (last - first) + SLACK)
    r.check(v.duration < end - last - (resumed - paused) * 0.6, "o trecho pausado ficou de fora")


@scenario("replay")
def replay(r):
    """Salva os últimos segundos sem parar a gravação; depois de parar, a sessão segue até encerrar."""
    d = r.d
    before = d.gallery()
    first, last = r.begin(replay=True)
    prefs = d.sh(f"su 0 cat /data/data/{APP}/shared_prefs/settings.xml")
    seconds = int((re.search(r'name="replaySeconds" value="(\d+)"', prefs) or [0, 30])[1])
    r.play("portrait", max(0, seconds + 4 - (now() - last)))
    d.tap_notification("save_replay")
    (clip, *more) = r.saved(before)
    r.check(not more and d.has_action("pause"), "o replay foi salvo e a gravação continua")
    r.video(clip, seconds - 4, seconds + 6, "replay")
    middle = d.gallery()
    end = r.stop()
    (v, *_) = r.saved(middle)
    r.video(v, end - last - SLACK, end - first + SLACK, sound=False)
    r.check(d.service_alive() and d.has_action("save_replay"), "a sessão continua depois de parar a gravação")
    d.tap_notification("end")
    r.closed()


@scenario("girar")
def rotate(r):
    """Em AUTO, girar a tela fecha uma parte e começa outra no novo formato."""
    d = r.d
    before = d.gallery()
    first, last = r.begin()
    r.play("portrait", 6)
    r.play("landscape", 7)
    end = r.stop()
    parts = r.saved(before, 2)
    r.closed()
    r.check(len(parts) == 2, f"duas partes: {[f'{v.width}x{v.height}' for v in parts]}")
    a, b = parts[0], parts[-1]
    r.check(a.width < a.height and b.width > b.height, "a primeira em pé, a segunda deitada")
    # O encoder pode aceitar tamanhos diferentes em pé e deitado; a proporção é que não pode mudar.
    r.check(abs(a.width / a.height - b.height / b.width) < 0.02, "a mesma proporção, trocada")
    for i, v in enumerate(parts, 1):
        r.video(v, 4, end - first + SLACK, f"parte {i}")
    total = sum(v.duration for v in parts)
    r.check(end - last - SLACK <= total <= end - first + SLACK, f"as partes somam {total:.1f} s de {end - last:.1f}")


def ended_alone(r, before, first, last, end, key):
    """A sessão acabou sem o usuário pedir: arquivo salvo e motivo à vista."""
    (v, *_) = r.saved(before)
    r.closed()
    r.video(v, end - last - SLACK, end - first + 8)
    r.d.unlock()
    try:
        r.check(True, "o motivo aparece na " + r.d.reason(key))
    except Failure as e:
        r.check(False, str(e))
    r.picture("motivo")


@scenario("bloquear")
def lock(r):
    """Bloquear a tela encerra a captura: o vídeo é salvo e o app diz por quê."""
    before = r.d.gallery()
    first, last = r.begin()
    r.play("portrait", 6)
    end = now()
    r.d.sh("input keyevent KEYCODE_SLEEP")
    ended_alone(r, before, first, last, end, "locked")


@scenario("sistema")
def system(r):
    """Outro app pede a captura: o Android encerra a do Lume, como no botão da barra de status."""
    d = r.d
    before = d.gallery()
    first, last = r.begin()
    r.play("portrait", 6)
    d.sh(f"am start -n {PROBE}/lume.probe.StealActivity")
    end = d.answer_dialogs(lambda: "captura tomada" in d.sh("logcat -d -s LumeProbe:I"))
    r.check(end is not None, "outro app tomou a captura")
    ended_alone(r, before, first, last, end or now(), "system")


@scenario("matar")
def kill(r):
    """Processo morto no meio: ao reabrir, o vídeo é recuperado inteiro até perto do fim."""
    d = r.d
    before = d.gallery()
    first, last = r.begin()
    r.play("portrait", 10)
    pid = d.sh(f"pidof {APP}").strip()
    d.sh(f"su 0 kill -9 {pid}")
    end = now()
    how = "kill -9"
    time.sleep(0.5)
    if d.sh(f"pidof {APP}").strip() == pid:
        how = "am force-stop (sem root neste aparelho)"
        d.sh(f"am force-stop {APP}")
        end = now()
    r.note(f"morto com {how}")
    d.wait("o processo morto", lambda: d.sh(f"pidof {APP}").strip() != pid, 15)
    d.open_app()
    (v, *more) = r.saved(before)
    r.check(not more, "um vídeo recuperado")
    r.video(v, end - last - 5, end - first + SLACK, "recuperado")
    try:
        r.check(True, "o app avisa que recuperou, na " + d.reason("recovered"))
    except Failure as e:
        r.check(False, str(e))
    r.picture("recuperado")
    size = v.duration
    d.sh(f"am force-stop {APP}")
    again = d.gallery()
    d.open_app()
    d.look_for("a tela pronta para gravar", lambda nodes: find(nodes, "record"))
    r.check([x["_id"] for x in d.gallery()] == [x["_id"] for x in again], f"abrir de novo não mexe no vídeo recuperado ({size:.1f} s)")


@scenario("bloco")
def tile(r):
    """Começa e para pelo bloco das configurações rápidas."""
    d = r.d
    before = d.gallery()
    d.sh(f"cmd statusbar add-tile {TILE}")
    try:
        d.open_probe("portrait")
        d.sh("cmd statusbar expand-settings")
        time.sleep(1.5)  # o sistema liga o serviço do bloco quando o painel abre; não há o que consultar
        r.picture("bloco")
        d.sh(f"cmd statusbar click-tile {TILE}")
        first, last = r.started(now())
        d.sh("cmd statusbar collapse")
        r.play("portrait", 5)
        d.sh("cmd statusbar expand-settings")
        time.sleep(1.5)
        end = now()
        d.sh(f"cmd statusbar click-tile {TILE}")
        (v, *_) = r.saved(before)
        d.sh("cmd statusbar collapse")
        r.closed()
        r.video(v, end - last - SLACK, end - first + SLACK)
    finally:
        d.sh(f"cmd statusbar remove-tile {TILE}")


@scenario("bloco-replay")
def replay_tile(r):
    """Liga só o replay pelo bloco, sem gravar nada, e salva pelo mesmo bloco."""
    d = r.d
    before = d.gallery()
    d.sh(f"cmd statusbar add-tile {REPLAY_TILE}")
    try:
        d.open_probe("portrait")
        d.sh("cmd statusbar expand-settings")
        time.sleep(1.5)
        d.sh(f"cmd statusbar click-tile {REPLAY_TILE}")
        accepted = d.answer_dialogs(lambda: d.has_action("save_replay"))
        r.check(accepted is not None and not d.has_action("pause"), "o replay ligou e nada está sendo gravado")
        d.sh("cmd statusbar collapse")
        r.play("portrait", 8)
        d.sh("cmd statusbar expand-settings")
        time.sleep(1.5)
        r.picture("bloco-replay")
        d.sh(f"cmd statusbar click-tile {REPLAY_TILE}")
        (clip, *more) = r.saved(before)
        d.sh("cmd statusbar collapse")
        r.check(not more and d.service_alive(), "só o replay foi salvo, e ele continua ligado")
        r.video(clip, 6, now() - accepted + SLACK, "replay")
        d.tap_notification("end")
        r.closed()
        r.check(len(d.gallery()) == len(before) + 1, "encerrar não deixa outro vídeo")
    finally:
        d.sh(f"cmd statusbar remove-tile {REPLAY_TILE}")


def builtin(d, folder):
    """O mesmo jogo pelo `screenrecord` do Android: o que este aparelho consegue sem o Lume. 0 se não deu para medir."""
    path = os.path.join(folder, "gravador-do-android.mp4")
    try:
        d.open_probe("portrait")
        for size in ("720x1280", "480x854"):
            said = d.sh(f"screenrecord --time-limit 8 --bit-rate 2500000 --size {size} /sdcard/referencia.mp4", timeout=40)
            d.adb("pull", "/sdcard/referencia.mp4", path, timeout=60)
            if os.path.exists(path):
                try:
                    v = analyze.Video(path)
                except ValueError as e:
                    said = str(e)
                else:
                    print(f"gravador do próprio Android, mesmo jogo: {v}; {v.steady_fps:.0f} quadros por segundo com o jogo sozinho")
                    return v.steady_fps
            print(f"gravador do próprio Android em {size}: {said.strip()[:200]}")
    except Failure as e:
        print(f"gravador do próprio Android: {e}")
    return 0


# --- principal


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--app", required=True, help="APK do Lume, o de verdade (release)")
    p.add_argument("--probe", required=True, help="APK do jogo de teste")
    p.add_argument("--so", help=f"cenários separados por vírgula: {','.join(SCENARIOS)}")
    p.add_argument("--saida", default="e2e-saida", help="pasta dos vídeos, fotos e registros")
    p.add_argument("--serial", help="aparelho, como em adb -s")
    p.add_argument("--som-opcional", action="store_true", help="vídeo mudo vira 'não testado' em vez de falha (só para aparelho sem captura de som)")
    a = p.parse_args()
    names = [n.strip() for n in a.so.split(",") if n.strip()] if a.so else list(SCENARIOS)
    unknown = [n for n in names if n not in SCENARIOS]
    if unknown:
        p.error(f"cenário desconhecido: {', '.join(unknown)}; existem: {', '.join(SCENARIOS)}")
    for tool in ("adb", "ffmpeg", "ffprobe"):
        if not shutil.which(tool):
            p.error(f"{tool} não está no PATH")

    d = Device(a.serial)
    try:
        d.setup()
        d.install(a.app, a.probe)
        device = f"Android {d.sh('getprop ro.build.version.release').strip()} (API {d.api}), {d.sh('getprop ro.product.model').strip()}"
    except Failure as e:
        print(f"Não dá para testar: {e}")
        return 2
    print(f"{device}, tela {d.screen_size()}")
    os.makedirs(a.saida, exist_ok=True)
    d.unlock()
    d.reference = builtin(d, a.saida)

    results = []
    for name in names:
        print(f"\n== {name}: {SCENARIOS[name].__doc__.strip()}", flush=True)
        r, start = Run(d, name, a.saida, a.som_opcional), now()
        try:
            r.prepare()
            SCENARIOS[name](r)
        except Failure as e:
            r.check(False, str(e))
        except Exception as e:  # erro do próprio teste também conta, e não derruba os outros
            traceback.print_exc()
            r.check(False, f"erro no teste: {type(e).__name__}: {e}")
        if r.failures:
            r.picture("falha")
        r.finish()
        state = "FALHOU" if r.failures else "NÃO TESTADO EM PARTE" if r.untested else "passou"
        results.append({"cenario": name, "resultado": state, "segundos": round(now() - start), "falhas": r.failures,
                        "nao_testado": r.untested, "medidas": r.notes})

    lines = [f"### {device}", "", "| Cenário | Resultado | Tempo |", "|---|---|---|"]
    lines += [f"| {x['cenario']} | {x['resultado']} | {x['segundos']} s |" for x in results]
    lines += [f"- {x['cenario']}: {f}" for x in results for f in x["falhas"] + ["NÃO TESTADO: " + u for u in x["nao_testado"]]]
    lines += ["", "<details><summary>Medidas</summary>", ""] + [f"- {x['cenario']}: {m}" for x in results for m in x["medidas"]] + ["", "</details>"]
    with open(os.path.join(a.saida, "resultado.json"), "w", encoding="utf-8") as f:
        json.dump({"aparelho": device, "cenarios": results}, f, ensure_ascii=False, indent=1)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as f:
            f.write("\n".join(lines) + "\n")

    print("\n" + "=" * 60)
    for x in results:
        print(f"{x['resultado']:>21}  {x['cenario']} ({x['segundos']} s)")
        for f in x["falhas"] + x["nao_testado"]:
            print(f"{'':>21}  - {f}")
    failed = sum(bool(x["falhas"]) for x in results)
    print(f"{failed} de {len(results)} cenário(s) com falha. Provas em {os.path.abspath(a.saida)}")
    return int(failed > 0)


if __name__ == "__main__":
    sys.exit(main())
