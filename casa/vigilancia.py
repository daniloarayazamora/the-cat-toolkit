#!/usr/bin/env python3
"""
The Cat Casa: vigilancia de la casa (16-dic, pedido del usuario). Corre siempre en el teléfono de la casa (servicio.sh).

- Presencia: el Toolkit del Moto manda un latido firmado (UDP, puerto 8090, mismo formato y clave que los avisos de
  Firebase) cada ~2 min mientras está en la red de la casa; si no llega, se prueba un ping al Moto. Sin ninguno de los
  dos por 15 min = no estás en casa.
- Modo (lo elige el Toolkit, viaja en el latido): "auto" vigila cuando no estás; "siempre"; "apagado".
- La cámara es la app cl.faith.thecat.casacam (socket local 8091, casa/cam.py): ella detecta movimiento y guarda fotos
  en Imágenes/TheCatCasa. Este script las sube a Drive (Mi unidad/The Cat Casa) y avisa al Moto con el enlace a la foto
  (un aviso cada 3 min como máximo; las demás fotos igual se suben).
- Cada cambio de estado se informa al Toolkit ("casa_estado", sin notificación) para su sección Casa.
"""
import base64, hashlib, hmac, json, os, socket, subprocess, sys, time

HOME = os.path.expanduser("~")
sys.path.insert(0, os.path.join(HOME, "autoinfo/tools")); sys.path.insert(0, os.path.join(HOME, "casa"))
import cam
FOTOS = "/storage/emulated/0/Pictures/TheCatCasa"
ESTADO = os.path.join(HOME, "casa/vigilancia.json")
LOG = os.path.join(HOME, "casa/vigilancia.log")
AUSENTE_S, AVISO_S, PUERTO = 15 * 60, 3 * 60, 8090

def log(m):
    with open(LOG, "a") as f: f.write(time.strftime("%Y-%m-%d %H:%M:%S ") + m + "\n")

def props():
    p = {}
    for l in open(os.path.join(HOME, "autoinfo/local.properties")):
        if "=" in l: k, v = l.split("=", 1); p[k.strip()] = v.strip()
    return p
CLAVE = base64.b64decode(props()["minicat.shareKey"])

def firma_ok(m, s):
    return hmac.compare_digest(hmac.new(CLAVE, m.encode(), hashlib.sha256).digest()[:12].hex(), s)

def moto(tipo, campos):
    import orden_sidekick as o
    o.send("avisos", *o.pack(tipo, campos))

def mi_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try: s.connect(("8.8.8.8", 80)); return s.getsockname()[0]
    except Exception: return None
    finally: s.close()

