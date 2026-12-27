#!/usr/bin/env python3
"""
The Cat Casa (15-dic): el teléfono que queda enchufado en la casa (Moto G8 Power, Termux) aplica la misma regla de
enchufes del Toolkit (Enchufes.kt), sin depender de que el Moto esté en el Wi-Fi:

- La secadora o la cocina en uso (≥ 5 W) y el cargador cargando → se apaga el cargador (DP 18) y se anota la pausa.
- Si el cargador pasó de prendido a apagado con un enchufe en uso (la automatización de Tuya), también cuenta como pausa.
- Con todos libres 3 min seguidos → se vuelve a prender el cargador, solo si la pausa la anotamos nosotros.
- La secadora tiene prioridad y NUNCA se apaga (18-dic, pedido del usuario). Si está andando (≥ 60 W) y enchufan la
  cocina, se apaga la cocina y se avisa al Toolkit y a los Mini Cat de la casa; con la secadora en pausa se avisa que
  prendan la cocina a mano (nunca se prende sola: la sanguchera no tiene interruptor).

Todo por la red local (Tuya 3.5); las llaves e IPs se sacan de la nube de Tuya una vez al día (~/.config/thecat/
tuya_nube.json y tools/tuya_nube.py, los mismos del PC) y se buscan por la red si cambian. Avisos con ~/bin/avisar (vibración + tono suave).
Si el Toolkit del Moto hace lo mismo a la vez no pelean: apagar o prender dos veces da lo mismo.
"""
import json, os, socket, subprocess, sys, time
import tinytuya

HOME = os.path.expanduser("~")
CONF = os.path.join(HOME, ".config/thecat/tuya_nube.json")
STATE = os.path.join(HOME, "casa/estado.json")
LOG = os.path.join(HOME, "casa/enchufes.log")
UMBRAL_W, LIBRE_S, CADA_S = 5.0, 180, 30
# Secadora andando ≥ 60 W (en 7 días nunca bajó de 80 W andando; en pausa o apagada marca ~0 W con el enchufe prendido)
SECADORA_W, COCINA_W = 60, 5
MINICAT_PUERTO = 8092              # Mini Cat escucha avisos firmados de la casa en la red local
CARGADOR, SECADORA, COCINA = "cargador", "secadora", "cocina"

def log(m):
    with open(LOG, "a") as f: f.write(time.strftime("%Y-%m-%d %H:%M:%S ") + m + "\n")

def avisar(t, x, i="enchufes"):
    subprocess.run([os.path.join(HOME, "bin/avisar"), t, x, i], timeout=20)

def avisar_todos(titulo, texto, etiqueta=None, anular=None):
    """Aviso en la casa, en el Toolkit (Firebase, tipo "casa") y en los Mini Cat que estén en el Wi-Fi (UDP firmado).
    27-dic: con etiqueta el nuevo reemplaza al anterior; anular=etiqueta lo borra (ya se cumplió)."""
    extra = {"etiqueta": etiqueta} if etiqueta else {"anular": anular} if anular else {}
    if not anular:
        try: avisar(titulo, texto)
        except Exception: pass
    try:
        sys.path.insert(0, os.path.join(HOME, "autoinfo/tools"))
        import orden_sidekick as o
        o.send("avisos", *o.pack("casa", {"texto": f"{titulo}\n{texto}" if not anular else "", **extra}))
    except Exception as x: log(f"aviso al Moto: {x}")
    try:
        import base64, hashlib, hmac, socket
        props = dict(l.strip().split("=", 1) for l in open(os.path.join(HOME, "autoinfo/local.properties")) if "=" in l and not l.startswith("#"))
        clave = base64.b64decode(props["minicat.shareKey"])
        m = json.dumps({"t": "aviso", "titulo": titulo, "texto": texto, **extra, "ts": int(time.time() * 1000)}, ensure_ascii=False)
        cuerpo = json.dumps({"m": m, "s": hmac.new(clave, m.encode(), hashlib.sha256).digest()[:12].hex()}).encode()
        try: ips = list(json.load(open(os.path.join(HOME, "casa/vigilancia.json"))).get("presentes", {}))
        except Exception: ips = []
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as u:
            for ip in ips: u.sendto(cuerpo, (ip, MINICAT_PUERTO))
        log(f"aviso a {len(ips)} Mini Cat: {titulo}")
    except Exception as x: log(f"aviso a Mini Cat: {x}")

