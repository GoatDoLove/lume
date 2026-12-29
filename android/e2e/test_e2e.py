"""Roda os cenários contra um aparelho de mentira: prova o roteiro e a leitura das telas do sistema, não o Lume."""
import contextlib, io, os, re, shutil, sys, tempfile, unittest
from unittest import mock

import apk, device, e2e
from device import APP, PROBE, Device, capture_step, find, parse_nodes, parse_notifications, parse_rows, permission_button
from test_analyze import make

SYSTEM = "com.android.systemui"


def node(text="", id="", package=SYSTEM, box=(0, 0, 100, 50), label="", checkable=False, checked=False):
    return (f'<node text="{text}" resource-id="{id}" package="{package}" content-desc="{label}" checkable="{str(checkable).lower()}" '
            f'checked="{str(checked).lower()}" bounds="[{box[0]},{box[1]}][{box[2]},{box[3]}]" />')


def screen(*nodes):
    return "<?xml version='1.0' encoding='UTF-8'?><hierarchy>" + "".join(nodes) + "</hierarchy>"


START = {"id": "android:id/button1", "box": (300, 900, 500, 960)}
SPINNER = {"id": "com.android.systemui:id/screen_share_mode_options", "box": (50, 500, 650, 580)}


class Screens(unittest.TestCase):
    def step(self, *nodes):
        found = capture_step(parse_nodes("lixo antes\n" + screen(*nodes)))
        return found and found.text

    def test_capture_dialogs(self):
        cancel = node("Cancel", "android:id/button2")
        # Android 10 a 13.
        self.assertEqual(self.step(node("Start recording or casting with Lume?"), cancel, node("Start now", **START)), "Start now")
        # Android 14 e 15: abre em "um app"; troca antes de aceitar.
        self.assertEqual(self.step(node(**SPINNER), node("A single app", "android:id/text1"), cancel, node("Start", **START)), "A single app")
        self.assertEqual(self.step(node("A single app"), node("Entire screen", box=(50, 600, 650, 680))), "Entire screen")
        self.assertEqual(self.step(node(**SPINNER), node("Entire screen", "android:id/text1"), cancel, node("Start", **START)), "Start")
        # Android 16.
        self.assertEqual(self.step(node(**SPINNER), node("Share one app"), cancel, node("Next", **START)), "Share one app")
        self.assertEqual(self.step(node(**SPINNER), node("Share entire screen"), cancel, node("Share screen", **START)), "Share screen")
        # Nada disso é a captura.
        self.assertIsNone(self.step(node("Start", "android:id/button1", package=APP)))
        self.assertIsNone(self.step(node("Entire screen")))

    def test_permission_dialogs(self):
        for package in ("com.android.permissioncontroller", "com.google.android.permissioncontroller"):
            nodes = parse_nodes(screen(node("Allow", f"{package}:id/permission_allow_button", package), node("Don’t allow", f"{package}:id/permission_deny_button", package)))
            self.assertEqual(permission_button(nodes).text, "Allow")

    def test_find(self):
        nodes = parse_nodes(screen(node("Record", package=APP), node("Iniciar", "record", APP), node("Start", package=SYSTEM)))
        self.assertEqual(find(nodes, "record").text, "Iniciar")
        tabs = [node("Record", package=APP, box=(60, 1200, 180, 1230)), node("Settings", package=APP, box=(540, 1200, 660, 1230))]
        self.assertIsNone(find(parse_nodes(screen(*tabs, node("Record", package=SYSTEM, box=(0, 100, 90, 200)))), "record"))
        self.assertEqual(find(parse_nodes(screen(*tabs, node(label="Record", package=APP, box=(200, 300, 520, 620)))), "record").center, (360, 460))

    def test_reasons_do_not_mix(self):
        said = {"locked": "The screen was locked, so Android stopped the capture. What was recorded is saved.",
                "system": "Android or another app stopped the capture. What was recorded is saved.",
                "recovered": "1 interrupted recording was recovered."}
        for key in said:
            self.assertEqual([k for k in said if re.search(device.REASON[key], said[k], re.I)], [key])
        self.assertIsNone(re.search(device.REASON["recovered"], "A recording was interrupted and could not be recovered.", re.I))

    def test_broken_screen_is_empty(self):
        self.assertEqual(parse_nodes("ERROR: could not get idle state."), [])
        self.assertEqual(parse_nodes("<?xml version='1.0'?><hierarchy><node"), [])

    def test_media_rows(self):
        rows = parse_rows("Row: 0 _id=7, _display_name=Jogo, parte 1.mp4, _data=/storage/emulated/0/Movies/Lume/a.mp4, duration=NULL, width=720, height=1280, _size=9\nRow: 1 _id=8, _display_name=b, _data=/x\n")
        self.assertEqual(rows[0]["_display_name"], "Jogo, parte 1.mp4")
        self.assertEqual((rows[0]["_size"], rows[1]["_data"]), ("9", "/x"))
        self.assertEqual(parse_rows("No result found."), [])

    def test_notifications(self):
        text = Fake.notification(APP, "Recording", ["Pause", "Stop"]) + Fake.notification(PROBE, "x", ["Resume"])
        text = "  Notification List:\n" + text + "\n  Enqueued Notification List:\n" + Fake.notification(APP, "old", ["Resume"])
        self.assertEqual(parse_notifications(text), [{"texts": ["Recording", "a (b)"], "actions": ["Pause", "Stop"]}])


