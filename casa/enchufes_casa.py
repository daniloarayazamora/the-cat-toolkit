#!/usr/bin/env python3
"""
The Cat Casa (15-dic): el teléfono que queda enchufado en la casa (Moto G8 Power, Termux) aplica la misma regla de
enchufes del Toolkit (Enchufes.kt), sin depender de que el Moto esté en el Wi-Fi:

- La secadora o la cocina en uso (≥ 5 W) y el cargador cargando → se apaga el cargador (DP 18) y se anota la pausa.
- Si el cargador pasó de prendido a apagado con un enchufe en uso (la automatización de Tuya), también cuenta como pausa.
- Con todos libres 3 min seguidos → se vuelve a prender el cargador, solo si la pausa la anotamos nosotros.
- La secadora NUNCA se apaga (18-dic, pedido del usuario). Antes se cortaba con la cocina en uso.

Todo por la red local (Tuya 3.5); las llaves e IPs se sacan de la nube de Tuya una vez al día (~/.config/thecat/
tuya_nube.json y tools/tuya_nube.py, los mismos del PC) y se buscan por la red si cambian. Avisos con ~/bin/avisar (vibración + tono suave).
Si el Toolkit del Moto hace lo mismo a la vez no pelean: apagar o prender dos veces da lo mismo.
"""
import json, os, subprocess, sys, time
import tinytuya

HOME = os.path.expanduser("~")
CONF = os.path.join(HOME, ".config/thecat/tuya_nube.json")
STATE = os.path.join(HOME, "casa/estado.json")
LOG = os.path.join(HOME, "casa/enchufes.log")
UMBRAL_W, LIBRE_S, CADA_S = 5.0, 180, 30
CARGADOR, SECADORA, COCINA = "cargador", "secadora", "cocina"

def log(m):
    with open(LOG, "a") as f: f.write(time.strftime("%Y-%m-%d %H:%M:%S ") + m + "\n")

def avisar(t, x, i="enchufes"):
    subprocess.run([os.path.join(HOME, "bin/avisar"), t, x, i], timeout=20)

def leer_estado():
    try: return json.load(open(STATE))
    except Exception: return {}

def guardar_estado(e):
    tmp = STATE + ".tmp"; json.dump(e, open(tmp, "w")); os.replace(tmp, STATE)

# ---- nube de Tuya (solo para descubrir llaves; firma HMAC igual que tools/tuya_nube.py) ----
def nube_dispositivos():
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    from tuya_nube import req, CFG   # copia de tools/tuya_nube.py
    uid = req("GET", "/v1.0/devices/" + CFG["cargador"])["result"]["uid"]
    return req("GET", f"/v1.0/users/{uid}/devices")["result"]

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

    # Secadora: NUNCA se apaga (18-dic, pedido del usuario: "quiero que nada apague la secadora"). Antes, con la cocina
    # en uso se cortaba su enchufe. Si quedó cortada por la regla vieja, se vuelve a encender una vez.
    sec = devs.get(SECADORA)
    if sec and e.get("secadora_apagada"):
        try: poner(sec, 1, True); e.pop("secadora_apagada", None); e.pop("cocina_libre_desde", None); log("secadora encendida: la regla que la apagaba ya no existe")
        except Exception as x: log(f"no pude volver a encender la secadora ({x})")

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

def main():
    os.makedirs(os.path.dirname(STATE), exist_ok=True)
    e = leer_estado()
    log("inicio")
    while True:
        try:
            if time.time() - e.get("descubierto", 0) > 86400 or not e.get("devs"): descubrir(e)
            ciclo(e)
        except Exception as x: log(f"error: {x}")
        guardar_estado(e)
        if "--una" in sys.argv: break
        time.sleep(CADA_S)

if __name__ == "__main__": main()
