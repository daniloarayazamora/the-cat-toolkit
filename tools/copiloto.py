#!/usr/bin/env python3
"""
Copiloto del PC (8-dic, pedido del usuario): corre solo cada 15 min (systemd del usuario, tools/copiloto.service/.timer).

1. Se entera solo si los teléfonos están a mano: el Sidekick (G100) por cable o Wi-Fi de la casa (adb 5555) y el Moto
   por depuración inalámbrica (su puerto cambia: lo busca entre 30000 y 50000).
2. Baja lo nuevo: del Moto los viajes por segundo (viajes_moto/viaje_*.csv → ~/thecat-analisis/moto); del Sidekick las
   tablas de cada viaje (lecturas, aceleración, anillo; sin fotos) → ~/thecat-analisis/<viaje>/.
3. Cada viaje del Moto terminado (sin cambios hace 30 min, ≥ 2 km) se analiza: frenadas y aceleraciones bruscas,
   exceso sobre el límite, uso de la regeneración, consumo. Con eso la IA local (Gemma 3 4B, ~/ia; se prende solo
   para escribir y se apaga después) escribe una nota corta, en español y algo creativa, con UNA habilidad a mejorar.
4. La nota queda en ~/thecat-analisis/notas/ y en Drive ("The Cat análisis/Notas de manejo (IA).txt", la más nueva
   arriba). Nada de avisos al teléfono (la nota de manejo se lee después: regla del usuario).

Uso: tools/copiloto.py            (una pasada; lo llama el timer)
     tools/copiloto.py --rehacer viaje_20261207_1951.csv   (vuelve a escribir la nota de ese viaje)
"""
import re, shutil, asyncio, csv, datetime as dt, json, math, os, socket, subprocess, sys, time, urllib.parse, urllib.request

A = os.path.expanduser("~/thecat-analisis")
NOTAS = os.path.join(A, "notas")
ESTADO = os.path.join(A, "copiloto_estado.json")
LOG = os.path.join(A, "copiloto.log")
# IPs de la casa fuera del repo: ~/.config/thecat/telefonos.json {"g100": "...", "moto": "..."}
_tel = json.load(open(os.path.expanduser("~/.config/thecat/telefonos.json")))
G100_IP, MOTO_IP = _tel["g100"], _tel["moto"]
G100_DIR = "/sdcard/Android/data/cl.faith.thecat.ayudante/files/viajes"
MOTO_DIR = "/sdcard/Android/data/cl.faith.thecat.toolkit/files/viajes_moto"
ADB = shutil.which("adb") or os.path.expanduser("~/Android/Sdk/platform-tools/adb")   # systemd no trae el PATH de la sesión
IA_URL, IA_INICIO = "http://127.0.0.1:8341", os.path.expanduser("~/ia/iniciar.sh")
TZ = dt.timezone(dt.timedelta(hours=-3))      # Chile (verano)
DIAS = ["lunes", "martes", "miércoles", "jueves", "viernes", "sábado", "domingo"]

os.makedirs(NOTAS, exist_ok=True)
estado = json.load(open(ESTADO)) if os.path.exists(ESTADO) else {"bajados": {}, "notas": {}}
def guardar(): json.dump(estado, open(ESTADO, "w"), ensure_ascii=False, indent=1)
def log(m):
    line = f"{dt.datetime.now():%d/%m %H:%M:%S} {m}"
    print(line); open(LOG, "a").write(line + "\n")

def adb(*a, s=None, timeout=60):
    cmd = [ADB] + (["-s", s] if s else []) + list(a)
    return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout).stdout

# ------------------------------------------------------------------ 1. ¿Están los teléfonos?
def dispositivos():
    out = {}
    for line in adb("devices", "-l").splitlines()[1:]:
        p = line.split()
        if len(p) >= 2 and p[1] == "device":
            out[p[0]] = " ".join(p[2:])
    return out

async def _abierto(ip, port, sem, hall):
    async with sem:
        try:
            _, w = await asyncio.wait_for(asyncio.open_connection(ip, port), 0.4); hall.append(port); w.close()
        except Exception: pass

def buscar_moto():
    hall = []
    async def run():
        sem = asyncio.Semaphore(400)
        await asyncio.gather(*(_abierto(MOTO_IP, p, sem, hall) for p in [5555] + list(range(30000, 50001))))
    asyncio.run(run())
    for p in sorted(hall):
        if "connected" in adb("connect", f"{MOTO_IP}:{p}", timeout=15) and f"{MOTO_IP}:{p}" in dispositivos(): return f"{MOTO_IP}:{p}"
    return None

