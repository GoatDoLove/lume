"""Prova o analisador com vídeos sintéticos de resposta conhecida. python3 -m unittest discover android/e2e"""
import os, shutil, subprocess, tempfile, unittest

from analyze import COLOR_TOLERANCE, PATCHES, SILENCE_DB, Video, median


def make(path, seconds=6, delay=0.0, size="360x640", patches=PATCHES, fps=30, video="", audio=True, volume=0.6, matrix="bt709", tag=True):
    """O desenho do probe, com o bipe `delay` segundos depois do clarão."""
    boxes = [f"drawbox=x=iw*{i}/8:y=0:w=iw/8:h=ih/2:c=0x{r:02x}{g:02x}{b:02x}:t=fill" for i, (r, g, b) in enumerate(patches)]
    flash = "drawbox=x=0:y=ih/2:w=iw:h=ih/4:c=white:t=fill:enable='lt(mod(t,1),0.149)*gt(t,0.5)'"
    chain = ",".join(["format=gbrp", *boxes, flash, *([video] if video else []), f"scale=out_color_matrix={matrix}", "format=yuv420p"])
    args = ["ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", f"color=black:s={size}:r={fps}:d={seconds}"]
    if audio:
        beep = f"{volume}*sin(2*PI*1000*t)*lt(mod(t-({delay})+1,1),0.1)*gt(t-({delay}),0.5)"
        args += ["-f", "lavfi", "-i", f"aevalsrc='{beep}':s=48000:d={seconds}", "-c:a", "aac"]
    args += ["-vf", chain, "-fps_mode", "passthrough", "-c:v", "libx264", "-preset", "ultrafast", "-bf", "0"]
    if tag:
        name = {"bt709": "bt709", "bt601": "smpte170m"}[matrix]
        args += ["-colorspace", name, "-color_primaries", name, "-color_trc", name, "-color_range", "tv"]
    subprocess.run([*args, path], check=True)
    return Video(path)


class Analyze(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp(prefix="lume")
        self.addCleanup(shutil.rmtree, self.dir)
        self.path = os.path.join(self.dir, "v.mp4")

    def test_known_delays_are_measured(self):
        for delay in (-0.080, 0.0, 0.045, 0.200):
            with self.subTest(delay=delay):
                pairs = make(self.path, delay=delay).sync()
                self.assertGreaterEqual(len(pairs), 4)
                self.assertAlmostEqual(median([d for _, d in pairs]), delay * 1000, delta=15)

    def test_delay_with_uneven_slow_frames(self):
        # Quadros faltando, como num emulador lento: o clarão continua onde estava.
        v = make(self.path, seconds=8, delay=0.05, fps=60, video="select='not(mod(n,4))+not(mod(n,7))'")
        self.assertLess(v.fps, 30)
        self.assertAlmostEqual(median([d for _, d in v.sync()]), 50, delta=30)
        self.assertEqual(v.decode_errors(), "")

    def test_irregular_times_are_not_damage(self):
        # O Android entrega quadros quando a tela muda, a qualquer milissegundo.
        subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc=d=5:r=1000", "-vf", "select='gt(random(0),0.97)'", "-fps_mode", "passthrough",
                        "-enc_time_base", "1/90000", "-video_track_timescale", "90000", "-c:v", "libx264", "-bf", "0", self.path], check=True)
        v = Video(self.path)
        self.assertTrue(v.ordered)
        self.assertEqual(v.decode_errors(), "")

    def test_drift_shows_up(self):
        v = make(self.path, seconds=10, delay="0.02+t*0.01")
        d = [x for _, x in v.sync()]
        self.assertGreater(d[-1] - d[0], 50)

    def test_good_file(self):
        v = make(self.path)
        self.assertEqual((v.width, v.height), (360, 640))
        self.assertAlmostEqual(v.duration, 6, delta=0.1)
        self.assertAlmostEqual(v.fps, 30, delta=0.6)
        self.assertEqual(len(v.times), 180)
        self.assertTrue(v.ordered)
        self.assertLess(v.largest_gap, 0.04)
        self.assertLess(v.track_mismatch, 0.1)
        self.assertEqual(v.decode_errors(), "")
        self.assertGreater(v.peak_db(), -10)

    def test_colors(self):
        for matrix in ("bt709", "bt601"):
            for tag in (True, False):
                with self.subTest(matrix=matrix, tag=tag):
                    errors, used = make(self.path, matrix=matrix, tag=tag).colors()
                    self.assertEqual(len(errors), 6)
                    self.assertLessEqual(max(errors), 12)
                    self.assertTrue(used.startswith(matrix))
        # Vermelho e azul trocados, o erro clássico de conversão.
        errors, _ = make(self.path, patches=[p[::-1] for p in PATCHES]).colors()
        self.assertGreater(min(errors), COLOR_TOLERANCE)
        self.assertGreater(min(make(self.path, patches=[(40, 40, 40)] * 8).colors()[0]), COLOR_TOLERANCE)

    def test_silence_is_not_sound(self):
        v = make(self.path, volume=0)
        self.assertLess(v.peak_db(), SILENCE_DB)
        self.assertEqual(v.sync(), [])
        v = make(self.path, audio=False)
        self.assertIsNone(v.peak_db())
        self.assertEqual(v.sync(), [])

    def test_frozen_stretch(self):
        v = make(self.path, video="select='not(between(t,2,3.5))'")
        self.assertAlmostEqual(v.largest_gap, 1.5, delta=0.1)

    def test_pace_is_the_game_alone(self):
        v = Video.__new__(Video)
        slow = [i / 5 for i in range(50)]
        v.times = slow + [10 + i / 15 for i in range(90)]
        self.assertEqual(v.steady_fps, 15)
        v.times = slow
        self.assertEqual(v.steady_fps, 5)

    def test_damage_is_noticed(self):
        make(self.path)
        with open(self.path, "r+b") as f:
            f.seek(os.path.getsize(self.path) // 2)
            f.write(b"\xff" * 4000)
        self.assertNotEqual(Video(self.path).decode_errors(), "")
        with open(self.path, "r+b") as f:
            f.truncate(5000)
        with self.assertRaises(ValueError):
            Video(self.path)

    def test_rotation_metadata(self):
        make(self.path)
        turned = os.path.join(self.dir, "r.mp4")
        subprocess.run(["ffmpeg", "-v", "error", "-display_rotation", "90", "-i", self.path, "-c", "copy", turned], check=True)
        v = Video(turned)
        self.assertEqual((v.width, v.height), (640, 360))


if __name__ == "__main__":
    unittest.main()