class Package(unittest.TestCase):
    def test_permissions(self):
        good = "".join(f"uses-permission: name='{p}'\n" for p in apk.EXPECTED)
        badging = f"package: name='{APP}' versionCode='1' versionName='0.1.0'\n"
        self.assertEqual(apk.problems(badging, good), [])
        self.assertIn("INTERNET", apk.problems(badging, good + "uses-permission: name='android.permission.INTERNET'\n")[0])
        self.assertEqual(len(apk.problems(badging, good + "uses-permission-sdk-23: name='android.permission.CAMERA'\n")), 1)
        self.assertEqual(len(apk.problems(badging + "application-debuggable\n", "")), len(apk.EXPECTED) + 1)


class Clock:
    t = 1000.0

    def monotonic(self):
        return self.t

    def sleep(self, seconds):
        self.t += seconds


class Fake(Device):
    """Um Lume mínimo atrás do mesmo adb. Os vídeos são do ffmpeg, com a duração que a sessão teve."""

    def __init__(self, clock, folder, api=36, fault=""):
        super().__init__(log=lambda *_: None)
        self.clock, self.folder, self.api, self.fault = clock, folder, api, fault
        self.eyes = "lume.probe.Eyes"
        self.files, self.count = [], 0
        self.reset()

    def reset(self):
        self.replay = self.scrolled = self.only = False
        self.front, self.dialog, self.shade = "", "", False
        self.rec, self.session, self.text = "", False, ""
        self.start = self.paused = self.pause_at = 0
        self.width, self.height, self.stolen, self.alive, self.pending = 360, 640, False, False, None

    # --- o app

    def save(self, seconds):
        self.count += 1
        path = os.path.join(self.folder, f"{self.count}.mp4")
        sound = self.fault != "mute"
        make(path, max(1, round(seconds)), delay=0.04, size=f"{self.width}x{self.height}", audio=sound, fps=15)
        self.files.append(path)

    def act(self, action):
        if action == "Pause":
            self.rec, self.pause_at = "Paused", self.clock.t
        elif action == "Resume":
            self.rec = "Recording"
            self.paused += 0 if self.fault == "pause" else self.clock.t - self.pause_at
        elif action == "Save last 30 s":
            self.save(min(30, self.clock.t - self.start))
        elif action == "Stop":
            self.finish("")
            self.session = self.replay
        elif action == "End session":
            self.session = False
        elif action == "Start":
            self.rec, self.session, self.start, self.paused, self.text = "Recording", True, self.clock.t, 0, ""

    def finish(self, text):
        self.save(self.clock.t - self.start - self.paused)
        self.rec, self.session, self.text = "", False, text

    @property
    def actions(self):
        return {"Recording": ["Pause", "Stop"], "Paused": ["Resume", "Stop"], "": ["Record"]}[self.rec] + (["Save last 30 s"] if self.replay else []) + ([] if self.rec else ["End session"])

    # --- o adb

    @staticmethod
    def notification(package, text, actions):
        return (f"    NotificationRecord(0x0a: pkg={package} user=UserHandle{{0}} id=1 tag=null importance=2 key=0|x: Notification())\n"
                + "      actions={\n" + "".join(f'        [{i}] "{a}" -> PendingIntent{{x}}\n' for i, a in enumerate(actions)) + "        }\n"
                + f"      extras={{\n        android.title=String ({text})\n        android.text=SpannableString (a (b))\n      }}\n")

    def nodes(self):
        self.clock.sleep(1)
        out = []
        if self.dialog == "permission":
            out = [node("Not now", "", APP), node("Continue", "", APP, (300, 900, 500, 960))]
        elif self.dialog == "system permission":
            out = [node("While using the app", "x:id/permission_allow_foreground_only_button")]
        elif self.dialog == "single":
            out = [node(**SPINNER), node("Share one app", box=(60, 510, 300, 560)), node("Next", **START)]
        elif self.dialog == "list":
            out = [node("Share one app", box=(60, 510, 300, 560)), node("Share entire screen", box=(60, 600, 300, 660))]
        elif self.dialog == "entire":
            out = [node(**SPINNER), node("Share entire screen", box=(60, 510, 300, 560)), node("Share screen", **START)]
        elif self.shade:
            out = [node("Lume", box=(100, 200, 200, 230)), node(label="Expand", id="android:id/expand_button", box=(600, 200, 640, 230))]
            if self.shade == "open":
                out += [node(a, box=(100 + 150 * i, 300, 240 + 150 * i, 350)) for i, a in enumerate(self.actions)]
        elif self.front == APP:
            out = [node("Record", "", APP, (30, 1200, 180, 1230)), node("Settings", "", APP, (540, 1200, 660, 1230)), node(self.text, package=APP)]
            if self.scrolled:
                out += [node("", "", APP, (20, 690, 700, 760), checkable=True, checked=self.replay), node("Instant replay", "", APP, (20, 700, 300, 750))]
            else:
                out.append(node("", "", APP, (200, 300, 520, 620), label="Record"))
        self.shown = parse_nodes(screen(*out))
        return self.shown

    def touch(self, x, y):
        hit = [n for n in self.shown if n.box[0] <= x <= n.box[2] and n.box[1] <= y <= n.box[3]][-1]
        name = hit.text or hit.label
        if self.dialog:
            self.dialog = {"permission": "system permission", "system permission": "single", "single": "list", "list": "entire", "entire": ""}[self.dialog]
            if not self.dialog:
                if self.stolen == "asked":
                    self.stolen = True
                    self.finish("Android or another app stopped the capture.")
                elif self.fault != "never starts":
                    self.act("Start")
                    if self.only:
                        self.rec, self.replay, self.only = "Recording" if self.fault == "records" else "", True, False
        elif name == "Expand":
            self.shade = "open"
        elif hit.checkable or name == "Instant replay":
            self.replay = not self.replay
        elif self.shade:
            self.act(name)
        elif name == "Record":
            self.dialog = "single" if self.granted else "permission"

    def sh(self, command, **_):
        self.clock.sleep(0.3)
        has = lambda text: text in command
        if has(f"pm clear {APP}"):
            self.reset()
            self.granted = False
        if has("pm grant"):
            self.granted = True
        if has("input swipe"):
            y = list(map(int, re.findall(r"\d+", command)))
            self.scrolled = y[1] > y[3]
        if has("input tap"):
            self.touch(*map(int, re.findall(r"\d+", command)))
        if has("KEYCODE_SLEEP"):
            self.finish("" if self.fault == "no reason" else "Stopped because the screen was locked")
        if has("expand-notifications"):
            self.shade = self.shade or "closed"
        if has("collapse"):
            self.shade = False
        if has("click-tile"):
            if device.REPLAY_TILE in command:
                if self.session:
                    self.act("Save last 30 s")
                else:
                    self.only, self.dialog = True, "single"
            elif self.rec:
                self.finish("")
            else:
                self.dialog = "single"
        if has("am start"):
            self.front = PROBE if PROBE in command else APP
            if has("StealActivity"):
                self.stolen, self.dialog = "asked", "single"
            if has("landscape") and self.width < self.height:
                self.save(self.clock.t - self.start)
                self.width, self.height, self.start = self.height, self.width, self.clock.t
            if self.pending and has("MainActivity"):
                self.save(self.pending)
                self.pending, self.text = None, "1 interrupted recording was recovered."
        if has("su 0 kill"):
            self.pending, self.rec, self.session, self.alive = self.clock.t - self.start - 1, "", False, True
        if has("pidof"):
            return "" if self.alive else "123"
        if has("mCurrentFocus"):
            return "mCurrentFocus=Window{1 u0 x/lume.probe.ProbeActivity}"
        if has("dumpsys window displays"):
            return f"  init=720x1280 cur={self.width}x{self.height} app=1x1"
        if has("dumpsys activity services"):
            return f"  isForeground={str(self.session).lower()} foregroundId=1"
        if has("dumpsys notification"):
            return "  Notification List:\n" + (self.notification(APP, self.rec or "Ready", self.actions) if self.session else self.notification(APP, self.text or "Saved", []))
        if has("logcat -d -s LumeProbe"):
            return "I LumeProbe: fps=30\n" * 3 + ("I LumeProbe: captura tomada" if self.stolen is True else "")
        if has("logcat -b crash") and self.fault == "crash":
            return f"E AndroidRuntime: FATAL EXCEPTION: main\nE AndroidRuntime: Process: {APP}, PID: 1\nE AndroidRuntime: java.lang.IllegalStateException: x\n"
        if has("content query"):
            return "".join(f"Row: {i} _id={i}, _display_name={os.path.basename(f)}, _data=/storage/emulated/0/Movies/Lume/{f}, _size=1\n" for i, f in enumerate(self.files))
        return ""

    def adb(self, *args, **_):
        if args[0] == "pull":
            # O gravador do próprio Android não existe aqui: fica sem comparação.
            if "/Movies/Lume/" in args[1]:
                shutil.copy(args[1].split("/Movies/Lume/")[1], args[2])
        return "package:/x.apk"

    def binary(self, command, path):
        open(path, "w").close()

    def setup(self):
        pass