def telefonos():
    d = dispositivos(); g100 = moto = None
    for k, v in d.items():
        if "moto_g_100" in v: g100 = k
        if "edge_50_fusion" in v: moto = k
    if not g100 and subprocess.run(["ping", "-c1", "-W1", G100_IP], capture_output=True).returncode == 0:
        adb("connect", f"{G100_IP}:5555", timeout=15)
        if f"{G100_IP}:5555" in dispositivos(): g100 = f"{G100_IP}:5555"
    if not moto and subprocess.run(["ping", "-c1", "-W1", MOTO_IP], capture_output=True).returncode == 0:
        moto = buscar_moto()
    return g100, moto

# ------------------------------------------------------------------ 2. Bajar lo nuevo
def lista_remota(s, patron):
    """{ruta: (tamaño, mtime)} de los archivos que calzan con el patrón del shell."""
    r = {}
    for line in adb("shell", f"for f in {patron}; do [ -f \"$f\" ] && stat -c '%s %Y %n' \"$f\"; done", s=s, timeout=120).splitlines():
        p = line.split(" ", 2)
        if len(p) == 3 and p[0].isdigit(): r[p[2]] = (int(p[0]), int(p[1]))
    return r

def bajar(s, remoto, local):
    os.makedirs(os.path.dirname(local), exist_ok=True)
    subprocess.run([ADB, "-s", s, "pull", remoto, local], capture_output=True, timeout=600)

def sincronizar(s, patron, destino):
    n = 0
    for ruta, (tam, mt) in lista_remota(s, patron).items():
        local = destino(ruta)
        if estado["bajados"].get(ruta) == [tam, mt] and os.path.exists(local): continue
        bajar(s, ruta, local); estado["bajados"][ruta] = [tam, mt]; n += 1
    guardar(); return n

# ------------------------------------------------------------------ 3. Analizar un viaje del Moto
def num(x):
    try: return float(x)
    except (TypeError, ValueError): return None

_geo = None
def lugar(lat, lon):
    """Barrio y ciudad aproximados (caché por 0,01°, como tools/ordenar_analisis.py; si falta, OpenStreetMap)."""
    global _geo
    f = os.path.join(A, "geo_cache.json")
    if _geo is None: _geo = json.load(open(f)) if os.path.exists(f) else {}
    k = f"{lat:.2f},{lon:.2f}"
    if k not in _geo:
        try:
            q = urllib.parse.urlencode({"lat": f"{lat:.3f}", "lon": f"{lon:.3f}", "format": "json", "zoom": 16, "accept-language": "es"})
            r = json.loads(urllib.request.urlopen(urllib.request.Request("https://nominatim.openstreetmap.org/reverse?" + q,
                headers={"User-Agent": "thecat-toolkit/1.0"}), timeout=20).read())
            ad = r.get("address", {})
            _geo[k] = [ad.get("suburb") or ad.get("neighbourhood") or ad.get("quarter"), ad.get("city") or ad.get("town") or ad.get("village")]
            json.dump(_geo, open(f, "w"), ensure_ascii=False); time.sleep(1.1)
        except Exception: return "?"
    b, c = _geo[k]
    return f"{b}, {c}" if b and c and b != c else (c or b or "?")

