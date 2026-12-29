"""O aparelho visto de fora, por adb: tela, toques, notificações, serviço e galeria."""
import re, subprocess, time
import xml.etree.ElementTree as ET

APP = "io.github.goatdolove.lume"
PROBE = "io.github.goatdolove.lume.probe"
MAIN = f"{APP}/lume.app.ui.MainActivity"
TILE = f"{APP}/lume.app.ui.RecordTile"
REPLAY_TILE = f"{APP}/lume.app.ui.ReplayTile"

# O que o teste procura na interface do Lume: primeiro o testTag (resource-id), depois texto ou descrição
# inteiros, em inglês. Mudou a interface, mude só aqui.
UI = {
    "record": (("record", "record_button"), r"record|start|start recording"),
    "replay": (("replay", "replay_switch", "replay_toggle"), r"(instant )?replay( buffer)?|save the last.*|keep the last.*"),
    "pause": (("pause",), r"pause( recording)?"),
    "resume": (("resume",), r"(resume|continue)( recording)?"),
    "stop": (("stop",), r"stop( recording)?|finish recording"),
    "save_replay": (("save_replay",), r"save (the )?(instant )?(replay|clip|last .*)|save \d+ ?s.*"),
    "continue": (("continue",), r"continue"),  # a explicação do app antes de pedir o microfone
    "end": (("end",), r"(end|finish|close|turn off|stop|exit)( the)?( session| replay| capture| lume)?"),
}
# O motivo que cada fim deve mostrar.
REASON = {
    "locked": r"\b(un)?lock(ed)?\b",
    "system": r"another app|other app|\bsystem\b",
    "recovered": r"^(?!.*(could not|couldn.t|failed)).*(recover|restored)",
    "software": r"software|processor|no hardware|\bcpu\b",
    "silent": r"no (game )?(sound|audio)|silen|(not|n.t) capture the game (sound|audio)|without (it|sound)",
}

# Diálogos do sistema, por API. Fontes: SystemUI e PermissionController do AOSP, do 10 ao 16.
ALLOW_IDS = ("permission_allow_foreground_only_button", "permission_allow_button", "permission_allow_one_time_button")
ENTIRE_SCREEN = r"(share |record )?(the |your )?entire screen"
SINGLE_APP = r"(a single|share one|one|single) app"
CAPTURE_START = r"start now|start|start recording|share screen|record screen|continue|next"


class Failure(Exception):
    """O cenário não pode continuar."""


