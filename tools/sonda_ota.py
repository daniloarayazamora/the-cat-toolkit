#!/usr/bin/env python3
"""Actualiza la sonda CAN (XIAO) por Wi-Fi, sin USB (26-dic).
Antes: en el Toolkit ☰ → Órdenes a la sonda → "Abrir actualización" (prende el wifi JAC-CAN de la sonda 10 min).
Este script compila xiao_can/SondaCan, conecta el PC al wifi JAC-CAN, sube el .bin a http://192.168.4.1/ota y
vuelve a la red de antes."""
import os, subprocess, sys, time, glob, urllib.request, uuid
RAIZ = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SK = os.path.join(RAIZ, "xiao_can", "SondaCan"); OUT = "/tmp/sonda_ota_build"
sh = lambda *a, **k: subprocess.run(a, check=True, text=True, capture_output=True, **k).stdout
print("Compilando…")
sh(os.path.expanduser("~/.local/bin/arduino-cli"), "compile", "-b", "esp32:esp32:XIAO_ESP32S3:PSRAM=opi", "--output-dir", OUT, SK)
binf = [f for f in glob.glob(OUT + "/*.ino.bin")][0]
datos = open(binf, "rb").read(); print(f"Firmware: {len(datos)//1024} kB")
antes = sh("nmcli", "-t", "-f", "NAME,TYPE", "connection", "show", "--active").split("\n")
antes = next((l.split(":")[0] for l in antes if ":802-11-wireless" in l), None)
print("Conectando al wifi JAC-CAN…")
for i in range(6):
    if subprocess.run(["nmcli", "dev", "wifi", "connect", "JAC-CAN"], capture_output=True).returncode == 0: break
    subprocess.run(["nmcli", "dev", "wifi", "rescan"], capture_output=True); time.sleep(5)
else: sys.exit("No veo el wifi JAC-CAN: ¿abriste la actualización en el Toolkit (dura 10 min)?")
try:
    time.sleep(2); b = uuid.uuid4().hex
    cuerpo = (f"--{b}\r\nContent-Disposition: form-data; name=\"f\"; filename=\"sonda.bin\"\r\n"
              "Content-Type: application/octet-stream\r\n\r\n").encode() + datos + f"\r\n--{b}--\r\n".encode()
    r = urllib.request.Request("http://192.168.4.1/ota", cuerpo, {"Content-Type": f"multipart/form-data; boundary={b}"})
    print("Subiendo…"); print("Sonda:", urllib.request.urlopen(r, timeout=120).read().decode())
finally:
    if antes: subprocess.run(["nmcli", "connection", "up", antes], capture_output=True); print(f"De vuelta en {antes}")