def analizar(path):
    filas = []
    for r in csv.DictReader(open(path)):
        t = num(r.get("utc")); v = num(r.get("vel_gps_kmh")); vt = num(r.get("vel_tablero_kmh"))
        prec = num(r.get("precision_gps_m"))
        if t is None: continue
        filas.append(dict(t=t, v=v if (prec is not None and prec < 20) else None, vt=vt, lat=num(r.get("lat")), lon=num(r.get("lon")),
                          lim=num(r.get("limite_kmh")), soc=num(r.get("carga_pct")), odo=num(r.get("odometro_km")),
                          pend=num(r.get("pendiente_pct")), reg=num(r.get("anillo_charge_pct")), pot=num(r.get("anillo_power_pct")),
                          cru=r.get("crucero") == "1"))
    if len(filas) < 120: return None
    # distancia por GPS
    km = 0.0; prev = None
    for f in filas:
        if f["lat"] is not None and f["lon"] is not None:
            if prev: km += 6371 * math.dist((math.radians(prev[0]), math.radians(prev[1]) * math.cos(math.radians(prev[0]))),
                                            (math.radians(f["lat"]), math.radians(f["lon"]) * math.cos(math.radians(f["lat"]))))
            prev = (f["lat"], f["lon"])
    if km < 2: return None
    vel = [f["v"] if f["v"] is not None else f["vt"] for f in filas]
    # Frenadas / aceleraciones bruscas: cambio de velocidad en 2 s ≥ 3,5 m/s² (frenar) o ≥ 3,0 m/s² (acelerar), sobre 15 km/h
    frenadas, acel = [], []
    i = 2
    while i < len(filas):
        a, b = vel[i - 2], vel[i]
        dtt = filas[i]["t"] - filas[i - 2]["t"]
        if a is not None and b is not None and 1 <= dtt <= 3 and max(a, b) > 15:
            g = (b - a) / 3.6 / dtt
            ev = dict(hora=dt.datetime.fromtimestamp(filas[i]["t"], TZ).strftime("%H:%M"), de=round(a), a=round(b), ms2=round(abs(g), 1),
                      lugar=lugar(filas[i]["lat"], filas[i]["lon"]) if filas[i]["lat"] else "?",
                      pendiente_grados=round(math.degrees(math.atan(filas[i]["pend"] / 100)), 1) if filas[i]["pend"] is not None else None)
            if g <= -3.5: frenadas.append(ev); i += 8; continue
            if g >= 3.0: acel.append(ev); i += 8; continue
        i += 1
    # Exceso sobre el límite (≥ 10 km/h por encima, en segundos)
    exceso = [(vel[i], f["lim"]) for i, f in enumerate(filas) if vel[i] is not None and f["lim"] and vel[i] >= f["lim"] + 10]
    vmax = max((x for x in vel if x is not None), default=None)
    socs = [f["soc"] for f in filas if f["soc"] is not None]
    reg = [f["reg"] for f in filas if f["reg"] is not None]
    t0, t1 = filas[0]["t"], filas[-1]["t"]
    p0 = next(((f["lat"], f["lon"]) for f in filas if f["lat"]), None); p1 = next(((f["lat"], f["lon"]) for f in reversed(filas) if f["lat"]), None)
    return dict(
        fecha=DIAS[dt.datetime.fromtimestamp(t0, TZ).weekday()] + dt.datetime.fromtimestamp(t0, TZ).strftime(" %d-%m-%Y %H:%M"),
        desde=lugar(*p0) if p0 else "?", hasta=lugar(*p1) if p1 else "?",
        km=round(km, 1), minutos=round((t1 - t0) / 60), vel_max=round(vmax) if vmax else None,
        vel_media_andando=round(sum(x for x in vel if x and x > 5) / max(1, sum(1 for x in vel if x and x > 5))),
        frenadas_bruscas=frenadas[:6], n_frenadas=len(frenadas), aceleraciones_bruscas=acel[:6], n_aceleraciones=len(acel),
        segundos_sobre_limite_mas_10=len(exceso), peor_exceso=max((round(v - l) for v, l in exceso), default=0),
        bateria_pct=(socs[0], socs[-1]) if socs else None,
        segundos_regenerando=sum(1 for r in reg if r > 3), segundos_con_anillo=len(reg),
        crucero_pct=round(100 * sum(1 for f in filas if f["cru"]) / len(filas)))

# ------------------------------------------------------------------ 4. La IA escribe la nota
def hechos_texto(h):
    """Los datos en frases simples y la habilidad elegida por reglas (la IA solo redacta: no elige ni calcula)."""
    L = [f"- Viaje: {h['fecha']}, de {h['desde']} a {h['hasta']}, {h['km']} km en {h['minutos']} min, velocidad media andando {h['vel_media_andando']} km/h, máxima {h['vel_max']} km/h."]
    if h.get("bateria_pct"): L.append(f"- Batería: de {h['bateria_pct'][0]:.0f} % a {h['bateria_pct'][1]:.0f} %.")
    if h["segundos_con_anillo"]: L.append(f"- Regeneraste en el {100 * h['segundos_regenerando'] // max(1, h['segundos_con_anillo'])} % del tiempo con el anillo a la vista.")
    L.append(f"- Frenadas bruscas: {h['n_frenadas']}. Aceleraciones bruscas: {h['n_aceleraciones']}. Segundos a más de 10 km/h sobre el límite: {h['segundos_sobre_limite_mas_10']}.")
    def ev(e, que):
        pend = f", en una pendiente de {abs(e['pendiente_grados']):.0f}° {'de subida' if e['pendiente_grados'] > 0 else 'de bajada'}" if e.get("pendiente_grados") and abs(e["pendiente_grados"]) >= 1 else ""
        return f"a las {e['hora']} en {e['lugar']}, {que} de {e['de']} a {e['a']} km/h en 2 segundos{pend}"
    if h["frenadas_bruscas"]:
        e = max(h["frenadas_bruscas"], key=lambda x: x["ms2"])
        hab = "anticipar las detenciones soltando antes el acelerador para que la regeneración frene suave", ev(e, "frenaste")
    elif h["segundos_sobre_limite_mas_10"] >= 60:
        hab = "mantener la velocidad bajo el límite (el control crucero ayuda)", f"llegaste a ir {h['peor_exceso']} km/h sobre el límite"
    elif h["aceleraciones_bruscas"]:
        e = max(h["aceleraciones_bruscas"], key=lambda x: x["ms2"])
        hab = "acelerar progresivo, que gasta menos batería", ev(e, "aceleraste")
    else:
        hab = "seguir así: manejo parejo; probar el crucero en tramos largos", "todo el viaje"
    L.append(f"- Habilidad a mejorar: {hab[0]}. Momento: {hab[1]}.")
    return "\n".join(L)

