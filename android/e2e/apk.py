"""Confere o APK final (não o manifesto do código) e o prepara para baixar: Lume-<versão>.apk e SHA256SUMS.

Uso: python3 apk.py app-release.apk pasta-de-saida
"""
import glob, hashlib, os, re, shutil, subprocess, sys

PACKAGE = "io.github.goatdolove.lume"
P = "android.permission."
# Permissão nova no app é decisão, não acidente de biblioteca: entra aqui de propósito.
EXPECTED = {P + n for n in ("FOREGROUND_SERVICE", "FOREGROUND_SERVICE_MEDIA_PROJECTION", "FOREGROUND_SERVICE_MICROPHONE",
                            "RECORD_AUDIO", "POST_NOTIFICATIONS")} | {
    PACKAGE + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"}  # do androidx.core; só vale dentro do próprio app


def problems(badging, permissions):
    """`badging` e `permissions`: saídas do `aapt2 dump`. Devolve a lista do que está errado."""
    found = set(re.findall(r"^uses-permission(?:-sdk-\d+)?: name='([^']+)'", permissions, re.M))
    bad = [f"permissão fora da lista: {p}" for p in sorted(found - EXPECTED)]
    bad += [f"permissão que falta: {p}" for p in sorted(EXPECTED - found)]
    if P + "INTERNET" in found:
        bad.insert(0, "o APK pede INTERNET; o Lume não faz nenhuma conexão")
    if f"package: name='{PACKAGE}'" not in badging:
        bad.append("o pacote não é " + PACKAGE)
    if "application-debuggable" in badging:
        bad.append("o APK é de depuração")
    return bad


def main(apk, folder):
    home = os.environ.get("ANDROID_HOME") or os.environ["ANDROID_SDK_ROOT"]
    tools = max(glob.glob(os.path.join(home, "build-tools", "*", "")), key=lambda d: [int(x) for x in re.findall(r"\d+", os.path.basename(d[:-1]))])
    run = lambda tool, *a: subprocess.run([tools + tool, *a], check=True, capture_output=True, text=True).stdout
    badging, permissions = run("aapt2", "dump", "badging", apk), run("aapt2", "dump", "permissions", apk)
    print(permissions)
    print(run("apksigner", "verify", "--print-certs", apk))
    bad = problems(badging, permissions)
    if bad:
        print("REPROVADO:", *bad, sep="\n  - ")
        return 1
    version = re.search(r"versionName='([^']+)'", badging)[1]
    os.makedirs(folder, exist_ok=True)
    name = f"Lume-{version}.apk"
    shutil.copy(apk, os.path.join(folder, name))
    with open(apk, "rb") as f:
        digest = hashlib.sha256(f.read()).hexdigest()
    with open(os.path.join(folder, "SHA256SUMS"), "w", newline="\n") as f:
        f.write(f"{digest}  {name}\n")
    print(f"{name}: {os.path.getsize(apk) / 1e6:.1f} MB, sem INTERNET, só as permissões esperadas\n{digest}")
    return 0


if __name__ == "__main__":
    sys.exit(main(*sys.argv[1:]))
