"""Prepara e descreve a saída de som da máquina de teste (precisa de `pip install pycaw`).

O loopback comum da VB-Cable vem mudo para qualquer programa (conferido com a biblioteca soundcard);
o gravador usa o loopback por processo, que funciona.
"""
import sys, winsound
from pycaw.pycaw import AudioUtilities, IAudioMeterInformation
from comtypes import CLSCTX_ALL
from ctypes import POINTER, cast

for d in AudioUtilities.GetAllDevices():
    print("  ", d.state, d.FriendlyName)
d = AudioUtilities.GetSpeakers()
v = d.EndpointVolume
print("padrão:", d.FriendlyName, "volume:", v.GetMasterVolumeLevelScalar(), "mudo:", v.GetMute())
v.SetMute(0, None)
v.SetMasterVolumeLevelScalar(1.0, None)
m = cast(d._dev.Activate(IAudioMeterInformation._iid_, CLSCTX_ALL, None), POINTER(IAudioMeterInformation))
winsound.PlaySound(r"C:\Windows\Media\ding.wav", winsound.SND_ASYNC)
import time
print("pico no medidor:", max((time.sleep(0.02), m.GetPeakValue())[1] for _ in range(40)))