def ia_viva():
    try: return b"ok" in urllib.request.urlopen(IA_URL + "/health", timeout=3).read()
    except Exception: return False

SISTEMA = ("Eres el copiloto de un auto eléctrico y escribes, después del viaje, una nota corta de manejo para el conductor. "
           "Tono: un amigo que sabe de autos, cálido, con humor suave y una imagen ingeniosa; español de Chile natural, tuteando, "
           "sin garabatos ni modismos forzados. Formato: EXACTAMENTE 3 frases, sin saludo, título, emojis ni listas. "
           "Frase 1: el viaje en una imagen o comparación creativa que calce con los datos. Frase 2: algo que hiciste bien, con un número. "
           "Frase 3: la habilidad a mejorar, citando hora y lugar del momento indicado, con un consejo concreto. "
           "Hablas de lo que hizo el conductor (tú, hiciste, frenaste). Casi nunca uses primera persona: a lo más, y solo si el copiloto ayudó, un plural como 'hicimos' o 'logramos'; nunca 'yo' ni verbos en primera persona singular. "
           "Usa solo los datos entregados, con sus números tal cual; las pendientes van en grados. No exageres ni inventes: una batería sobre 20 % no está 'casi vacía', y no supongas lo que el conductor sintió o pensó.")

EJEMPLOS = [
    ("- Viaje: martes 3 de diciembre, de Viña del Mar a Concón, 14.2 km en 26 min, velocidad media andando 38 km/h, máxima 71 km/h.\n"
     "- Batería: de 80 % a 76 %.\n- Regeneraste en el 41 % del tiempo con el anillo a la vista.\n"
     "- Frenadas bruscas: 0. Aceleraciones bruscas: 2. Segundos a más de 10 km/h sobre el límite: 12.\n"
     "- Habilidad a mejorar: acelerar progresivo, que gasta menos batería. Momento: a las 18:42 en Reñaca, aceleraste de 12 a 45 km/h en 2 segundos.",
     "Fue un paseo costero de esos que casi no le hacen cosquillas a la batería: 14 km por apenas un 4 %. "
     "Recuperaste energía en el 41 % del tiempo y no tuviste ni una frenada brusca, señal de que vas leyendo bien el tráfico. "
     "Lo que queda por pulir es la salida a las 18:42 en Reñaca, de 12 a 45 km/h en 2 segundos: pisa como si llevaras un café sin tapa y llegarás igual de rápido gastando menos."),
    ("- Viaje: sábado 7 de diciembre, de Quilpué a Valparaíso, 22.8 km en 35 min, velocidad media andando 47 km/h, máxima 98 km/h.\n"
     "- Batería: de 64 % a 57 %.\n- Frenadas bruscas: 0. Aceleraciones bruscas: 0. Segundos a más de 10 km/h sobre el límite: 140.\n"
     "- Habilidad a mejorar: mantener la velocidad bajo el límite (el control crucero ayuda). Momento: llegaste a ir 18 km/h sobre el límite.",
     "Bajaste al puerto como río en invierno, con harto caudal y sin tropezones: cero frenadas y cero aceleraciones bruscas en 23 km. "
     "Gastaste solo un 7 % de batería, buena cuenta para un tramo con autopista. "
     "Eso sí, en algún momento ibas 18 km/h sobre el límite; deja el crucero fijo en la velocidad permitida y el pie descansa mientras el auto hace el trabajo."),
]