def leer_estado():
    try: return json.load(open(STATE))
    except Exception: return {}

def guardar_estado(e):
    tmp = STATE + ".tmp"; json.dump(e, open(tmp, "w")); os.replace(tmp, STATE)

# ---- nube de Tuya (solo para descubrir llaves; firma HMAC igual que tools/tuya_nube.py) ----
def nube_dispositivos():
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    from tuya_nube import req, CFG   # copia de tools/tuya_nube.py
    def res(r):   # 25-dic: el error de Tuya con su mensaje (antes salía solo "'result'")
        if not r.get("success", "result" in r): raise RuntimeError(r.get("msg") or f"código {r.get('code')}")
        return r["result"]
    uid = res(req("GET", "/v1.0/devices/" + CFG["cargador"]))["uid"]
    return res(req("GET", f"/v1.0/users/{uid}/devices"))

def descubrir(e):
    devs = {}
    for d in nube_dispositivos():
        n = d["name"].lower()
        k = CARGADOR if d.get("category") == "qccdz" or "cargador" in n else SECADORA if "secadora" in n else COCINA if "cocina" in n else None
        if k: devs[k] = {"id": d["id"], "key": d["local_key"], "ip": e.get("devs", {}).get(k, {}).get("ip")}
    e["devs"], e["descubierto"] = devs, time.time()
    buscar_ips(e)

def buscar_ips(e):
    vistos = tinytuya.deviceScan(verbose=False, maxretry=8)
    for k, d in e.get("devs", {}).items():
        for ip, v in vistos.items():
            if v.get("gwId") == d["id"]: d["ip"], d["ver"] = ip, float(v.get("version", 3.5))
    e["escaneo"] = time.time()

def disp(d):
    x = tinytuya.OutletDevice(d["id"], d["ip"], d["key"], version=d.get("ver", 3.5)); x.set_socketTimeout(4); return x

def dps(d):
    if not d.get("ip"): return None
    s = disp(d).status()
    return s.get("dps") if isinstance(s, dict) and "dps" in s else None

def poner(d, dp, valor):
    r = disp(d).set_value(dp, valor)
    if isinstance(r, dict) and r.get("Error"): raise RuntimeError(r["Error"])