class Scenarios(unittest.TestCase):
    def go(self, names="", fault="", extra=()):
        folder = tempfile.mkdtemp(prefix="lume")
        self.addCleanup(shutil.rmtree, folder)
        clock = Clock()
        fake = Fake(clock, folder, fault=fault)
        args = ["e2e.py", "--app", "a", "--probe", "p", "--saida", os.path.join(folder, "out"), *(["--so", names] if names else []), *extra]
        out = io.StringIO()
        with (mock.patch.object(device, "time", clock), mock.patch.object(e2e, "time", clock), mock.patch.object(e2e, "now", clock.monotonic),
              mock.patch.object(e2e, "Device", lambda *_: fake), mock.patch.object(e2e.shutil, "which", lambda _: "x"),
              mock.patch.object(sys, "argv", args), mock.patch.dict(os.environ, {"GITHUB_STEP_SUMMARY": os.path.join(folder, "resumo.md")}),
              contextlib.redirect_stdout(out)):
            code = e2e.main()
        self.assertTrue(os.path.getsize(os.path.join(folder, "resumo.md")))
        return code, out.getvalue()

    def test_everything_passes(self):
        code, out = self.go()
        self.assertEqual(code, 0, out)
        self.assertEqual(out.count("passou  "), len(e2e.SCENARIOS), out)

    def test_failures_are_reported_and_do_not_stop_the_rest(self):
        code, out = self.go("bloquear,pausar", "pause")
        self.assertEqual(code, 1)
        self.assertRegex(out, r"passou  bloquear")
        self.assertRegex(out, r"FALHOU  pausar")
        for names, fault, words in (("gravar", "never starts", "a captura não começou"), ("bloquear", "no reason", "o motivo"),
                                    ("gravar", "crash", "o app travou: java.lang.IllegalStateException"), ("gravar", "mute", "SEM SOM DO JOGO"), ("bloco-replay", "records", "nada está sendo gravado")):
            with self.subTest(fault=fault):
                code, out = self.go(names, fault)
                self.assertEqual(code, 1)
                self.assertIn(words, out)

    def test_missing_sound_can_be_untested_but_never_a_pass(self):
        code, out = self.go("gravar", "mute", ["--som-opcional"])
        self.assertEqual(code, 0)
        self.assertIn("NÃO TESTADO EM PARTE  gravar", out)
        self.assertNotIn("passou  ", out)


if __name__ == "__main__":
    unittest.main()