class Node:
    def __init__(self, attributes):
        self.a = attributes
        self.box = tuple(map(int, re.findall(r"-?\d+", attributes.get("bounds", "")))) or (0, 0, 0, 0)

    id = property(lambda s: s.a.get("resource-id", "").rsplit("/", 1)[-1])
    text = property(lambda s: s.a.get("text", "").strip())
    label = property(lambda s: s.a.get("content-desc", "").strip())
    package = property(lambda s: s.a.get("package", ""))
    checkable = property(lambda s: s.a.get("checkable") == "true")
    checked = property(lambda s: s.a.get("checked") == "true")
    center = property(lambda s: ((s.box[0] + s.box[2]) // 2, (s.box[1] + s.box[3]) // 2))

    def says(self, pattern):
        return any(re.fullmatch(pattern, t, re.I) for t in (self.text, self.label) if t)

    def __repr__(self):
        return f"<{self.id} '{self.text or self.label}' {self.box}>"


def parse_nodes(xml):
    start = xml.find("<?xml")
    try:
        root = ET.fromstring(xml[start:xml.rindex("</hierarchy>") + 12] if start >= 0 else xml)
    except (ET.ParseError, ValueError):
        return []
    nodes = [Node(n.attrib) for n in root.iter("node")]
    return [n for n in nodes if n.box[2] > n.box[0] and n.box[3] > n.box[1]]


def find(nodes, key):
    """Um controle do app na tela. A aba "Record" tem o mesmo nome do botão de gravar: abas não contam."""
    ids, pattern = UI[key]
    nodes = [n for n in nodes if n.package == APP]
    tabs = [n.center for n in nodes if n.says("settings")]
    in_tabs = lambda n: any(abs(n.center[0] - x) < 24 or abs(n.center[1] - y) < 24 for x, y in tabs)
    return (next((n for n in nodes if n.id in ids), None)
            or next((n for n in nodes if n.says(pattern) and not in_tabs(n)), None))


def permission_button(nodes):
    return next((n for i in ALLOW_IDS for n in nodes if n.id == i), None)


def capture_step(nodes):
    """O próximo toque no diálogo de captura de tela, ou None se ele não está aberto."""
    system = [n for n in nodes if n.package == "com.android.systemui"]
    button = next((n for n in system if n.id == "button1" and n.says(CAPTURE_START)), None)
    single = next((n for n in system if n.says(SINGLE_APP)), None)
    entire = next((n for n in system if n.says(ENTIRE_SCREEN)), None)
    # Do Android 14 em diante a primeira opção costuma ser "um app": abre a lista e escolhe a tela inteira.
    # Com a lista aberta o botão some ou fica embaixo dela, e as duas opções aparecem.
    if single and entire:
        return entire
    if single and (button or any(n.id.startswith("screen_share_mode") for n in system)):
        return single
    return button


def parse_rows(text):
    """Saída de `content query`: `Row: 0 _id=1, _display_name=a, b.mp4, duration=3`."""
    rows = []
    for line in re.findall(r"^Row: \d+ (.*)$", text, re.M):
        parts = re.split(r", (?=(?:_id|_display_name|_data|duration|width|height|_size)=)", line)
        rows.append(dict(p.split("=", 1) for p in parts))
    return rows


def parse_notifications(text, package=APP):
    """Do `dumpsys notification --noredact`: título, textos e botões de cada notificação viva do pacote."""
    found = []
    # Só a lista de vivas: depois dela vêm fila, histórico e estatísticas.
    body = text.split("  Notification List:", 1)[-1].split("  Enqueued Notification List:", 1)[0]
    for block in re.split(r"(?=NotificationRecord\()", body)[1:]:
        if not re.match(rf"NotificationRecord\(\S+ pkg={re.escape(package)} ", block):
            continue
        texts = re.findall(r"android\.(?:title|text|bigText|subText|title\.big)=\w+ \((.*)\)\s*$", block, re.M)
        found.append({"texts": texts, "actions": re.findall(r'^\s+\[\d+\] "(.*?)" -> ', block, re.M)})
    return found


class Device:
    fps = 0  # ritmo do jogo de teste; 0 é o da tela
    reference = 0  # quadros por segundo do gravador do próprio Android, quando medido

    def __init__(self, serial=None, log=print):
        self.base = ["adb"] + (["-s", serial] if serial else [])
        self.log = log
        self.eyes = None
        self.api = 0

    # --- adb

    def adb(self, *args, timeout=60, check=False):
        try:
            p = subprocess.run([*self.base, *args], capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=timeout)
        except subprocess.TimeoutExpired:
            raise Failure(f"adb {' '.join(args)[:80]} não respondeu em {timeout} s")
        if check and p.returncode:
            raise Failure(f"adb {' '.join(args)[:80]}: {(p.stderr or p.stdout).strip()[:300]}")
        return p.stdout + (p.stderr if check else "")

    def sh(self, command, **k):
        return self.adb("shell", command, **k)

    def binary(self, command, path):
        with open(path, "wb") as f:
            subprocess.run([*self.base, "exec-out", command], stdout=f, stderr=subprocess.DEVNULL, timeout=60)

    def wait(self, what, probe, seconds=30, every=0.3):
        """Repete `probe` até dar algo verdadeiro. Fracassa dizendo o que esperava."""
        end = time.monotonic() + seconds
        while True:
            value = probe()
            if value:
                return value
            if time.monotonic() > end:
                raise Failure(f"esperei {seconds} s por: {what}")
            time.sleep(every)

    # --- preparo

    def setup(self):
        self.api = int(self.sh("getprop ro.build.version.sdk").strip() or 0)
        # No emulador é o processador que desenha a tela, joga e codifica. Um jogo no ritmo da tela gasta tudo
        # e o teste passa a medir a máquina, não o Lume.
        if self.sh("getprop ro.hardware").strip() in ("ranchu", "goldfish"):
            self.fps = 15
        if not self.api:
            raise Failure("nenhum aparelho responde ao adb")
        for s in ("global window_animation_scale 0", "global transition_animation_scale 0", "global animator_duration_scale 0",
                  "secure immersive_mode_confirmations confirmed", "global hide_error_dialogs 1", "system screen_off_timeout 1800000",
                  "global heads_up_notifications_enabled 0"):
            self.sh(f"settings put {s}")
        self.unlock()
        language = self.sh("getprop persist.sys.locale").strip() or self.sh("getprop ro.product.locale").strip()
        if not language.startswith("en"):
            self.log(f"    AVISO: o aparelho está em '{language}'; os textos procurados são em inglês")

    def install(self, app, probe):
        for package in (APP, PROBE):
            self.adb("uninstall", package)
        for apk in (app, probe):
            self.adb("install", "-r", apk, timeout=240, check=True)
        path = re.search(r"package:(\S+)", self.sh(f"pm path {PROBE}"))
        self.eyes = f"CLASSPATH={path[1]}:/system/framework/uiautomator.jar app_process /system/bin lume.probe.Eyes" if path else None

    def grant(self):
        self.sh(f"pm grant {APP} android.permission.RECORD_AUDIO")
        if self.api >= 33:
            self.sh(f"pm grant {APP} android.permission.POST_NOTIFICATIONS")

    def unlock(self):
        self.sh("input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard; cmd statusbar collapse")

    # --- tela

    def nodes(self):
        found = parse_nodes(self.sh(self.eyes)) if self.eyes else []
        if not found:
            found = parse_nodes(self.sh("uiautomator dump /data/local/tmp/ui.xml >/dev/null 2>&1; cat /data/local/tmp/ui.xml; rm -f /data/local/tmp/ui.xml"))
        # "System UI não está respondendo": comum em máquina lenta, e cobre tudo.
        waiting = next((n for n in found if n.id == "aerr_wait"), None)
        if waiting:
            self.log("    AVISO: diálogo de app sem resposta fechado")
            self.tap(waiting)
            return []
        return found

    def tap(self, node):
        x, y = node.center
        self.sh(f"input tap {x} {y}")
        return time.monotonic()

    def look_for(self, what, pick, seconds=60):
        """Procura na tela do app, rolando para baixo e voltando ao topo."""
        end, turn = time.monotonic() + seconds, 0
        while True:
            found = pick([n for n in self.nodes() if n.package == APP])
            if found:
                return found
            if time.monotonic() > end:
                raise Failure(f"não achei na tela do app em {seconds} s: {what}")
            # Duas vezes parado, porque a tela pode só estar chegando; depois três para baixo, três para cima.
            turn += 1
            if turn > 2:
                w, h = self.screen_size() or (720, 1280)
                a, b = (h * 7 // 10, h * 3 // 10) if (turn - 3) % 6 < 3 else (h * 3 // 10, h * 7 // 10)
                self.sh(f"input swipe {w // 2} {a} {w // 2} {b} 400")
            time.sleep(0.4)

    def open_app(self):
        self.sh(f"am start -W -n {MAIN}")

    def open_probe(self, orientation):
        """Abre o jogo de mentira e espera ele desenhar, já na orientação pedida."""
        pace = f" --ei fps {self.fps}" if self.fps else ""
        self.sh(f"am start -W -n {PROBE}/lume.probe.ProbeActivity --es orientation {orientation}{pace}")
        def ready():
            size = self.screen_size()
            turned = size and (size[0] > size[1]) == (orientation == "landscape")
            return turned and "ProbeActivity" in self.sh("dumpsys window | grep mCurrentFocus")
        # Folgado: logo depois de instalar, um emulador pode levar mais de meio minuto.
        self.wait(f"o jogo de teste na tela, em {orientation}", ready, 90)
        return time.monotonic()

    def screen_size(self):
        """Tamanho atual, já girado."""
        m = re.search(r"\bcur=(\d+)x(\d+)", self.sh("dumpsys window displays"))
        return (int(m[1]), int(m[2])) if m else None

    # --- sessão

    def service_alive(self):
        return bool(re.search(r"isForeground=true", self.sh(f"dumpsys activity services {APP}/lume.app.capture.CaptureService")))

    def notifications(self):
        return parse_notifications(self.sh("dumpsys notification --noredact"))

    def has_action(self, key):
        pattern = UI[key][1]
        return any(re.fullmatch(pattern, a, re.I) for n in self.notifications() for a in n["actions"])

    def answer_dialogs(self, done, seconds=90):
        """Responde às permissões e à captura como uma pessoa, até `done`. Devolve quando aceitou a captura."""
        end = time.monotonic() + seconds
        accepted = None
        while not done():
            nodes = self.nodes()
            button = permission_button(nodes)
            step = capture_step(nodes)
            touch = button or step or find(nodes, "continue")
            if touch:
                self.log(f"    diálogo: {touch}")
                at = self.tap(touch)
                if step and step.id == "button1":
                    accepted = at
                time.sleep(0.5)
            elif time.monotonic() > end:
                seen = [n.text or n.label for n in nodes if n.text or n.label]
                raise Failure(f"a captura não começou em {seconds} s; na tela: {seen[:12]}")
        return accepted

    def tap_notification(self, key):
        """Toca em um botão da notificação do Lume, abrindo o painel e expandindo-a se preciso."""
        end = time.monotonic() + 60
        tries = 0
        while time.monotonic() < end:
            if tries % 4 == 0:
                self.sh("cmd statusbar expand-notifications")
                time.sleep(0.5)
            nodes = self.nodes()
            button = next((n for n in nodes if n.says(UI[key][1]) and n.package != PROBE), None)
            if button:
                at = self.tap(button)
                self.sh("cmd statusbar collapse")
                return at
            texts = {t for n in self.notifications() for t in n["texts"]} | {"Lume"}
            rows = [n for n in nodes if n.text in texts]
            arrows = [n for n in nodes if n.says(r"expand.*") or n.id in ("expand_button", "expand_button_touch_container")]
            arrows = [n for n in arrows if not n.says(r"collapse.*")]
            near = [(abs(a.center[1] - r.center[1]), a) for r in rows for a in arrows]
            if near:
                self.tap(min(near, key=lambda p: p[0])[1])
            elif nodes and tries % 4 == 3:
                size = self.screen_size() or (720, 1280)
                self.sh(f"input swipe {size[0] // 2} {size[1] * 3 // 4} {size[0] // 2} {size[1] // 3} 300")
            tries += 1
            time.sleep(0.3)
        raise Failure(f"o botão '{key}' não apareceu na notificação; ela tem: {self.notifications()}")

    def reason(self, key, seconds=20):
        """Procura o motivo na notificação e, se não estiver lá, na tela do app. Devolve a frase."""
        pattern = REASON[key]
        def seen():
            texts = [t for n in self.notifications() for t in n["texts"]]
            return next((t for t in texts if re.search(pattern, t, re.I)), None)
        try:
            return "notificação: " + self.wait("motivo na notificação", seen, 8)
        except Failure:
            self.open_app()
            def shown():
                texts = [t for n in self.nodes() if n.package == APP for t in (n.text, n.label)]
                return next((t for t in texts if re.search(pattern, t, re.I)), None)
            return "app: " + self.wait(f"o motivo ({key}) na notificação ou no app", shown, seconds)

    # --- arquivos

    def gallery(self):
        """Vídeos do Lume que qualquer galeria vê: publicados, não os pendentes."""
        rows = parse_rows(self.sh("content query --uri content://media/external/video/media "
                                  "--projection _id:_display_name:_data:duration:width:height:_size"))
        return sorted((r for r in rows if "/Movies/Lume/" in r.get("_data", "")), key=lambda r: int(r["_id"]))

    def encoders_used(self):
        """Nomes dos encoders de vídeo que o sistema registrou. Só informativo."""
        text = self.sh("dumpsys media.metrics")
        names = re.findall(r"android\.media\.mediacodec\.codec=([\w.\-]+)", text)
        return sorted({n for n in names if re.search(r"enc", n, re.I) and not re.search(r"aac|opus|flac|amr", n, re.I)})