def ciclo(e):
    devs = e.get("devs", {})
    lect = {}
    for k in (CARGADOR, SECADORA, COCINA):
        if k not in devs: continue
        try: lect[k] = dps(devs[k])
        except Exception: lect[k] = None
    if any(v is None for v in lect.values()) and time.time() - e.get("escaneo", 0) > 600:
        buscar_ips(e)
    def en_uso(k):
        v = lect.get(k)
        return bool(v) and v.get("1", True) and v.get("19", 0) / 10 >= UMBRAL_W
    def w(k): return int((lect.get(k) or {}).get("19", 0) / 10)
    ahora = time.time()
    informar(e, lect, ahora)

    # Secadora y cocina (18-dic, pedido del usuario: "es prioridad la secadora"). La secadora NUNCA se apaga. Si está
    # andando y enchufan la cocina, se apaga la COCINA y se avisa al Toolkit (Firebase) y a los Mini Cat que estén en la
    # casa (red local); con la secadora terminada o en pausa (< 60 W) se avisa que la prendan A MANO (nunca se prende
    # sola: la sanguchera no tiene interruptor). El cargador se pausa aparte (abajo), como siempre.
    sec, coc = devs.get(SECADORA), devs.get(COCINA)
    if sec and e.get("secadora_apagada"):   # cortada por la regla vieja (antes se apagaba la secadora): se devuelve una vez
        try: poner(sec, 1, True); e.pop("secadora_apagada", None); e.pop("cocina_libre_desde", None); log("secadora encendida: la regla que la apagaba ya no existe")
        except Exception as x: log(f"no pude volver a encender la secadora ({x})")
    if sec and coc and lect.get(SECADORA) is not None and lect.get(COCINA) is not None:
        sec_andando = bool(lect[SECADORA].get("1", True)) and w(SECADORA) >= SECADORA_W
        if sec_andando and en_uso(COCINA) and w(COCINA) >= COCINA_W:
            try:
                poner(coc, 1, False)
                if not e.get("cocina_apagada"):
                    e["cocina_apagada"] = ahora
                    log(f"cocina apagada: secadora andando ({w(SECADORA)} W) y cocina {w(COCINA)} W")
                    avisar_todos("🧺 Secadora andando: apagué la cocina", "Para usar la cocina, vayan a poner la secadora en pausa y "
                                 "después prendan el enchufe de la cocina a mano (les aviso cuando la secadora quede en pausa).", etiqueta="cocina")
            except Exception as x: log(f"secadora andando y cocina en uso, no pude apagar la cocina ({x})")
        elif e.get("cocina_apagada"):
            # La cocina NO se prende sola (18-dic, el usuario: la sanguchera no tiene interruptor y quedaría calentando):
            # con la secadora en pausa se avisa que la prendan a mano
            if lect[COCINA].get("1"): e.pop("cocina_apagada"); avisar_todos("", "", anular="cocina")   # ya la prendieron a mano
            elif not sec_andando:
                e.pop("cocina_apagada")
                log(f"secadora en pausa ({w(SECADORA)} W): aviso que prendan la cocina a mano")
                avisar_todos("🍳 Ya pueden prender la cocina", f"La secadora quedó en pausa ({w(SECADORA)} W). Prendan el enchufe de la "
                             "cocina a mano (botón del enchufe o la app). Al terminar, reanuden la secadora.", etiqueta="cocina")
                e["aviso_cocina"] = True
        # 27-dic: "Ya pueden prender la cocina" se borra al prenderla o si la secadora vuelve a andar
        if e.get("aviso_cocina") and not e.get("cocina_apagada") and (lect[COCINA].get("1") or sec_andando):
            e.pop("aviso_cocina"); avisar_todos("", "", anular="cocina"); log("aviso de la cocina cumplido: anulado")

    # Cargador
    car, st = devs.get(CARGADOR), lect.get(CARGADOR)
    if not car or st is None: return
    prendido, cargando = bool(st.get("18")), st.get("3") == "charger_charging"
    # 17-dic: el auto recién enchufado = alguien llegó a la casa (casa/vigilancia.py lo toma como "estás")
    enchufado = st.get("3") not in (None, "charger_free", "charger_free_fault")
    if enchufado and e.get("auto_enchufado") is False:
        e["auto_llego"] = ahora; log(f"auto enchufado ({st.get('3')}): alguien llegó")
    e["auto_enchufado"] = enchufado
    antes = e.get("cargador_prendido"); e["cargador_prendido"] = prendido
    ocupados = [k for k in (SECADORA, COCINA) if en_uso(k)]
    if ocupados:
        e.pop("libres_desde", None)
        por = ", ".join(f"{k} {w(k)} W" for k in ocupados)
        if not prendido and antes and not e.get("detenido_por"):
            e["detenido_por"] = por + " (automatización Tuya)"
            log(f"cargador apagado por la automatización de Tuya: {por}")
        if cargando:
            try:
                poner(car, 18, False); e["detenido_por"] = por
                log(f"carga detenida: {por}")
                avisar("Cargador apagado", f"Apagué el cargador por la {' y la '.join(ocupados)}. Lo vuelvo a encender cuando termines.")
            except Exception as x: log(f"{por} en uso, no pude detener la carga ({x})")
        return
    if not e.get("detenido_por"): return
    if ahora - e.setdefault("libres_desde", ahora) < LIBRE_S: return
    try:
        poner(car, 18, True); e.pop("detenido_por"); e.pop("libres_desde")
        log("carga reanudada: enchufes libres")
        avisar("Carga reanudada", "La secadora y la cocina están libres: volví a encender el cargador.")
    except Exception as x: log(f"enchufes libres, no pude reanudar la carga ({x})")

# 25-dic (pedido del usuario, Domótica): cada 10 min se informa al Toolkit (Firebase "casa_enchufes", sin aviso) y a los
# Mini Cat de la casa (UDP firmado, "enchufes") que esta regla está viva, cómo está la nube de Tuya y los kWh de hoy de la
# secadora y la cocina (potencia × tiempo entre lecturas; huecos de más de 2 min no se cuentan).
INFORME_S = 600

