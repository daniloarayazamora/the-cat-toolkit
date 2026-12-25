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
- Modo robo (16-dic; la alarma la hace la app, ver Robo.kt): si lo toman con la vigilancia armada, aviso silencioso; si
  se lo llevan, alarma: este script te avisa ("casa_robo"), sube las ubicaciones (The Cat Casa/robo_ubicaciones.csv,
  cada minuto) y a lo más 2 fotos por minuto (frente y atrás; las demás quedan para cuando vuelva al Wi-Fi: con un chip
  prepago no se puede subir una foto cada 6 s).
- Órdenes desde fuera de la casa: el Toolkit deja en su carpeta de Drive un archivo vacío cuyo NOMBRE es la orden
  firmada ("casa-orden-<orden>.<ms>-<firma>.txt"; robo1, robo0 o claveNNNNNN). Se revisa cada minuto (cada 20 s en modo
  robo), se aplica la más nueva y los archivos se van a la papelera.
"""
import base64, hashlib, hmac, json, os, re, socket, subprocess, sys, time, urllib.request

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

def subir(nombre, datos, tipo):
    from drive_analisis import _post
    return _post({"archivo": {"nombre": nombre, "carpeta": "The Cat Casa", "tipo": tipo, "base64": base64.b64encode(datos).decode()}}, timeout=120)

def hora_de(f):
    m = re.search(r"_(\d{8})_(\d{2})(\d{2})", f)
    return f"{m.group(2)}:{m.group(3)}" if m else "?"

def revisar_ordenes(e, log):
    """Órdenes firmadas del Toolkit en su carpeta de Drive (por el nombre del archivo)."""
    from drive_analisis import _post
    if not e.get("carpeta_toolkit"): e["carpeta_toolkit"] = _post({"raiz": True})["planilla"]
    hechas = []
    mejor = None
    for a in _post({"listar": {"carpetaId": e["carpeta_toolkit"]}})["archivos"]:
        # video o enlace para la tele (Compartir → "Ver en la tele" del Toolkit): lo resuelve casa/tele_casa.py
        t = re.fullmatch(r"casa-tele-(\d+)-([0-9a-f]{24})\.json", a["nombre"])
        if t:
            hechas.append(a["id"])
            if not firma_ok("tele." + t.group(1), t.group(2)): log(f"tele: firma mala: {a['nombre']}"); continue
            if int(t.group(1)) <= e.get("tele_ts", 0): continue
            e["tele_ts"] = int(t.group(1))
            try:
                cuerpo = base64.b64decode(_post({"bajar": {"id": a["id"]}})["base64"])
                ts = str(int(time.time() * 1000))
                req = urllib.request.Request("http://127.0.0.1:8093/drive", data=cuerpo, method="POST", headers={
                    "X-Ts": ts, "X-Firma": hmac.new(CLAVE, f"tele.{ts}".encode(), hashlib.sha256).digest()[:12].hex()})
                log("tele: " + urllib.request.urlopen(req, timeout=15).read().decode()[:120])
            except Exception as x: log(f"tele: {x}")
            continue
        m = re.fullmatch(r"casa-orden-([a-z0-9]+\.\d+)-([0-9a-f]{24})\.txt", a["nombre"])
        if not m: continue
        hechas.append(a["id"])
        if not firma_ok(m.group(1), m.group(2)): log(f"orden con firma mala: {a['nombre']}"); continue
        orden, ts = m.group(1).split(".")
        if int(ts) <= e.get("orden_ts", 0) or abs(time.time() * 1000 - int(ts)) > 24 * 3600_000: continue
        if mejor is None or int(ts) > mejor[1]: mejor = (orden, int(ts))
    if mejor:
        orden, ts = mejor
        e["orden_ts"] = ts
        if orden == "fuera":
            # 17-dic: el Toolkit avisa que salió (dejó el wifi de la casa y está lejos); un latido posterior lo anula
            if ts / 1000 > e["visto"]: e["fuera"] = ts / 1000
            log(f"orden del Toolkit: fuera ({'vale' if e.get('fuera') == ts / 1000 else 'ya volvió'})")
            for i in hechas:
                try: _post({"papelera": {"id": i}})
                except Exception: pass
            return
        if orden in ("llamar", "colgar", "teleon", "teleoff"):   # 25-dic: prender/apagar la tele desde Domótica
            ts2 = str(int(time.time() * 1000))
            req = urllib.request.Request("http://127.0.0.1:8093/" + orden, data=b"", method="POST", headers={
                "X-Ts": ts2, "X-Firma": hmac.new(CLAVE, f"tele.{ts2}".encode(), hashlib.sha256).digest()[:12].hex()})
            try: r = urllib.request.urlopen(req, timeout=15).read().decode()
            except Exception as x: r = str(x)
            log(f"orden del Toolkit: {orden} → {r[:80]}")
            if orden.startswith("tele"):
                try: moto("casa", {"texto": "📺 " + json.loads(r).get("msg", r)})
                except Exception: pass
            for i in hechas:
                try: _post({"papelera": {"id": i}})
                except Exception: pass
            return
        if orden in ("robo1", "robo0"): r = cam.orden("robo " + orden[-1])
        elif orden.startswith("clave"): r = cam.orden("clave " + orden[5:])
        # 17-dic: quién puede llamar a la casa; "permitidos" + los últimos 8 dígitos de cada número, seguidos (sin log)
        elif orden.startswith("permitidos") and len(orden) > 10 and (len(orden) - 10) % 8 == 0 and orden[10:].isdigit():
            d = orden[10:]; r = cam.orden("llamadas " + ",".join(d[i:i + 8] for i in range(0, len(d), 8)))
        else: r = "desconocida"
        privada = orden.startswith(("clave", "permitidos"))
        log(f"orden del Toolkit: {orden if not privada else orden[:10].rstrip('0123456789') + ' (sin detalle)'} → {r[:80]}")
        texto = {"robo1": "alarma de robo activada", "robo0": "alarma de robo desactivada"}.get(orden) or (
            "pueden llamar a la casa " + str(len(orden[10:]) // 8) + " números" if orden.startswith("permitidos") else "clave de silbidos guardada")
        try: moto("casa", {"texto": "Orden recibida: " + texto})
        except Exception: pass
    for i in hechas:
        try: _post({"papelera": {"id": i}})
        except Exception: pass

# 18-dic (pedido del usuario): presencia por MAC. Teléfonos sin Mini Cat (o con la app dormida) cuentan como alguien en
# casa si su MAC está en la red. La lista {mac: nombre} vive solo en este teléfono (~/casa/presencia_mac.json, nunca al
# repo). Cada 2 min: un paquete UDP a cada IP de la red (obliga al kernel a preguntar por ARP: contesta aunque el teléfono
# ignore el ping) y se lee la tabla de vecinos por adb a sí mismo (Termux no puede leerla). REACHABLE/DELAY/PROBE = visto
# ahora; STALE no cuenta (puede ser de hace horas).
MACS = os.path.join(HOME, "casa/presencia_mac.json")
mac_visto = {}   # mac → última vez visto (epoch)

def barrer_macs():
    import threading, tele_casa
    def ciclo():
        while True:
            try:
                conocidas = {k.lower(): v for k, v in json.load(open(MACS)).items()} if os.path.exists(MACS) else {}
                if conocidas and tele_casa.adb_listo():
                    red = mi_ip().rsplit(".", 1)[0]
                    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                    for i in range(1, 255):
                        try: s.sendto(b"", (f"{red}.{i}", 9))
                        except Exception: pass
                    s.close(); time.sleep(4)
                    for l in tele_casa._adb("shell", "ip", "neigh", timeout=20).splitlines():
                        m = re.search(r"lladdr ([0-9a-f:]{17}) (REACHABLE|DELAY|PROBE)", l)
                        if m and m.group(1) in conocidas:
                            if time.time() - mac_visto.get(m.group(1), 0) > AUSENTE_S: log(f"en la red: {conocidas[m.group(1)]}")
                            mac_visto[m.group(1)] = time.time()
            except Exception as x: log(f"presencia por MAC: {x}")
            time.sleep(120)
    threading.Thread(target=ciclo, daemon=True).start()

def main():
    barrer_macs()
    try: e = json.load(open(ESTADO))
    except Exception: e = {}
    # "apagado" hasta que el Toolkit mande su primer latido (trae el modo elegido); al partir se asume que estás en casa
    e.setdefault("modo", "apagado"); e.setdefault("subidas", []); e["visto"] = max(e.get("visto", 0), time.time())
    def guardar(): json.dump(e, open(ESTADO, "w"))
    udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); udp.bind(("0.0.0.0", PUERTO)); udp.settimeout(10)
    ultimo_ping = ultimo_informe = ultimo_preparar = ultimo_reabrir = ultimo_orden = ultimo_ubic = ultimo_robo_aviso = 0; informado = None
    robo_subidas = {}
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
            # 17-dic: teléfonos con Mini Cat (la familia) avisan que están en el wifi de la casa
            elif m and m.get("t") == "presente" and abs(time.time() * 1000 - m.get("ts", 0)) < 15 * 60_000:
                p = e.setdefault("presentes", {}).setdefault(ip, {})
                if not p.get("quien") and m.get("quien"): log(f"Mini Cat en casa: {m['quien']} ({ip})")
                p.update(visto=time.time(), quien=m.get("quien") or p.get("quien") or "")
                guardar()
        except socket.timeout: pass
        except Exception as x: log(f"latido malo: {x}")
        ahora = time.time()
        # 2) ping al Moto si hace rato no hay latido (por si el Toolkit está dormido)
        if ahora - e["visto"] > 5 * 60 and e.get("moto_ip") and ahora - ultimo_ping > 60:
            ultimo_ping = ahora
            if subprocess.run(["ping", "-c", "1", "-W", "2", e["moto_ip"]], capture_output=True).returncode == 0:
                e["visto"] = ahora; guardar()
        # 17-dic (el usuario: "la vigilancia era cuando no estoy"): fuera solo si el Toolkit lo avisó y no hubo latido
        # después. Antes bastaban 15 min sin latido, y el Moto dormido (de noche, en la mañana) armaba la cámara en casa
        # 17-dic (pedido del usuario): enchufar el auto en la casa cuenta como llegar (casa/enchufes_casa.py anota la hora)
        try: llego = json.load(open(os.path.join(HOME, "casa/estado.json"))).get("auto_llego", 0)
        except Exception: llego = 0
        if llego > e["visto"]: e["visto"] = llego; log("el auto se enchufó: estás en casa"); guardar()
        en_casa = not (e.get("fuera", 0) > e["visto"])
        # Alguien con Mini Cat en casa: latido hace < 15 min, o (dormido) responde al ping; se olvida tras 12 h sin verlo
        for ip, p in list(e.get("presentes", {}).items()):
            if ahora - p["visto"] > 12 * 3600: del e["presentes"][ip]; continue
            if ahora - p["visto"] > 10 * 60 and ahora - p.get("ping", 0) > 60:
                p["ping"] = ahora
                if subprocess.run(["ping", "-c", "2", "-W", "3", ip], capture_output=True).returncode == 0: p["visto"] = ahora
        otros = [p.get("quien") or ip for ip, p in e.get("presentes", {}).items() if ahora - p["visto"] < AUSENTE_S]
        try: nombres = {k.lower(): v for k, v in json.load(open(MACS)).items()} if mac_visto else {}
        except Exception: nombres = {}
        otros += [nombres.get(m, m) for m, t in mac_visto.items() if ahora - t < AUSENTE_S]
        if otros: en_casa = True
        armar = e["modo"] == "siempre" or (e["modo"] == "auto" and not en_casa)
        # 19-dic (pedido del usuario: "pausa hasta que yo vuelva"): con ~/casa/pausa_hasta_volver no se arma; se borra sola
        # cuando el dueño vuelve (latido o ping del Moto, o el auto enchufado, después de crear el archivo)
        pausa = os.path.join(HOME, "casa/pausa_hasta_volver")
        if os.path.exists(pausa):
            if e["visto"] > os.path.getmtime(pausa) + 120:
                os.remove(pausa); log("volviste: se termina la pausa de la vigilancia")
            else: armar = False
        # durante una videollamada la cámara es de Jitsi (casa/tele_casa.py deja ~/casa/llamada; a lo más 3 h)
        llam = os.path.join(HOME, "casa/llamada")
        if os.path.exists(llam) and ahora - os.path.getmtime(llam) < 3 * 3600: armar = False
        # 3) la cámara: que esté viva y en el estado correcto
        try:
            st = json.loads(cam.orden("estado"))
            for ev in json.loads(cam.orden("eventos")): log("app: " + ev)
            if not st.get("robo") and st["armado"] != armar: st = json.loads(cam.orden("armar " + ("1" if armar else "0"))); log(f"cámara {'armada' if armar else 'en espera'}")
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
        robo = bool(st and st.get("robo"))
        # PIN de emergencia: la app lo pone al entrar en modo robo (el teléfono no tiene clave); se lo mando al Moto, sin log
        pin = st.get("pin") if st else None
        if pin and e.get("pin_avisado") != pin:
            try: moto("casa_robo", {"texto": f"🔒 Bloqueé el teléfono de la casa. Clave: {pin} (se quita al desactivar la alarma de robo)."}); e["pin_avisado"] = pin; guardar(); log("PIN de emergencia avisado al Moto")
            except Exception as x: log(f"no pude avisar el PIN: {x}")
        elif not pin and e.get("pin_avisado"): e.pop("pin_avisado"); guardar()
        # 3b) modo robo: avisos, ubicaciones
        try:
            if st and st.get("tomado", 0) > e.get("tomado_avisado", 0) and not robo:
                e["tomado_avisado"] = st["tomado"]; guardar(); log("tomaron el teléfono")
                moto("casa", {"texto": "Tomaron el teléfono de la casa (estás fuera). Si se lo llevan, suena la alarma."})
            if robo:
                if not e.get("robo"):
                    e["robo"] = ahora; guardar(); log("ALARMA DE ROBO")
                    moto("casa_robo", {"texto": "🚨 Se están llevando el teléfono de la casa. Alarma sonando; ubicación y fotos a Drive (The Cat Casa)."})
                nuevos = json.loads(cam.orden("ubic"))
                if nuevos:
                    with open(os.path.join(HOME, "casa/robo_ubicaciones.csv"), "a") as fu:
                        for t, la, lo, pr, fu_ in nuevos: fu.write(f"{time.strftime('%Y-%m-%d %H:%M:%S', time.localtime(t / 1000))},{la},{lo},{pr},{fu_}\n")
                    e["ultima_ubic"] = nuevos[-1]; guardar()
                if ahora - ultimo_ubic > 60 and os.path.exists(os.path.join(HOME, "casa/robo_ubicaciones.csv")):
                    ultimo_ubic = ahora
                    try:
                        datos = b"hora,lat,lon,precision_m,fuente\n" + open(os.path.join(HOME, "casa/robo_ubicaciones.csv"), "rb").read()
                        e["ubic_url"] = subir("robo_ubicaciones.csv", datos, "text/csv").get("url"); guardar()
                    except Exception as x: log(f"no pude subir ubicaciones ({x})")
                if ahora - ultimo_robo_aviso > 300 and e.get("ultima_ubic"):
                    ultimo_robo_aviso = ahora
                    _, la, lo, pr, _f = e["ultima_ubic"]
                    moto("casa_robo", {"texto": f"🚨 Teléfono de la casa: https://maps.google.com/?q={la},{lo} (±{pr} m)" + (f"\nFoto: {e['foto_robo']}" if e.get("foto_robo") else "")})
            elif e.get("robo"):
                e["robo"] = 0; guardar(); log("alarma de robo desactivada")
                moto("casa", {"texto": f"Alarma de robo desactivada ({(st or {}).get('desactivado_por') or 'sin dato'})."})
        except Exception as x: log(f"robo: {x}")
        # 3c) órdenes del Toolkit (Drive)
        if ahora - ultimo_orden > (20 if robo else 30):
            ultimo_orden = ahora
            try: revisar_ordenes(e, log); guardar()
            except Exception as x: log(f"órdenes: {x}")
        # 4) fotos nuevas → Drive; aviso al Moto (si estamos vigilando)
        try: nuevas = sorted(f for f in os.listdir(FOTOS) if f.endswith(".jpg") and f not in e["subidas"])
        except FileNotFoundError: nuevas = []
        except PermissionError:
            # Termux perdió el permiso de archivos (pasó tras un reinicio): que la app, dueña del dispositivo, se lo devuelva
            nuevas = []
            if ahora - ultimo_preparar > 60: ultimo_preparar = ahora; log("sin permiso para leer las fotos: se lo pido a la app"); cam.orden("preparar")
        # cada 10 min: la app vuelve a fijar sus políticas (depuración inalámbrica prendida, permiso de Termux)
        if ahora - ultimo_preparar > 600:
            ultimo_preparar = ahora
            try: cam.orden("preparar")
            except Exception as x: log(f"preparar: {x}")
        if robo:
            # con datos móviles: a lo más una de cada cámara por minuto (la más nueva); el resto, después
            elegidas = []
            for pre in ("robo_frente", "robo_atras"):
                c = [f for f in nuevas if f.startswith(pre)]
                if c and ahora - robo_subidas.get(pre, 0) > 60: elegidas.append(c[-1]); robo_subidas[pre] = ahora
            nuevas = elegidas
        for f in nuevas[:6]:
            try:
                from drive_analisis import _post
                r = subir(f, open(os.path.join(FOTOS, f), "rb").read(), "image/jpeg")
                e["subidas"] = (e["subidas"] + [f])[-2000:]; e["carpeta_url"] = r.get("carpeta"); guardar()
                hora = hora_de(f)
                if f.startswith("robo_"): e["foto_robo"] = r["url"]; guardar()
                reciente = ahora - os.path.getmtime(os.path.join(FOTOS, f)) < 120
                if armar and not robo and f.startswith("casa_") and reciente and ahora - e.get("avisado", 0) > AVISO_S:
                    moto("casa_mov", {"texto": f"Movimiento en la casa a las {hora}.\nFoto: {r['url']}", "url": r["url"], "hora_txt": hora})
                    e["avisado"] = ahora; guardar(); log(f"aviso de movimiento {hora}")
                elif not f.startswith("vacia_"):   # 18-dic: movimiento sin persona (casacam/Persona.kt): solo a Drive
                    moto("casa_foto", {"url": r["url"], "hora_txt": hora, "nombre": f})   # para la lista del Toolkit, sin notificación
            except Exception as x: log(f"no pude subir {f} ({x})"); break
        # 5) informe al Toolkit cuando algo cambia (o cada 6 h)
        bat = (st or {}).get("bateria", -1); enchufado = (st or {}).get("enchufado", True)
        # la batería informa cuando cambia de tramo de 10 % o se enchufa/desenchufa
        resumen = (armar, en_casa, e["modo"], bool(st) and not st.get("error"), bat // 10 if bat >= 0 else -1, enchufado)
        if resumen != informado or ahora - ultimo_informe > 6 * 3600:
            try:
                moto("casa_estado", {"armado": armar, "en_casa": en_casa, "modo": e["modo"], "camara_ok": bool(st) and not st.get("error"),
                                     "ip": mi_ip(), "carpeta": e.get("carpeta_url") or "", "ultimo_mov": (st or {}).get("ultimo_mov", 0),
                                     "bateria": bat, "enchufado": enchufado})
                informado, ultimo_informe = resumen, ahora
            except Exception as x: log(f"no pude informar ({x})")

if __name__ == "__main__": main()
