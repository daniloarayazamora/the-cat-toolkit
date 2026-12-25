#!/usr/bin/env python3
"""
El teléfono de la casa reemplaza al PC cuando está apagado (25-dic, pedido del usuario). Este script, en el PC, lo deja
listo y recoge lo que hizo (rsync por ssh, Host thecat-casa):

  casa_respaldo.py traer    lo que la casa bajó o escribió mientras el PC estaba apagado (viajes, notas, resúmenes,
                            estado del copiloto) → ~/thecat-analisis (solo lo más nuevo; nunca borra)
  casa_respaldo.py llevar   el código del copiloto y la escucha, sus configuraciones, los datos sin fotos y la IP del PC
                            → teléfono de la casa (~/autoinfo, ~/.config/thecat, ~/thecat-analisis, ~/casa/pc.json)

Lo llama copiloto.service antes (traer) y después (llevar) de cada pasada. En la casa, casa/pc_respaldo.py mira si el
PC contesta y, si lleva 10 min sin contestar, corre el copiloto y la escucha allá.
"""
import json, os, socket, subprocess, sys, tempfile

H = os.path.expanduser("~")
R = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
A = os.path.join(H, "thecat-analisis")
CONF = ["telefonos.json", "escucha.json", "escucha.crt", "escucha.key", "webapp.json", "tele.json", "mantenciones.json", "costos.json",
        "rut", "cartolas_reglas.json", "cartolas_manuales.json"]   # cartolas de los bancos (25-dic, pedido del usuario)
# Datos que el copiloto necesita (historial, notas, resúmenes, cachés); sin fotos ni carpetas de trabajo pesadas
FUERA = ["*.jpg", "*.png", "*.mp4", "*.log", "*.out", ".copiloto.lock", "*.parte", "ocr_dataset/", "sidekick_otros/", "calibracion/",
         "videos/", "cal_test/", "_zip_tmp/", "_fotos_*/", "respaldo_borrados_*/", "tele/", "pc.json"]
SSH = ["ssh", "-o", "ConnectTimeout=15", "-o", "BatchMode=yes"]


def rsync(*a):
    r = subprocess.run(["rsync", "-a", "--update", "--timeout=120", "-e", " ".join(SSH), *a], capture_output=True, text=True, timeout=1800)
    if r.returncode not in (0, 24): raise RuntimeError(r.stderr.strip()[-300:])
    return r


def casa(cmd):
    return subprocess.run(SSH + ["thecat-casa", cmd], capture_output=True, text=True, timeout=60)


def traer():
    ex = sum((["--exclude", f] for f in FUERA), [])
    r = rsync("--itemize-changes", *ex, "thecat-casa:thecat-analisis/", A + "/")
    n = sum(1 for l in r.stdout.splitlines() if l.startswith(">f"))
    if n: print(f"desde la casa: {n} archivo(s)")


def ip_local():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.connect(("192.0.2.1", 9)); ip = s.getsockname()[0]; s.close()
    return ip


def llevar():
    casa("mkdir -p ~/autoinfo/tools ~/autoinfo/viajes/src/main/assets/tele ~/.config/thecat ~/thecat-analisis ~/casa")
    rsync("--include=*.py", "--exclude=*", os.path.join(R, "tools") + "/", "thecat-casa:autoinfo/tools/")
    rsync(os.path.join(R, "viajes/src/main/assets/tele/index.html"), "thecat-casa:autoinfo/viajes/src/main/assets/tele/")
    cs = [os.path.join(H, ".config/thecat", f) for f in CONF if os.path.exists(os.path.join(H, ".config/thecat", f))]
    rsync("--chmod=F600", *cs, "thecat-casa:.config/thecat/")
    ex = sum((["--exclude", f] for f in FUERA), [])
    rsync(*ex, A + "/", "thecat-casa:thecat-analisis/")
    with tempfile.NamedTemporaryFile("w", suffix=".json", delete=False) as f:
        json.dump({"ip": ip_local(), "puerto": 8344}, f)
    rsync("--chmod=F600", f.name, "thecat-casa:casa/pc.json"); os.unlink(f.name)


if __name__ == "__main__":
    que = sys.argv[1] if len(sys.argv) > 1 else ""
    try:
        if que == "traer": traer()
        elif que == "llevar": llevar()
        else: sys.exit(__doc__)
    except Exception as e:
        print(f"casa_respaldo {que}: {e}")      # sin la casa a mano no se corta la pasada del copiloto