def main():
    try: e = json.load(open(ESTADO))
    except Exception: e = {}
    # "apagado" hasta que el Toolkit mande su primer latido (trae el modo elegido); al partir se asume que estás en casa
    e.setdefault("modo", "apagado"); e.setdefault("subidas", []); e["visto"] = max(e.get("visto", 0), time.time())
    def guardar(): json.dump(e, open(ESTADO, "w"))
    udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); udp.bind(("0.0.0.0", PUERTO)); udp.settimeout(10)
    ultimo_ping = ultimo_informe = ultimo_reabrir = 0; informado = None
    log("inicio")
    while True:
        # 1) latidos del Toolkit
        try:
            datos, (ip, _) = udp.recvfrom(4096)
            j = json.loads(datos)
            m = json.loads(j["m"]) if firma_ok(j["m"], j["s"]) else None
            if m and m.get("t") == "latido" and abs(time.time() * 1000 - m.get("ts", 0)) < 15 * 60_000:
                e["visto"] = time.time(); e["moto_ip"] = ip
                if m.get("modo") in ("auto", "siempre", "apagado") and m["modo"] != e["modo"]:
                    log(f"modo {e['modo']} → {m['modo']}"); e["modo"] = m["modo"]
                guardar()
        except socket.timeout: pass
        except Exception as x: log(f"latido malo: {x}")
        ahora = time.time()
        # 2) ping al Moto si hace rato no hay latido (por si el Toolkit está dormido)
        if ahora - e["visto"] > 5 * 60 and e.get("moto_ip") and ahora - ultimo_ping > 60:
            ultimo_ping = ahora
            if subprocess.run(["ping", "-c", "1", "-W", "2", e["moto_ip"]], capture_output=True).returncode == 0:
                e["visto"] = ahora; guardar()
        en_casa = ahora - e["visto"] < AUSENTE_S
        armar = e["modo"] == "siempre" or (e["modo"] == "auto" and not en_casa)
        # 3) la cámara: que esté viva y en el estado correcto
        try:
            st = json.loads(cam.orden("estado"))
            if st["armado"] != armar: st = json.loads(cam.orden("armar " + ("1" if armar else "0"))); log(f"cámara {'armada' if armar else 'en espera'}")
            # 16-dic: Android le quitó la cámara (servicio reiniciado desde atrás: "error de cámara 3"); abrir la app al
            # frente se la devuelve. A lo más cada 10 min
            if st.get("error") and ahora - ultimo_reabrir > 600:
                ultimo_reabrir = ahora; log(f"cámara con error ({st['error']}): la reabro")
                subprocess.run(["am", "start", "-n", "cl.faith.thecat.casacam/.MainActivity"], capture_output=True); time.sleep(5)
                st = json.loads(cam.orden("estado"))
        except Exception as x:
            st = None
            log(f"la cámara no responde ({x}): la abro")
            subprocess.run(["am", "start", "-n", "cl.faith.thecat.casacam/.MainActivity"], capture_output=True); time.sleep(5)
        # 4) fotos nuevas → Drive; aviso al Moto (si estamos vigilando)
        try: nuevas = sorted(f for f in os.listdir(FOTOS) if f.endswith(".jpg") and f not in e["subidas"])
        except FileNotFoundError: nuevas = []
        for f in nuevas[:6]:
            try:
                from drive_analisis import _post
                r = _post({"archivo": {"nombre": f, "carpeta": "The Cat Casa", "tipo": "image/jpeg",
                                       "base64": base64.b64encode(open(os.path.join(FOTOS, f), "rb").read()).decode()}}, timeout=120)
                e["subidas"] = (e["subidas"] + [f])[-2000:]; e["carpeta_url"] = r.get("carpeta"); guardar()
                hora = f"{f[14:16]}:{f[16:18]}"
                reciente = ahora - os.path.getmtime(os.path.join(FOTOS, f)) < 120
                if armar and reciente and ahora - e.get("avisado", 0) > AVISO_S:
                    moto("casa_mov", {"texto": f"Movimiento en la casa a las {hora}.\nFoto: {r['url']}", "url": r["url"], "hora_txt": hora})
                    e["avisado"] = ahora; guardar(); log(f"aviso de movimiento {hora}")
                else:
                    moto("casa_foto", {"url": r["url"], "hora_txt": hora, "nombre": f})   # para la lista del Toolkit, sin notificación
            except Exception as x: log(f"no pude subir {f} ({x})"); break
        # 5) informe al Toolkit cuando algo cambia (o cada 6 h)
        resumen = (armar, en_casa, e["modo"], bool(st) and not st.get("error"))
        if resumen != informado or ahora - ultimo_informe > 6 * 3600:
            try:
                moto("casa_estado", {"armado": armar, "en_casa": en_casa, "modo": e["modo"], "camara_ok": bool(st) and not st.get("error"),
                                     "ip": mi_ip(), "carpeta": e.get("carpeta_url") or "", "ultimo_mov": (st or {}).get("ultimo_mov", 0)})
                informado, ultimo_informe = resumen, ahora
            except Exception as x: log(f"no pude informar ({x})")

if __name__ == "__main__": main()
