"""Confere um vídeo gravado por cima do :probe. Só usa ffmpeg e ffprobe do PATH.

Uso avulso: python3 analyze.py video.mp4
"""
import json, re, subprocess, sys

# O desenho do ProbeActivity: oito faixas na metade de cima, clarão entre 50% e 75% da altura.
PATCHES = [(255, 0, 0), (0, 255, 0), (0, 0, 255), (128, 128, 128), (255, 255, 255), (0, 0, 0), (255, 178, 122), (154, 77, 255)]
COLOR_TOLERANCE = 30  # de 255; encoder de software e 4:2:0 erram mais que os de hardware
SILENCE_DB = -50.0
CALM = 5  # segundos


def run(*args, text=True):
    return subprocess.run(args, capture_output=True, text=text, errors="replace" if text else None)


class Video:
    def __init__(self, path):
        self.path = path
        out = run("ffprobe", "-v", "error", "-show_streams", "-show_format", "-show_packets",
                  "-show_entries", "packet=stream_index,pts_time,dts_time", "-of", "json", path)
        if out.returncode:
            raise ValueError(f"o arquivo não abre: {out.stderr.strip()[:300]}")
        data = json.loads(out.stdout)
        streams = {s["codec_type"]: s for s in reversed(data["streams"])}
        if "video" not in streams:
            raise ValueError("o arquivo não tem vídeo")
        self.video, self.audio = streams["video"], streams.get("audio")
        self.duration = float(data["format"]["duration"])
        self.bitrate = int(data["format"].get("bit_rate", 0))
        rotated = any(abs(int(d.get("rotation", 0))) % 180 == 90 for d in self.video.get("side_data_list", []))
        size = self.video["width"], self.video["height"]
        self.width, self.height = size[::-1] if rotated else size
        self.times = sorted(self._times(data["packets"], self.video, "pts_time"))
        dts = self._times(data["packets"], self.video, "dts_time")
        self.ordered = all(a < b for a, b in zip(dts, dts[1:]))

    @staticmethod
    def _times(packets, stream, key):
        return [float(p[key]) for p in packets if p["stream_index"] == stream["index"] and key in p]

    @property
    def fps(self):
        return len(self.times) / self.duration if self.duration else 0

    @property
    def steady_fps(self):
        """
        Quadros em um segundo típico dos melhores 5 s seguidos: o ritmo com o jogo sozinho. Fora daí o roteiro abre a
        notificação e lê a tela, e no emulador é isso que gasta o processador. Travadas são com `largest_gap`.
        """
        first = self.times[0]
        counts = [0] * int(self.times[-1] - first)
        for t in self.times:
            if t - first < len(counts):
                counts[int(t - first)] += 1
        if len(counts) < 3:
            return self.fps
        return max(median(counts[i:i + CALM]) for i in range(max(1, len(counts) - CALM + 1)))

    @property
    def largest_gap(self):
        return max((b - a for a, b in zip(self.times, self.times[1:])), default=0)

    @property
    def track_mismatch(self):
        """Quanto uma faixa passa da outra, em segundos."""
        if not self.audio or "duration" not in self.audio or "duration" not in self.video:
            return None
        return abs(float(self.audio["duration"]) - float(self.video["duration"]))

    def __str__(self):
        a = f"{self.audio['codec_name']} {self.audio.get('sample_rate')} Hz {self.audio.get('channels')} canais" if self.audio else "sem faixa de som"
        return (f"{self.video['codec_name']} {self.width}x{self.height}, {self.duration:.2f} s, {len(self.times)} quadros "
                f"({self.fps:.1f}/s), maior intervalo {self.largest_gap * 1000:.0f} ms, {self.bitrate / 1e6:.1f} Mbps, {a}")

    def decode_errors(self):
        """Tudo que o ffmpeg reclama ao decodificar o arquivo inteiro. Vazio é bom."""
        # Base de tempo fina: com a do padrão, quadros próximos caem no mesmo instante e viram erro falso.
        out = run("ffmpeg", "-v", "error", "-xerror", "-i", self.path, "-map", "0", "-fps_mode", "passthrough",
                  "-enc_time_base:v", "1/90000", "-f", "null", "-")
        return out.stderr.strip() or (f"ffmpeg saiu com {out.returncode}" if out.returncode else "")

    def colors(self):
        """Olha um quadro por segundo. Devolve (erros por quadro, matriz usada): 0 a 255, menor é melhor."""
        tag = self.video.get("color_space", "unknown")
        known = {"bt709": "bt709", "smpte170m": "bt601", "bt470bg": "bt601"}.get(tag)
        results = []
        for matrix in [known] if known else ["bt709", "bt601"]:
            errors = self._color_errors(matrix)
            results.append((min(errors, default=255), errors, matrix if known else f"{matrix}, o arquivo não diz"))
        return min(results, key=lambda r: r[0])[1:]

    def _color_errors(self, matrix):
        w, h = 80, 16
        raw = run("ffmpeg", "-v", "error", "-i", self.path, "-an", "-vf",
                  f"fps=1:start_time=0,scale={w}:{h}:flags=area:in_color_matrix={matrix}", "-pix_fmt", "rgb24",
                  "-f", "rawvideo", "-", text=False).stdout
        size = w * h * 3
        return [self._frame_error(raw[i:i + size], w, h) for i in range(0, len(raw) - size + 1, size)]

    @staticmethod
    def _frame_error(frame, w, h):
        worst = 0
        for i, want in enumerate(PATCHES):
            at = (h // 4 * w + i * w // 8 + w // 16) * 3
            worst = max(worst, *(abs(a - b) for a, b in zip(frame[at:at + 3], want)))
        return worst

    def peak_db(self):
        """Volume máximo da faixa de som; None sem faixa."""
        if not self.audio:
            return None
        out = run("ffmpeg", "-hide_banner", "-i", self.path, "-vn", "-af", "volumedetect", "-f", "null", "-").stderr
        found = re.search(r"max_volume: (-?[\d.]+|-inf) dB", out)
        return float(found[1]) if found else float("-inf")

    def _onsets(self, args, pattern):
        out = run("ffmpeg", "-hide_banner", "-i", self.path, *args, "-f", "null", "-").stderr
        return [float(x) for x in re.findall(pattern, out)]

    def flashes(self):
        # d curto: num emulador lento o clarão de 150 ms pode durar um quadro só.
        return self._onsets(["-an", "-vf", "crop=iw/2:ih/8:iw/4:ih*9/16,negate,blackdetect=d=0.02:pix_th=0.3"], r"black_start:([\d.]+)")

    def beeps(self):
        return self._onsets(["-vn", "-af", "silencedetect=n=-35dB:d=0.3"], r"silence_end: ([\d.]+)") if self.audio else []

    def sync(self):
        """[(instante do clarão, bipe menos clarão em ms)]: positivo é som atrasado."""
        beeps = self.beeps()
        pairs = [(f, min((b - f for b in beeps), key=abs) * 1000) for f in self.flashes() if beeps]
        return [(f, d) for f, d in pairs if abs(d) < 500]


def median(values):
    values = sorted(values)
    n = len(values)
    return (values[(n - 1) // 2] + values[n // 2]) / 2 if n else None


if __name__ == "__main__":
    v = Video(sys.argv[1])
    pairs = v.sync()
    errors, matrix = v.colors()
    print(v)
    print("decodificação:", v.decode_errors() or "sem erro")
    print(f"cores (erro por segundo de vídeo, matriz {matrix}):", errors)
    print("pico do som:", v.peak_db(), "dB")
    print("bipe - clarão, ms:", [round(d) for _, d in pairs], "mediana", median([d for _, d in pairs]))
