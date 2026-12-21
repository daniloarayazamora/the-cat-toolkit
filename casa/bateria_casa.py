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

def avisar_moto(texto, titulo=None, **extra):
    import orden_sidekick as o
    o.send("avisos", *o.pack("casa", {"texto": texto, **({"titulo": titulo} if titulo else {}), **extra}))

# 20-dic (pedido del usuario): los avisos de la pila llevan una etiqueta: el nuevo reemplaza al anterior y, cuando ya se
# cumplió (enchufado o desenchufado), se anulan solos en el Moto
ETIQUETA = "bateria_casa"

def main():
    b = json.loads(subprocess.run(["termux-battery-status"], capture_output=True, text=True, timeout=30).stdout)
    pct, enchufado = int(b["percentage"]), b.get("plugged", "UNPLUGGED") != "UNPLUGGED"
    try: e = json.load(open(ESTADO))
    except Exception: e = {}
    # 17-dic (pedido del usuario: el aviso no convencía): lo primero que se lee, en negrita, es "Conéctame"/"Desconéctame"
    que = ("desconectar", f"Estoy al {pct} %: desenchufa el cargador del teléfono de la casa (lo cuido entre 40 y 80 %).", "🔌 Desconéctame") if enchufado and pct >= ALTO \
        else ("conectar", f"Estoy al {pct} %: enchufa el cargador del teléfono de la casa.", "🔋 Conéctame") if not enchufado and pct <= BAJO else None
    if que is None:
        if e.get("pendiente"):
            log(f"listo: {pct} %, {'enchufado' if enchufado else 'sin cargador'}")
            try: avisar_moto("", anular=ETIQUETA)
            except Exception as x: log(f"no pude anular el aviso ({x})")
        e = {}
    else:
        ahora, hora = time.time(), time.localtime().tm_hour
        nuevo = e.get("pendiente") != que[0]
        if (nuevo or ahora - e.get("avisado", 0) >= REPITE_S) and 8 <= hora < 23:
            try:
                avisar_moto(que[1], que[2], etiqueta=ETIQUETA); e.update(pendiente=que[0], avisado=ahora); log(f"aviso: {que[1]}")
            except Exception as x: log(f"no pude avisar ({x})")
        elif nuevo: e.update(pendiente=que[0], avisado=0)
    json.dump(e, open(ESTADO, "w"))

if __name__ == "__main__": main()