def pedir_nota(datos):
    msgs = [{"role": "system", "content": SISTEMA}]
    for d, n in EJEMPLOS: msgs += [{"role": "user", "content": d}, {"role": "assistant", "content": n}]
    msgs.append({"role": "user", "content": datos})
    r = json.loads(urllib.request.urlopen(urllib.request.Request(IA_URL + "/v1/chat/completions",
        json.dumps({"model": "gemma3-4b", "messages": msgs, "max_tokens": 260, "temperature": 0.6, "top_p": 0.9}).encode(),
        {"Content-Type": "application/json"}), timeout=1800).read())
    return r["choices"][0]["message"]["content"].strip()

def nota_valida(t):
    """Descarta notas en primera persona, con saludo o fuera del largo pedido."""
    if re.search(r"\b(logré|noté|me sorprendió|me gustó|yo|mi análisis|hola|¡ey)\b", t, re.I): return False
    frases = [f for f in re.split(r"(?<=[.!?])\s+", t) if len(f) > 3]
    return 2 <= len(frases) <= 4 and len(t) < 700

def nota_ia(hechos):
    prendida_por_mi = None
    if not ia_viva():
        prendida_por_mi = subprocess.Popen([IA_INICIO], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        for _ in range(90):
            if ia_viva(): break
            time.sleep(2)
    try:
        r_ = None
        for intento in range(3):                       # el modelo es chico: si se sale del formato, otra vez
            r_ = pedir_nota(hechos_texto(hechos))
            if nota_valida(r_): return r_
            log(f"nota descartada ({intento + 1}): {r_[:60]}…")
        return r_
    finally:
        if prendida_por_mi: prendida_por_mi.terminate()

def a_drive():
    """Junta todas las notas (la más nueva arriba) en un solo archivo y lo reemplaza en Drive."""
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    from drive_analisis import subir, listar, papelera
    raiz = json.load(open(os.path.join(A, "drive_estado.json")))["raiz"]
    bloques = [open(os.path.join(NOTAS, f)).read().split("\n\nDatos:")[0].strip() for f in sorted(os.listdir(NOTAS), reverse=True) if f.endswith(".txt")]
    todas = os.path.join(A, "notas_de_manejo.txt")
    open(todas, "w").write("\n\n".join(bloques) + "\n")
    nombre = "Notas de manejo (IA).txt"
    for f in listar(raiz):
        if f.get("nombre") == nombre: papelera(f["id"])
    subir(todas, raiz, nombre, "text/plain")

def notas(solo=None):
    hechas = 0
    for fn in sorted(os.listdir(os.path.join(A, "moto"))):
        if not fn.startswith("viaje_") or (solo and fn != solo) or (not solo and fn in estado["notas"]): continue
        p = os.path.join(A, "moto", fn)
        if not solo and time.time() - os.path.getmtime(p) < 1800: continue          # puede seguir grabándose
        if not solo and fn < "viaje_20261209": estado["notas"][fn] = "anterior"; continue   # solo viajes desde que existe el copiloto
        h = analizar(p)
        if not h: estado["notas"][fn] = "corto"; guardar(); continue
        texto = nota_ia(h)
        cab = f"=== {h['fecha']} · {h['desde']} → {h['hasta']} · {h['km']} km, {h['minutos']} min ==="
        open(os.path.join(NOTAS, fn.replace(".csv", ".txt")), "w").write(cab + "\n" + texto + "\n\nDatos: " + json.dumps(h, ensure_ascii=False) + "\n")
        try: a_drive()
        except Exception as e: log(f"Drive: {e}")
        estado["notas"][fn] = dt.datetime.now().isoformat(timespec="minutes"); guardar(); hechas += 1
        log(f"nota de {fn}: {texto[:80]}…")
    return hechas

def main():
    if "--rehacer" in sys.argv: notas(sys.argv[sys.argv.index("--rehacer") + 1]); return
    try: g100, moto = telefonos()
    except Exception as e: log(f"buscando teléfonos: {e}"); g100 = moto = None
    if moto:
        n = sincronizar(moto, f"{MOTO_DIR}/viaje_*.csv", lambda r: os.path.join(A, "moto", os.path.basename(r)))
        if n: log(f"Moto: {n} archivo(s) nuevo(s)")
    if g100:
        n = sincronizar(g100, f"{G100_DIR}/*/lecturas.csv {G100_DIR}/*/acel.csv {G100_DIR}/*/anillo_seg.csv {G100_DIR}/*/anillo.csv",
                        lambda r: os.path.join(A, *r.split("/")[-2:]))
        if n: log(f"Sidekick: {n} archivo(s) nuevo(s)")
    notas()

if __name__ == "__main__":
    main()
