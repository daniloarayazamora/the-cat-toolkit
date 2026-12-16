#!/usr/bin/env python3
"""
The Cat Casa (16-dic, pedido del usuario): su Android 11 no limita la carga, así que el teléfono de la casa avisa al
Moto (Firebase, tema de avisos del Toolkit: llega aunque estés fuera) para desconectarlo al 80 % y conectarlo al 40 %.
Si no se hace, repite cada 2 h; de 23 a 8 h no avisa (lo deja para la mañana). Lo llama cron cada 10 min.
"""
import json, os, subprocess, sys, time

HOME = os.path.expanduser("~")
sys.path.insert(0, os.path.join(HOME, "autoinfo/tools"))
ESTADO = os.path.join(HOME, "casa/bateria.json")
LOG = os.path.join(HOME, "casa/bateria.log")
ALTO, BAJO, REPITE_S = 80, 40, 2 * 3600

def log(m):
    with open(LOG, "a") as f: f.write(time.strftime("%Y-%m-%d %H:%M:%S ") + m + "\n")

def avisar_moto(texto):
    import orden_sidekick as o
    o.send("avisos", *o.pack("casa", {"texto": texto}))

def main():
    b = json.loads(subprocess.run(["termux-battery-status"], capture_output=True, text=True, timeout=30).stdout)
    pct, enchufado = int(b["percentage"]), b.get("plugged", "UNPLUGGED") != "UNPLUGGED"
    try: e = json.load(open(ESTADO))
    except Exception: e = {}
    que = ("desconectar", f"Batería al {pct} %: desconecta el cargador del teléfono de la casa (lo cuido entre 40 y 80 %).") if enchufado and pct >= ALTO \
        else ("conectar", f"Batería al {pct} %: conecta el cargador del teléfono de la casa.") if not enchufado and pct <= BAJO else None
    if que is None:
        if e.get("pendiente"): log(f"listo: {pct} %, {'enchufado' if enchufado else 'sin cargador'}")
        e = {}
    else:
        ahora, hora = time.time(), time.localtime().tm_hour
        nuevo = e.get("pendiente") != que[0]
        if (nuevo or ahora - e.get("avisado", 0) >= REPITE_S) and 8 <= hora < 23:
            try:
                avisar_moto(que[1]); e.update(pendiente=que[0], avisado=ahora); log(f"aviso: {que[1]}")
            except Exception as x: log(f"no pude avisar ({x})")
        elif nuevo: e.update(pendiente=que[0], avisado=0)
    json.dump(e, open(ESTADO, "w"))

if __name__ == "__main__": main()