def informar(e, lect, ahora):
    hoy = time.strftime("%Y-%m-%d", time.localtime(ahora))
    k = e.setdefault("kwh", {})
    if k.get("dia") != hoy: e["kwh"] = k = {"dia": hoy}
    dt = ahora - e.get("lectura_t", ahora); e["lectura_t"] = ahora
    if 0 < dt <= 120:
        for n in (SECADORA, COCINA):
            v = lect.get(n)
            if v and v.get("1", True): k[n] = round(k.get(n, 0) + v.get("19", 0) / 10 * dt / 3.6e6, 4)
    e["ok_t"] = ahora
    if ahora - e.get("informado_t", 0) < INFORME_S: return
    e["informado_t"] = ahora
    datos = {"ok": int(ahora * 1000), "nube": e.get("nube", "ok"), "dia": hoy,
             "kwh": {n: round(k.get(n, 0), 3) for n in (SECADORA, COCINA)}}
    # 25-dic: si el PC está apagado y la casa lo reemplaza (pc_respaldo.py), y la IP de la casa para que el Moto le hable
    try:
        pe = json.load(open(os.path.join(HOME, "casa/pc_estado.json")))
        if ahora - pe.get("t", 0) < 300: datos["pc"] = pe["pc"]; datos["pc_visto"] = int(pe["visto"] * 1000)
    except Exception: pass
    try:
        s_ = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s_.connect(("192.0.2.1", 9)); datos["ip"] = s_.getsockname()[0]; s_.close()
    except Exception: pass
    try:
        sys.path.insert(0, os.path.join(HOME, "autoinfo/tools"))
        import orden_sidekick as o
        o.send("avisos", *o.pack("casa_enchufes", datos))
    except Exception as x: log(f"informe al Moto: {x}")
    try:
        import base64, hashlib, hmac, socket
        props = dict(l.strip().split("=", 1) for l in open(os.path.join(HOME, "autoinfo/local.properties")) if "=" in l and not l.startswith("#"))
        clave = base64.b64decode(props["minicat.shareKey"])
        m = json.dumps({"t": "enchufes", **datos, "ts": int(ahora * 1000)}, ensure_ascii=False)
        cuerpo = json.dumps({"m": m, "s": hmac.new(clave, m.encode(), hashlib.sha256).digest()[:12].hex()}).encode()
        try: ips = list(json.load(open(os.path.join(HOME, "casa/vigilancia.json"))).get("presentes", {}))
        except Exception: ips = []
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as u:
            for ip in ips: u.sendto(cuerpo, (ip, MINICAT_PUERTO))
    except Exception as x: log(f"informe a Mini Cat: {x}")

def main():
    os.makedirs(os.path.dirname(STATE), exist_ok=True)
    e = leer_estado()
    log("inicio")
    while True:
        try:
            # 25-dic: la nube de Tuya solo sirve para descubrir llaves; si falla (p. ej. "IoT Core service subscription
            # has expired", desde el 19-dic) se sigue con las llaves guardadas por la red local y se reintenta en 6 h.
            # Antes el error cortaba el ciclo entero y la regla de la secadora quedó muerta 6 días.
            if time.time() - e.get("descubierto", 0) > 86400 or not e.get("devs"):
                try: descubrir(e)
                except Exception as x:
                    log(f"nube de Tuya: {x} (sigo por la red local con las llaves guardadas)")
                    e["descubierto"] = time.time() - 86400 + 6 * 3600
                    vencida = "expired" in str(x).lower()
                    e["nube"] = "vencida" if vencida else "error"
                    # 25-dic (pedido del usuario): si vence la suscripción, aviso una vez al día
                    if vencida and time.time() - e.get("aviso_nube_t", 0) > 86400:
                        e["aviso_nube_t"] = time.time()
                        avisar_todos("⚠ Venció la nube de Tuya", "En la casa todo sigue por la red local, pero fuera de casa no se ven "
                                     "ni controlan los enchufes ni el cargador. Renuévala gratis en iot.tuya.com → Cloud → tu proyecto → "
                                     "IoT Core → Extend Trial Period.", etiqueta="tuya_nube")
                else:
                    if e.get("nube") == "vencida": avisar_todos("", "", anular="tuya_nube"); log("nube de Tuya de vuelta: aviso anulado")
                    e["nube"] = "ok"
            ciclo(e)
        except Exception as x: log(f"error: {x}")
        guardar_estado(e)
        if "--una" in sys.argv: break
        time.sleep(CADA_S)

if __name__ == "__main__": main()
