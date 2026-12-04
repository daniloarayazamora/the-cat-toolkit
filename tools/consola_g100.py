#!/usr/bin/env python3
"""
Consola remota del Sidekick (G100), sin adb ni Bugjaeger (4-dic, pedido del usuario).

El comando va firmado por Firebase por dos caminos a la vez: directo al Sidekick (si tiene internet) y al Moto, que
se lo pasa por Bluetooth (en el auto, sin internet en el G100). El Sidekick lo corre como la app (sus archivos en $F
y $X; logcat de la app; a lo más 60 s) y deja la salida en Drive (o se la da al Moto para que la suba). Este script
espera la respuesta en el web app y la muestra. Si llegan los dos caminos, el Sidekick la corre una sola vez.

Uso: tools/consola_g100.py '<comando>' [segundos de espera, 120 por omisión]
  ej.: tools/consola_g100.py 'tail -20 $F/registro.txt'
       tools/consola_g100.py 'ls $X/viajes | tail -5'
"""
import json, secrets, sys, time, urllib.parse, urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import orden_sidekick as fcm   # noqa: E402  (firma y envío por Firebase)

if len(sys.argv) < 2: sys.exit(__doc__)
cmd = sys.argv[1]
wait = int(sys.argv[2]) if len(sys.argv) > 2 else 120
rid = secrets.token_hex(6)

m, s = fcm.pack("consola", {"arg": cmd, "id": rid})
fcm.send("ordenes", m, s)                                      # directo al Sidekick
m2, s2 = fcm.pack("reenviar", {"m": m, "s": s})
fcm.send("avisos", m2, s2)                                     # al Moto, que lo pasa por Bluetooth
print(f"enviado [{rid}]: {cmd}", file=sys.stderr)

wa = json.loads((Path.home() / ".config/thecat/webapp.json").read_text())
url = wa["url"] + "?" + urllib.parse.urlencode({"clave": wa["clave"], "accion": "consola", "id": rid})
t0 = time.time()
while time.time() - t0 < wait:
    time.sleep(4)
    try: r = json.load(urllib.request.urlopen(url, timeout=30))
    except Exception as e: print(f"(web app: {e})", file=sys.stderr); continue
    if "texto" in r: print(r["texto"], end=""); sys.exit(0)
sys.exit(f"sin respuesta en {wait} s (¿Sidekick sin internet y sin Bluetooth con el Moto?)")
