#!/usr/bin/env bash
# Emulador para o teste de ponta a ponta na CI, sem janela. Precisa de ANDROID_HOME e KVM.
#   emulator.sh install 36     baixa o emulador e a imagem, e confere a aceleração
#   emulator.sh prepare 36     cria o aparelho e faz o primeiro boot (o demorado), para o cache
#   emulator.sh start 36       liga e espera ficar pronto
set -euo pipefail

api=$2
target=${EMULATOR_TARGET:-default}
image="system-images;android-$api;$target;x86_64"
avd="lume$api"
# Dito por extenso: sem isto o avdmanager e o emulador escolhem pastas diferentes conforme a máquina.
export ANDROID_AVD_HOME=${ANDROID_AVD_HOME:-$HOME/.android/avd}
home=$ANDROID_AVD_HOME
mkdir -p "$home"
log=${EMULATOR_LOG:-$PWD/emulator.log}
bin=$ANDROID_HOME/cmdline-tools/latest/bin
emulator=$ANDROID_HOME/emulator/emulator
export PATH="$ANDROID_HOME/platform-tools:$PATH"

install() {
    set +o pipefail
    yes | "$bin/sdkmanager" --licenses > /dev/null
    set -o pipefail
    "$bin/sdkmanager" --install emulator platform-tools "$image" | tr '\r' '\n' | grep -v '^\[' || true
    [ -x "$emulator" ] || { echo "::error::o emulador não foi instalado"; exit 1; }
    "$emulator" -version | head -1
    if ! "$emulator" -accel-check; then
        echo "::error::Esta máquina não oferece KVM: sem aceleração o emulador não serve para gravar vídeo. Nada foi testado no Android $api."
        ls -l /dev/kvm || true
        exit 1
    fi
}

create() {
    rm -rf "${home:?}/$avd.avd" "$home/$avd.ini"
    echo no | "$bin/avdmanager" create avd --force --name "$avd" --package "$image" --device pixel > /dev/null
    local config="$home/$avd.avd/config.ini"
    # Tela pequena: quem desenha e codifica aqui é o processador da máquina da CI.
    while IFS='=' read -r key value; do
        sed -i "/^$key *=/d" "$config"
        echo "$key=$value" >> "$config"
    done <<END
hw.lcd.width=720
hw.lcd.height=1280
hw.lcd.density=320
hw.ramSize=3072
hw.cpu.ncore=$(nproc)
disk.dataPartition.size=4G
hw.audioOutput=yes
hw.audioInput=yes
hw.keyboard=yes
showDeviceFrame=no
END
}

ready() {
    [ "$(adb shell getprop sys.boot_completed 2> /dev/null | tr -d '\r')" = 1 ] &&
        adb shell pm path android > /dev/null 2>&1 &&
        adb shell dumpsys window 2> /dev/null | grep 'mCurrentFocus=.*[Ll]auncher' > /dev/null
}

boot() {
    rm -rf "${home:?}/$avd.avd/"*.lock
    # -no-audio tiraria a placa de som do aparelho; assim só o computador é que não toca.
    QEMU_AUDIO_DRV=none nohup "$emulator" -avd "$avd" -no-window -no-snapshot -no-boot-anim -gpu swiftshader_indirect \
        -camera-back none -camera-front none > "$log" 2>&1 &
    local pid=$! end=$((SECONDS + 420))
    while ! ready; do
        if ! kill -0 "$pid" 2> /dev/null; then echo "o emulador fechou sozinho:"; tail -20 "$log"; return 1; fi
        if [ $SECONDS -gt $end ]; then
            # Ligado sem a tela inicial na frente (diálogo por cima) ainda serve; o teste lida com isso.
            [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ] && { echo "::warning::ligou, mas sem a tela inicial na frente"; return 0; }
            echo "não ligou em 7 minutos:"; tail -20 "$log"; kill "$pid"; return 1
        fi
        sleep 2
    done
    echo "Android $api pronto em $SECONDS s"
}

off() {
    adb shell 'sync; reboot -p' || true
    for _ in $(seq 60); do pgrep -f "[-]avd $avd" > /dev/null || return 0; sleep 1; done
    adb emu kill || true
    sleep 3
}

case $1 in
    install) install ;;
    prepare) create; boot; off ;;
    start) boot || { echo "tentando com um aparelho novo"; create; boot; } ;;
    *) echo "uso: $0 install|prepare|start API"; exit 2 ;;
esac
