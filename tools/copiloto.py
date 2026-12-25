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
import re, shutil, random, asyncio, csv, datetime as dt, json, math, os, socket, subprocess, sys, time, urllib.parse, urllib.request

A = os.path.expanduser("~/thecat-analisis")
NOTAS = os.path.join(A, "notas")
ANALISIS, RESUMENES = os.path.join(A, "analisis"), os.path.join(A, "resumenes")
ESTADO = os.path.join(A, "copiloto_estado.json")
LOG = os.path.join(A, "copiloto.log")
# IPs de la casa fuera del repo: ~/.config/thecat/telefonos.json {"g100": "...", "moto": "..."}
_tel = json.load(open(os.path.expanduser("~/.config/thecat/telefonos.json")))
G100_IP, MOTO_IP = _tel["g100"], _tel["moto"]
G100_DIR = "/sdcard/Android/data/cl.faith.thecat.ayudante/files/viajes"
MOTO_DIR = "/sdcard/Android/data/cl.faith.thecat.toolkit/files/viajes_moto"
RESUMEN_DIR = "/sdcard/Android/data/cl.faith.thecat.toolkit/files/resumenes"
ADB = shutil.which("adb") or os.path.expanduser("~/Android/Sdk/platform-tools/adb")   # systemd no trae el PATH de la sesión
IA_URL, IA_INICIO = "http://127.0.0.1:8341", os.path.expanduser("~/ia/iniciar.sh")
TZ = dt.timezone(dt.timedelta(hours=-3))      # Chile (verano)
# 15-dic: modo sombra (teléfono de la casa, en paralelo con el PC): baja y analiza igual, pero no escribe notas, no sube a
# Drive, no manda nada a los teléfonos ni borra nada de ellos. Para comparar sus análisis con los del PC antes del cambio.
SOMBRA = os.environ.get("THECAT_SOMBRA") == "1"
# 25-dic (pedido del usuario): con el PC apagado, el teléfono de la casa hace su trabajo (casa/pc_respaldo.py): baja los
# viajes, escribe las notas con Claude (allá no hay IA local) y responde al Moto. Lo que haga vuelve al PC (casa_respaldo.py).
CASA = os.environ.get("THECAT_CASA") == "1"
VENV_PY = os.path.expanduser("~/.local/share/thecat-venv/bin/python")
if not os.path.exists(VENV_PY): VENV_PY = sys.executable
DIAS = ["lunes", "martes", "miércoles", "jueves", "viernes", "sábado", "domingo"]

for _d in (NOTAS, ANALISIS, RESUMENES, os.path.join(A, "moto")): os.makedirs(_d, exist_ok=True)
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

def buscar_puerto(ip, clave):
    """Puerto de la depuración inalámbrica (cambia cada vez): primero el último que sirvió, si no recorre 30000–50000.
    15-dic: también para el Sidekick (sin mDNS: el adb de Termux en el teléfono de la casa no lo trae)."""
    def probar(p):
        return "connected" in adb("connect", f"{ip}:{p}", timeout=15) and f"{ip}:{p}" in dispositivos()
    ult = estado.get("puertos", {}).get(clave)
    if ult and probar(ult): return f"{ip}:{ult}"
    hall = []
    async def run():
        sem = asyncio.Semaphore(400)
        await asyncio.gather(*(_abierto(ip, p, sem, hall) for p in [5555] + list(range(30000, 50001))))
    asyncio.run(run())
    for p in sorted(hall):
        if p == 47621: continue                         # receptor del Toolkit, no es adb
        if probar(p):
            estado.setdefault("puertos", {})[clave] = p; guardar(); return f"{ip}:{p}"
        adb("disconnect", f"{ip}:{p}", timeout=10)
    return None

def buscar_moto(): return buscar_puerto(MOTO_IP, "moto")

def telefonos():
    d = dispositivos(); g100 = moto = None
    for k, v in d.items():
        if "moto_g_100" in v: g100 = k
        if "edge_50_fusion" in v: moto = k
    if not g100:   # Wi-Fi: el modo 5555 (se pierde al reiniciar) o la depuración inalámbrica (la enciende la app)
        for k in d:
            if k.startswith(G100_IP + ":"): g100 = k
    if not g100 and subprocess.run(["ping", "-c1", "-W1", G100_IP], capture_output=True).returncode == 0:
        g100 = buscar_puerto(G100_IP, "g100")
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
def _direccion(lat, lon, fino=False):
    """Partes de la dirección de OpenStreetMap del punto (caché por 0,001°, ~100 m).
    [fino]: además caserío/localidad (zoom 18), para distinguir puntos de una misma comuna rural."""
    global _geo
    f = os.path.join(A, "geo_direcciones.json")
    if _geo is None: _geo = json.load(open(f)) if os.path.exists(f) else {}
    k = f"{lat:.3f},{lon:.3f}"
    if "state" not in _geo.get(k, {}) or (fino and "hamlet" not in _geo[k]):
        q = urllib.parse.urlencode({"lat": f"{lat:.4f}", "lon": f"{lon:.4f}", "format": "json", "zoom": 18 if fino else 17, "accept-language": "es"})
        r = json.loads(urllib.request.urlopen(urllib.request.Request("https://nominatim.openstreetmap.org/reverse?" + q,
            headers={"User-Agent": "thecat-toolkit/1.0"}), timeout=20).read())
        ad = r.get("address", {})
        claves = ("road", "neighbourhood", "quarter", "suburb", "city", "town", "village", "state")
        if fino: claves += ("hamlet", "locality", "isolated_dwelling", "residential")
        _geo[k] = {**_geo.get(k, {}), **{x: ad.get(x) for x in claves}}
        json.dump(_geo, open(f, "w"), ensure_ascii=False); time.sleep(1.1)
    return _geo[k]

CORRECCIONES = os.path.join(A, "lugares_correcciones.json")

def _corregir(nombre):
    """Correcciones del usuario a nombres de OSM ({"Barrio, Cerro mal": "Barrio, Cerro bien"}), en un archivo fuera del repo.
    Él conoce el terreno: lo suyo manda sobre el mapa (17-dic)."""
    try: c = json.load(open(CORRECCIONES))
    except Exception: return nombre
    for mal, bien in c.items():
        if nombre == mal or nombre.startswith(mal + ","): return bien + nombre[len(mal):]
    return nombre

def lugar(lat, lon):
    return _corregir(_lugar(lat, lon))

def _lugar(lat, lon):
    """Dónde partió o terminó un viaje, para que cualquiera se ubique (10-dic, pedido del usuario):
    - Santiago: "barrio, comuna" (Plaza Italia, Providencia) o solo la comuna.
    - Resto (Valparaíso, Viña…): "barrio, cerro o sector" (La Puntilla, Cerro Barón) o "cerro o sector, ciudad".
    El barrio se omite si es genérico ("Segundo Sector", "Población …"). Datos de OpenStreetMap, caché por ~100 m."""
    try: ad = _direccion(lat, lon)
    except Exception: return "?"
    c = ad.get("city") or ad.get("town") or ad.get("village")
    n = re.sub(r"^Barrio\s+", "", ad.get("neighbourhood") or "")
    if not n or re.search(r"\bsector\b|\betapa\b|^(población|villa|conjunto)\b", n, re.I): n = None
    if "Metropolitana" in (ad.get("state") or ""):
        zona = ad.get("suburb") or c                     # la comuna (OSM la pone en suburb o en city)
        return f"{n}, {zona}" if n and zona and n != zona else (zona or n or "?")
    zona = ad.get("quarter") or ad.get("suburb")
    if n and zona and n != zona: return f"{n}, {zona}"
    b = zona or n
    return f"{b}, {c}" if b and c and b != c else (c or b or "?")

def lugar_fino(lat, lon):
    return _corregir(_lugar_fino(lat, lon))

def _lugar_fino(lat, lon):
    """Más específico que lugar(): villa, población o caserío aunque sean genéricos, o la calle
    ("Villa X, Comuna", "Caserío Y, Comuna"). Para cuando origen y destino salen con el mismo nombre (17-dic, pedido del usuario)."""
    try: ad = _direccion(lat, lon, fino=True)
    except Exception: return lugar(lat, lon)
    c = ad.get("city") or ad.get("town") or ad.get("village")
    if "Metropolitana" in (ad.get("state") or ""): c = ad.get("suburb") or c
    n = re.sub(r"^Barrio\s+", "", ad.get("neighbourhood") or "") or ad.get("quarter") or ad.get("residential")
    if not n:                                             # rural: el caserío más cercano (OSM asigna por zona y a veces da otro)
        cs = caserio_cerca(lat, lon)
        n = cs or ad.get("hamlet") or ad.get("locality") or ad.get("isolated_dwelling") or ad.get("road")
    return f"{n}, {c}" if n and c and n != c else lugar(lat, lon)

CASERIOS = os.path.join(A, "caserios_cache.json")

def caserio_cerca(lat, lon, radio=1500):
    """Nombre del caserío/localidad de OSM (place=hamlet, village, locality…) más cercano a menos de [radio] m, o None.
    Ej.: un punto a 320 m de un caserío y a 720 m de otro, y OSM daba el lejano."""
    c = json.load(open(CASERIOS)) if os.path.exists(CASERIOS) else {}
    k = f"{round(lat, 3)},{round(lon, 3)},{radio}"
    if k not in c:
        q = (f'[out:json][timeout:25];node["place"~"^(hamlet|village|locality|isolated_dwelling|town)$"]["name"]'
             f'(around:{radio},{round(lat, 4)},{round(lon, 4)});out;')
        r = None
        for url in ("https://overpass-api.de/api/interpreter", "https://maps.mail.ru/osm/tools/overpass/api/interpreter"):
            try:
                r = json.loads(urllib.request.urlopen(urllib.request.Request(url + "?" + urllib.parse.urlencode({"data": q}),
                                                                             headers={"User-Agent": "thecat-copiloto/1.0"}), timeout=60).read()); break
            except Exception: time.sleep(2)
        if r is None: return None
        cl = math.cos(math.radians(lat))
        ps = sorted((math.dist((e["lat"], e["lon"] * cl), (lat, lon * cl)), e["tags"]["name"]) for e in r.get("elements", []))
        c[k] = ps[0][1] if ps else None; json.dump(c, open(CASERIOS, "w"), ensure_ascii=False)
    return c[k]

def lugares(p0, p1):
    """(desde, hasta) de un viaje; si salen iguales ("Comuna → Comuna"), se precisan con lugar_fino."""
    d = lugar(*p0) if p0 else "?"; h = lugar(*p1) if p1 else "?"
    if d == h and d != "?":
        d2, h2 = lugar_fino(*p0), lugar_fino(*p1)
        if d2 != h2: return d2, h2
        d3, h3 = lugar_cerca(*p0), lugar_cerca(*p1)      # vuelta corta en el mismo sector: la calle (pedido del usuario)
        if d3 != h3 and "?" not in (d3, h3): return d3, h3
    return d, h

def lugar_cerca(lat, lon):
    """Calle y ciudad de un punto preciso (cuestas, frenadas, excesos): "Avenida Alemania, Valparaíso"."""
    if lat is None or lon is None: return "?"
    try: ad = _direccion(lat, lon)
    except Exception: return "?"
    c = ad.get("city") or ad.get("town") or ad.get("village")
    return f"{ad['road']}, {c}" if ad.get("road") and c else lugar(lat, lon)

def grados_mapa(mapa, dist, i, j):
    """Pendiente del mismo tramo según el terreno (Copernicus GLO-30, celdas de 30 m). 17-dic: se guarda al lado de la del
    sensor, sin reemplazarla ni descartar nada (decisión del usuario): en calles planas el sensor exageraba (17-20° donde el
    mapa da 0-1°), pero en rampas cortas y empinadas el mapa se queda corto. None sin terreno."""
    a = next((k for k in range(i, j + 1) if mapa[k] is not None), None)
    b = next((k for k in range(j, i - 1, -1) if mapa[k] is not None), None)
    if a is None or b is None or dist[b] - dist[a] < 50: return None
    return round(abs(math.degrees(math.atan((mapa[b] - mapa[a]) / (dist[b] - dist[a])))), 1)

def cuestas_de(filas, vel, tramo=150):
    """La subida más empinada y la bajada más brava (promedio en ≥ 150 m andando), y el perfil de altura del viaje.
    La altura sale de integrar la pendiente del Moto por la distancia GPS (la altura del GPS salta mucho)."""
    dist, elev, d, e, prev = [], [], 0.0, 0.0, None
    for i, f in enumerate(filas):
        if f["lat"] is not None and prev is not None:
            dd = 6371000 * math.dist((math.radians(prev[0]), math.radians(prev[1]) * math.cos(math.radians(prev[0]))),
                                     (math.radians(f["lat"]), math.radians(f["lon"]) * math.cos(math.radians(f["lat"]))))
            if dd < 80:                                # saltos del GPS fuera
                d += dd; e += (f["pend"] or 0) / 100 * dd
                if f.get("alt") is not None:           # la pendiente da la forma; la altura GPS corrige la deriva (cada ~400 m)
                    e += (f["alt"] - e) * min(1.0, dd / 400)
        elif f["lat"] is not None and prev is None and f.get("alt") is not None:
            e = f["alt"]
        if f["lat"] is not None: prev = (f["lat"], f["lon"])
        dist.append(d); elev.append(e)
    if d < 1000: return {}
    mapa = [altura_dem(f["lat"], f["lon"]) if f["lat"] is not None else None for f in filas]   # 17-dic: terreno, para comparar
    mejor = {"subida": (0, None), "bajada": (0, None)}
    j = 0
    for i in range(len(filas)):
        while j < len(filas) and dist[j] - dist[i] < tramo: j += 1
        if j >= len(filas): break
        if dist[j] - dist[i] > tramo * 2.5 or not (vel[i] or 0) > 5: continue
        g = (elev[j] - elev[i]) / (dist[j] - dist[i])
        if g > mejor["subida"][0]: mejor["subida"] = (g, (i, j))
        if g < mejor["bajada"][0]: mejor["bajada"] = (g, (i, j))
    out = {}
    for k, (g, ij) in mejor.items():
        if not ij or abs(math.degrees(math.atan(g))) < 5: continue
        i, j = ij
        while i > 0 and (elev[j] - elev[i - 1]) / max(1, dist[j] - dist[i - 1]) * (1 if g > 0 else -1) >= abs(g) * 0.7: i -= 1     # se alarga mientras siga empinada
        while j < len(filas) - 1 and (elev[j + 1] - elev[i]) / max(1, dist[j + 1] - dist[i]) * (1 if g > 0 else -1) >= abs(g) * 0.7: j += 1
        gi = (elev[j] - elev[i]) / max(1, dist[j] - dist[i])
        f = filas[(i + j) // 2]
        pot = [filas[x]["pot"] for x in range(i, j + 1) if filas[x]["pot"] is not None]
        vs = [vel[x] for x in range(i, j + 1) if vel[x] is not None]
        out[k] = dict(hora=dt.datetime.fromtimestamp(filas[i]["t"], TZ).strftime("%H:%M"),
                      lugar=lugar_cerca(f["lat"], f["lon"]) if f["lat"] is not None else "?",
                      grados=round(abs(math.degrees(math.atan(gi))), 1), largo_m=round(dist[j] - dist[i]), desnivel_m=round(abs(elev[j] - elev[i])),
                      grados_mapa=grados_mapa(mapa, dist, i, j),
                      vel=round(sum(vs) / len(vs)) if vs else None, potencia_pct=round(sum(pot) / len(pot)) if len(pot) >= 5 else None,
                      _km0=round(dist[i] / 1000, 3), _km1=round(dist[j] / 1000, 3), _lat=f["lat"], _lon=f["lon"])
        pad = max(400, (dist[j] - dist[i]) * 1.5); zoom, ult = [], -1e9      # perfil fino (cada ~15 m) alrededor de la cuesta
        for x in range(len(filas)):
            if dist[i] - pad <= dist[x] <= dist[j] + pad and dist[x] - ult >= 15:
                zoom.append([round(dist[x] / 1000, 4), round(elev[x], 1)]); ult = dist[x]
        out[k]["_zoom"] = zoom
    paso = max(1, len(filas) // 240)
    perfil = [[round(dist[x] / 1000, 3), round(elev[x] - min(elev), 1)] for x in range(0, len(filas), paso)]
    return dict(subida=out.get("subida"), bajada=out.get("bajada"), _perfil=perfil)

def fmt_kwh(x): return f"{x:.1f}".replace(".", ",")

_dem = {}
def altura_dem(lat, lon):
    """Altura del terreno (Copernicus GLO-30) desde los bloques de 0,25° de datos/dem, como Dem.kt; None sin datos."""
    import zlib, array
    if lat is None or lon is None: return None
    B, N = 0.25, 900
    fi, co = math.floor(lat / B), math.floor(lon / B); k = f"{fi}_{co}"
    if k not in _dem:
        f = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "datos", "dem", k + ".dem")
        try:
            a = array.array("h"); a.frombytes(zlib.decompress(open(f, "rb").read()))
            if sys.byteorder == "little": a.byteswap()
            _dem[k] = a
        except Exception: _dem[k] = None
    b = _dem[k]
    if b is None: return None
    y = ((fi + 1) * B - lat) / B * N - 0.5; x = (lon - co * B) / B * N - 0.5
    x0 = min(max(int(math.floor(x)), 0), N - 2); y0 = min(max(int(math.floor(y)), 0), N - 2)
    fx = min(max(x - x0, 0), 1); fy = min(max(y - y0, 0), 1)
    v = lambda i, j: b[j * N + i]
    return v(x0, y0) * (1 - fx) * (1 - fy) + v(x0 + 1, y0) * fx * (1 - fy) + v(x0, y0 + 1) * (1 - fx) * fy + v(x0 + 1, y0 + 1) * fx * fy

def recuperado_kwh(filas, vel):
    """kWh que la regeneración devolvió a la batería, estimados con física (10-dic, pedido del usuario: en kWh, no en
    % del tiempo; el anillo casi nunca queda registrado). Cada segundo, la potencia que pide el auto: masa·aceleración
    (velocidad alisada en 11 s) + subir o bajar (altura del terreno, Copernicus, en el punto GPS; la pendiente del Moto
    viene sesgada por el soporte) + rodadura + aire. Si es negativa (frenando o bajando) la toma la regeneración hasta
    21 kW en las ruedas (100 % del arco Charge, provisorio) y llega a la batería ~85 %; bajo 10 km/h no regenera y lo
    que pasa de 21 kW va a los frenos. Aproximado: None si no hay alturas."""
    # EF 0,85 (10-dic noche): bajada a Santos Ossa (348→12 m, 10 km) quedó con neto 0 en el tablero (cruzó el mismo
    # borde de % al empezar y al terminar); con esta física eso pide ~82–93 % de regeneración a la batería
    M, G, CRR, CDA, RHO, MAXW, EF, W = 1250, 9.81, 0.011, 0.74, 1.2, 21000, 0.85, 5
    n = len(filas)
    vs = [None if x is None else x / 3.6 for x in vel]
    hs = [altura_dem(f["lat"], f["lon"]) if f["lat"] is not None else None for f in filas]
    if sum(1 for h in hs if h is not None) < n * 0.5: return None
    def alis(xs, i):
        w = [xs[j] for j in range(max(0, i - W), min(n, i + W + 1)) if xs[j] is not None]
        return sum(w) / len(w) if w else None
    V = [alis(vs, i) for i in range(n)]
    # Altura alisada en ±100 m de camino (el modelo de 30 m salta con el error del GPS en laderas, cortes y puentes)
    dist, d = [], 0.0
    for i, f in enumerate(filas):
        if i and f["lat"] is not None and filas[i - 1]["lat"] is not None:
            d += 6371000 * math.hypot(math.radians(f["lat"] - filas[i - 1]["lat"]), math.radians(f["lon"] - filas[i - 1]["lon"]) * math.cos(math.radians(f["lat"])))
        dist.append(d)
    H, j0, j1 = [], 0, 0
    for i in range(n):
        while dist[j0] < dist[i] - 100: j0 += 1
        while j1 < n - 1 and dist[j1 + 1] <= dist[i] + 100: j1 += 1
        w = [hs[k] for k in range(j0, j1 + 1) if hs[k] is not None]
        H.append(sum(w) / len(w) if w else None)
    e = 0.0
    for i in range(1, n):
        dt_ = filas[i]["t"] - filas[i - 1]["t"]
        if V[i] is None or V[i - 1] is None or H[i] is None or H[i - 1] is None or not (0.5 <= dt_ <= 3): continue
        v = (V[i] + V[i - 1]) / 2
        if v < 10 / 3.6: continue
        p = M * (V[i] - V[i - 1]) / dt_ * v + M * G * (H[i] - H[i - 1]) / dt_ + (M * G * CRR + 0.5 * RHO * CDA * v * v) * v
        if p < 0: e += min(-p, MAXW) * EF * dt_
    return round(e / 3.6e6, 2)

def analizar(path):
    filas = []
    for r in csv.DictReader(open(path)):
        t = num(r.get("utc")); v = num(r.get("vel_gps_kmh")); vt = num(r.get("vel_tablero_kmh"))
        prec = num(r.get("precision_gps_m"))
        if t is None: continue
        filas.append(dict(t=t, v=v if (prec is not None and prec < 20) else None, vt=vt, lat=num(r.get("lat")), lon=num(r.get("lon")),
                          lim=num(r.get("limite_kmh")), soc=num(r.get("carga_pct")), odo=num(r.get("odometro_km")),
                          pend=num(r.get("pendiente_pct")), alt=num(r.get("alt_gps_m")), reg=num(r.get("anillo_charge_pct")), pot=num(r.get("anillo_power_pct")),
                          cru=r.get("crucero") == "1"))
    if len(filas) < 120: return None
    # distancia por GPS
    km = 0.0; prev = None; km_t = []                   # km_t: [t, km acumulado] cada ~30 s (consumo entre lecturas, 16-dic)
    for f in filas:
        if not km_t or f["t"] - km_t[-1][0] >= 30: km_t.append([round(f["t"]), round(km, 2)])
        if f["lat"] is not None and f["lon"] is not None:
            # 9-dic: la longitud se escala con la latitud MEDIA del paso (antes cada punto con la suya: al ir al norte o al sur
            # se sumaba un falso desplazamiento este-oeste; Valparaíso → Santiago daba 148,6 km en vez de 127)
            if prev: km += 6371 * math.hypot(math.radians(f["lat"] - prev[0]),
                                             math.radians(f["lon"] - prev[1]) * math.cos(math.radians((f["lat"] + prev[0]) / 2)))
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
            ev = dict(hora=dt.datetime.fromtimestamp(filas[i]["t"], TZ).strftime("%H:%M"), de=round(a), a=round(b), ms2=round(abs(g), 1), _i=i,
                      lugar=lugar_cerca(filas[i]["lat"], filas[i]["lon"]) if filas[i]["lat"] else "?",
                      pendiente_grados=pendiente_dem(filas, i))
            if g <= -3.5: frenadas.append(ev); i += 8; continue
            if g >= 3.0: acel.append(ev); i += 8; continue
        i += 1
    # Exceso sobre el límite (≥ 10 km/h por encima, en segundos)
    exceso = [(vel[i], f["lim"]) for i, f in enumerate(filas) if vel[i] is not None and f["lim"] and vel[i] >= f["lim"] + 10]
    vmax = max((x for x in vel if x is not None), default=None)
    def curva(i, antes=20, despues=12):
        """Velocidad segundo a segundo alrededor de i: [[segundos relativos, km/h], …] (para el dibujo del resumen)."""
        return [[round(filas[j]["t"] - filas[i]["t"]), round(vel[j], 1)] for j in range(max(0, i - antes), min(len(filas), i + despues + 1)) if vel[j] is not None]
    for e in frenadas + acel:
        f = filas[e["_i"]]; e["_lat"], e["_lon"], e["_curva"] = f["lat"], f["lon"], curva(e["_i"])
    peor = max(((vel[i] - f["lim"], i) for i, f in enumerate(filas) if vel[i] is not None and f["lim"] and vel[i] >= f["lim"] + 10), default=None)
    exceso_dib = None
    if peor:
        i0 = peor[1]; f = filas[i0]
        exceso_dib = dict(_lat=f["lat"], _lon=f["lon"], hora=dt.datetime.fromtimestamp(f["t"], TZ).strftime("%H:%M"),
                          lugar=lugar_cerca(f["lat"], f["lon"]) if f["lat"] else "?", _curva=curva(i0, 40, 40),
                          _limite=[[round(filas[j]["t"] - f["t"]), filas[j]["lim"]] for j in range(max(0, i0 - 40), min(len(filas), i0 + 41)) if filas[j]["lim"]])
    cuestas = cuestas_de(filas, vel)
    ruta, ult = [], None
    for f in filas:                                   # un punto cada ~80 m
        if f["lat"] is None: continue
        if ult is None or abs(f["lat"] - ult[0]) + abs(f["lon"] - ult[1]) > 0.0008: ruta.append([round(f["lat"], 5), round(f["lon"], 5)]); ult = (f["lat"], f["lon"])
    socs = [f["soc"] for f in filas if f["soc"] is not None]
    reg = [f["reg"] for f in filas if f["reg"] is not None]
    t0, t1 = filas[0]["t"], filas[-1]["t"]
    p0 = next(((f["lat"], f["lon"]) for f in filas if f["lat"]), None); p1 = next(((f["lat"], f["lon"]) for f in reversed(filas) if f["lat"]), None)
    return dict(
        fecha=DIAS[dt.datetime.fromtimestamp(t0, TZ).weekday()] + dt.datetime.fromtimestamp(t0, TZ).strftime(" %d-%m-%Y %H:%M"),
        **dict(zip(("desde", "hasta"), lugares(p0, p1))),
        km=round(km, 1), minutos=round((t1 - t0) / 60), vel_max=round(vmax) if vmax else None,
        vel_media_andando=round(sum(x for x in vel if x and x > 5) / max(1, sum(1 for x in vel if x and x > 5))),
        frenadas_bruscas=frenadas[:6], n_frenadas=len(frenadas), aceleraciones_bruscas=acel[:6], n_aceleraciones=len(acel),
        segundos_sobre_limite_mas_10=len(exceso), peor_exceso=max((round(v - l) for v, l in exceso), default=0),
        bateria_pct=(socs[0], socs[-1]) if socs else None,
        segundos_regenerando=sum(1 for r in reg if r > 3), segundos_con_anillo=len(reg),
        regen_kwh=recuperado_kwh(filas, vel),
        crucero_pct=round(100 * sum(1 for f in filas if f["cru"]) / len(filas)),
        _ruta=ruta, _exceso=exceso_dib, _t0=t0, _km_t=km_t + [[round(filas[-1]["t"]), round(km, 2)]], **cuestas)

def publico(h):
    """Sin las claves internas (ruta, curvas, posiciones): lo que ve la IA y lo que queda en la nota."""
    if isinstance(h, dict): return {k: publico(v) for k, v in h.items() if not k.startswith("_")}
    if isinstance(h, list): return [publico(x) for x in h]
    return h

# ------------------------------------------------------------------ 4. La IA escribe la nota
def habilidad(h):
    """(habilidad, momento, foco para dibujar) elegidos por reglas: la IA solo redacta."""
    def ev(e, que):
        pend = f", en una pendiente de {abs(e['pendiente_grados']):.0f}° {'de subida' if e['pendiente_grados'] > 0 else 'de bajada'}" if e.get("pendiente_grados") and abs(e["pendiente_grados"]) >= 1 else ""
        return f"a las {e['hora']} en {e['lugar']}, {que} de {e['de']} a {e['a']} km/h en 2 segundos{pend}"
    if h["frenadas_bruscas"]:
        e = max(h["frenadas_bruscas"], key=lambda x: x["ms2"])
        return "anticipar las detenciones soltando antes el acelerador para que la regeneración frene suave", ev(e, "frenaste"), dict(e, tipo="frenada")
    if h["segundos_sobre_limite_mas_10"] >= 60:
        return "mantener la velocidad bajo el límite (el control crucero ayuda)", f"llegaste a ir {h['peor_exceso']} km/h sobre el límite", dict(h.get("_exceso") or {}, tipo="exceso", de=h["peor_exceso"])
    if h["aceleraciones_bruscas"]:
        e = max(h["aceleraciones_bruscas"], key=lambda x: x["ms2"])
        return "acelerar progresivo, que gasta menos batería", ev(e, "aceleraste"), dict(e, tipo="aceleracion")
    return "seguir así: manejo parejo; probar el crucero en tramos largos", "todo el viaje", dict(tipo="ninguno")

# ------------------------------------------------------------------ Contexto extra de cada viaje (lo que se deduce de lo que ya hay)
CLIMA = os.path.join(A, "clima_cache.json")
_CODIGOS = {0: "despejado", 1: "casi despejado", 2: "parcialmente nublado", 3: "nublado", 45: "con niebla", 48: "con niebla", 51: "con llovizna",
            53: "con llovizna", 55: "con llovizna", 61: "con lluvia débil", 63: "con lluvia", 65: "con lluvia fuerte", 80: "con chubascos",
            81: "con chubascos", 82: "con chubascos fuertes", 95: "con tormenta"}

def clima(lat, lon, t):
    """Clima de esa hora (Open-Meteo); solo se manda la zona redondeada a ~10 km. Caché por zona y día."""
    c = json.load(open(CLIMA)) if os.path.exists(CLIMA) else {}
    la, lo = round(lat, 1), round(lon, 1); dia = dt.datetime.fromtimestamp(t, TZ).strftime("%Y-%m-%d")
    k = f"{la},{lo},{dia}"
    if k not in c:
        q = urllib.parse.urlencode(dict(latitude=la, longitude=lo, start_date=dia, end_date=dia, timezone="America/Santiago",
                                        hourly="temperature_2m,precipitation,wind_speed_10m,weather_code"))
        r = json.loads(urllib.request.urlopen(urllib.request.Request("https://api.open-meteo.com/v1/forecast?" + q, headers={"User-Agent": "thecat-copiloto/1.0"}), timeout=20).read())
        c[k] = r["hourly"]; json.dump(c, open(CLIMA, "w"))
    hr = c[k]; i = min(23, dt.datetime.fromtimestamp(t, TZ).hour)
    return dict(temp=hr["temperature_2m"][i], lluvia=hr["precipitation"][i], viento=hr["wind_speed_10m"][i], codigo=hr["weather_code"][i])

CARGADORES = os.path.join(A, "cargadores_cache.json")

def cargadores_cerca(lat, lon, radio=500):
    """Cargadores públicos a menos de [radio] m (OpenStreetMap, amenity=charging_station). Caché por punto (~100 m)."""
    c = json.load(open(CARGADORES)) if os.path.exists(CARGADORES) else {}
    k = f"{round(lat, 3)},{round(lon, 3)},{radio}"
    if k not in c:
        q = f'[out:json][timeout:25];nwr["amenity"="charging_station"](around:{radio},{round(lat, 4)},{round(lon, 4)});out center tags;'
        r = None
        for url in ("https://overpass-api.de/api/interpreter", "https://maps.mail.ru/osm/tools/overpass/api/interpreter"):
            try:
                r = json.loads(urllib.request.urlopen(urllib.request.Request(url + "?" + urllib.parse.urlencode({"data": q}),
                                                                             headers={"User-Agent": "thecat-copiloto/1.0"}), timeout=60).read()); break
            except Exception: time.sleep(2)
        if r is None: return None                         # sin respuesta: no se sabe (no se guarda)
        out = []
        for e in r.get("elements", []):
            t = e.get("tags", {}); la = e.get("lat") or e.get("center", {}).get("lat"); lo = e.get("lon") or e.get("center", {}).get("lon")
            if la is None: continue
            nombre = t.get("name") or t.get("operator") or t.get("brand") or t.get("network") or "un cargador"
            out.append(dict(nombre=nombre, lat=la, lon=lo, m=round(math.dist((la, lo * math.cos(math.radians(la))), (lat, lon * math.cos(math.radians(lat)))) * 111000)))
        c[k] = sorted(out, key=lambda x: x["m"]); json.dump(c, open(CARGADORES, "w"), ensure_ascii=False)
        time.sleep(1)
    return c[k]

def pendiente_dem(filas, i, tramo_m=40):
    """Pendiente del terreno (grados) en filas[i], con la altura del DEM ±tramo_m por el camino GPS. 16-dic: antes se usaba la
    pendiente del Moto, pero en una frenada o aceleración brusca el acelerómetro confunde la desaceleración con inclinación
    (3,5 m/s² ≈ 20°: salía "pendiente de 14°" en la Ruta 68). None si no hay GPS o DEM."""
    def punto(paso):
        d, j, prev = 0.0, i, None
        while 0 <= j < len(filas):
            f = filas[j]
            if f["lat"] is not None and f["lon"] is not None:
                if prev: d += 6371000 * math.hypot(math.radians(f["lat"] - prev[0]), math.radians(f["lon"] - prev[1]) * math.cos(math.radians(f["lat"])))
                prev = (f["lat"], f["lon"])
                if d >= tramo_m: return f, d
            j += paso
        return None, d
    if filas[i]["lat"] is None: return None
    (a, da), (b, db) = punto(-1), punto(1)
    if not a or not b: return None
    ha, hb = altura_dem(a["lat"], a["lon"]), altura_dem(b["lat"], b["lon"])
    if ha is None or hb is None: return None
    return round(math.degrees(math.atan((hb - ha) / (da + db))), 1)


def altura_sol(lat, lon, t):
    """Grados del sol sobre el horizonte (fórmula aproximada, suficiente para saber si era de día)."""
    d = dt.datetime.fromtimestamp(t, dt.timezone.utc); n = d.timetuple().tm_yday
    decl = math.radians(-23.44 * math.cos(math.radians(360 / 365 * (n + 10))))
    hora_solar = d.hour + d.minute / 60 + lon / 15
    h = math.radians(15 * (hora_solar - 12)); la = math.radians(lat)
    return math.degrees(math.asin(math.sin(la) * math.sin(decl) + math.cos(la) * math.cos(decl) * math.cos(h)))

def tablero_sidekick(t0, t1):
    """Batería y odómetro que el Sidekick leyó del tablero durante el viaje (carpetas AAAAMMDD_HHMMSS/lecturas.csv)."""
    bat, odo = [], []
    for c in sorted(os.listdir(A)):
        f = os.path.join(A, c, "lecturas.csv")
        if not re.fullmatch(r"\d{8}_\d{6}", c) or not os.path.exists(f): continue
        ini = dt.datetime.strptime(c, "%Y%m%d_%H%M%S").replace(tzinfo=TZ).timestamp()
        if ini > t1 or ini < t0 - 6 * 3600: continue
        for r in csv.DictReader(open(f)):
            t = int(r["t_ms"]) / 1000
            if t0 - 60 <= t <= t1 + 60:
                if num(r.get("bateria_pct")): bat.append((t, num(r["bateria_pct"])))
                if num(r.get("odo_km")): odo.append(num(r["odo_km"]))
    # 16-dic: una lectura suelta mal leída ("9" por "69") se descarta: a más de 5 % de la mediana de sus vecinas (±5)
    ok = [(t, b) for i, (t, b) in enumerate(bat)
          if abs(b - sorted(o for _, o in bat[max(0, i - 5):i + 6])[len(bat[max(0, i - 5):i + 6]) // 2]) <= 5]
    tablero_sidekick.horas = (ok[0][0], ok[-1][0]) if len(ok) >= 2 else None
    return (ok[0][1], ok[-1][1]) if len(ok) >= 2 else None, (odo[0], odo[-1]) if odo else None

def contexto(h):
    """Frases de contexto para la nota: clima, de día o de noche, batería y consumo, la misma ruta otras veces, carga previa."""
    out = []; t0 = h["_t0"]; t1 = t0 + h["minutos"] * 60
    ru = h.get("_ruta") or []
    if ru:
        la, lo = ru[len(ru) // 2][:2]
        try:
            c = clima(la, lo, t0)
            if c["temp"] is None: raise ValueError("sin dato de clima para esa hora")
            c["lluvia"] = c["lluvia"] or 0; c["viento"] = c["viento"] or 0
            out.append(f"Clima: {round(c['temp'])} °C, {_CODIGOS.get(c['codigo'], 'tiempo variable')}" + (f", {c['lluvia']} mm de lluvia en esa hora" if c["lluvia"] >= 0.2 else "")
                       + (f", viento de {round(c['viento'])} km/h" if c["viento"] >= 25 else "") + ".")
        except Exception as e: log(f"clima: {e}")
        s0, s1 = altura_sol(la, lo, t0), altura_sol(la, lo, t1)
        if s0 < -6 and s1 < -6: out.append("Fue un viaje de noche.")
        elif s0 >= 0 > s1: out.append("Saliste de día y te pilló la noche.")
        elif s0 < 0 <= s1: out.append("Saliste antes del amanecer y llegaste de día.")
    # 16-dic: el % se divide por los km recorridos ENTRE la primera y la última lectura del tablero (el Sidekick a veces
    # empieza a leer minutos después de salir: el 15-dic, 5 % en 29 km daba 5,2 kWh/100 km, pero esos 5 % eran de ~20 km)
    bat, odo = tablero_sidekick(t0, t1)
    horas = getattr(tablero_sidekick, "horas", None)
    if bat: h["bateria_pct"] = list(bat)
    km_l = h["km"]
    if bat and horas and h.get("_km_t"):
        def km_en(t): return min(h["_km_t"], key=lambda p: abs(p[0] - t))[1]
        km_l = km_en(horas[1]) - km_en(horas[0])
    if bat and bat[0] - bat[1] >= 3 and km_l >= 5:
        import periodos as P
        k = (bat[0] - bat[1]) / 100 * P.NOMINAL_KWH / km_l * 100
        # desnivel neto del tramo medido (perfil [km, altura]): una bajada larga baja el consumo sin mérito del manejo
        des = ""
        pf = h.get("_perfil") or []
        if pf and horas and h.get("_km_t"):
            esc = pf[-1][0] / max(h["km"], 0.1)              # el perfil mide km a su manera (integra la pendiente): escalar
            def alt(km): return min(pf, key=lambda p: abs(p[0] - km * esc))[1]
            d = alt(km_en(horas[1])) - alt(km_en(horas[0]))
            if abs(d) >= 80: des = f"; ojo: en ese tramo {'bajaste' if d < 0 else 'subiste'} {abs(d):.0f} m en total, eso explica buena parte del consumo"
        out.append(f"Consumo del viaje: {k:.1f} kWh cada 100 km (gastaste {bat[0] - bat[1]:.0f} % de batería"
                   f"{f' en los {km_l:.0f} km entre lecturas del tablero' if km_l < h['km'] - 2 else ''}{des}).")
    try:
        if ru:
            prev = None
            for f in os.listdir(ANALISIS):
                if not f.endswith(".json"): continue
                try: o = json.load(open(os.path.join(ANALISIS, f)))
                except Exception: continue
                if o and o.get("_ruta") and o.get("_t0", 0) < t0 and (not prev or o["_t0"] > prev["_t0"]): prev = o
            if prev:
                fin_prev = prev["_t0"] + prev["minutos"] * 60; espera = (t0 - fin_prev) / 60
                p0 = ru[0][:2]; p1 = prev["_ruta"][-1][:2]
                if 20 <= espera <= 600 and math.dist(p0, p1) < 0.003:
                    cs = cargadores_cerca(*p0, radio=150)
                    if cs: out.append(f"Antes de salir el auto estuvo {round(espera)} min junto a {cs[0]['nombre']}: probablemente cargando.")
    except Exception as e: log(f"carga previa (cargadores): {e}")
    otros = []
    for f in os.listdir(ANALISIS):
        if f.endswith(".json") and f != f"viaje_{dt.datetime.fromtimestamp(t0, TZ):%Y%m%d_%H%M}.json":
            try: o = json.load(open(os.path.join(ANALISIS, f)))
            except Exception: continue
            if o and {o.get("desde"), o.get("hasta")} == {h["desde"], h["hasta"]} and o["desde"] != o["hasta"] and o.get("_t0", 0) < t0: otros.append(o)
    if len(otros) >= 2:
        ms = sorted(o["minutos"] for o in otros); prom = sum(ms) / len(ms)
        txt = f"Ruta conocida: es la vez número {len(otros) + 1} entre {h['desde']} y {h['hasta']}; antes tardaste en promedio {round(prom)} min"
        if h["minutos"] < ms[0]: txt += ", y esta vez fue la más rápida"
        elif h["minutos"] > ms[-1]: txt += ", y esta vez fue la más lenta"
        out.append(txt + ".")
    try:
        import periodos as P
        cs = [c for c in P.cargas(dt.datetime.fromtimestamp(t0 - 12 * 3600, TZ), dt.datetime.fromtimestamp(t0, TZ)) if c.get("kwh")]
        if cs: out.append(f"Antes de salir cargaste {round(sum(c['kwh'] for c in cs), 1)} kWh.")
    except Exception as e: log(f"cargas previas: {e}")
    h["_extra"] = out
    return h

def hechos_texto(h):
    """Los datos en frases simples y la habilidad elegida por reglas (la IA solo redacta: no elige ni calcula)."""
    L = [h["_linea_dia"]] if h.get("_linea_dia") else [f"- Viaje: {h['fecha']}, de {h['desde']} a {h['hasta']}, {h['km']} km en {h['minutos']} min, velocidad media andando {h['vel_media_andando']} km/h, máxima {h['vel_max']} km/h."]
    if h.get("bateria_pct"): L.append(f"- Batería: de {h['bateria_pct'][0]:.0f} % a {h['bateria_pct'][1]:.0f} %.")
    L += [f"- {x}" for x in h.get("_extra") or []]
    if h.get("regen_kwh"): L.append(f"- Energía recuperada frenando y en bajadas (estimada): {fmt_kwh(h['regen_kwh'])} kWh. Decirla en kWh, nunca en porcentaje.")
    L.append(f"- Frenadas bruscas: {h['n_frenadas']}. Aceleraciones bruscas: {h['n_aceleraciones']}. Segundos a más de 10 km/h sobre el límite: {h['segundos_sobre_limite_mas_10']}.")
    for k, nom in (("subida", "Subida más empinada"), ("bajada", "Bajada más empinada")):
        c = h.get(k)
        if c: L.append(f"- {nom}: a las {c['hora']} en {c['lugar']}, {c['grados']}° según el sensor" + (f" ({c['grados_mapa']}° según el mapa)" if c.get('grados_mapa') is not None else "") + f" durante {c['largo_m']} m ({c['desnivel_m']} m de desnivel)"
                       + (f", a {c['vel']} km/h" if c.get("vel") else "") + ".")
    hab = habilidad(h)
    L.append(f"- Habilidad a mejorar: {hab[0]}. Momento: {hab[1]}.")
    return "\n".join(L)

def ia_viva():
    try: return b"ok" in urllib.request.urlopen(IA_URL + "/health", timeout=3).read()
    except Exception: return False

# Registro (17-dic, pedido del usuario: la IA local soltó un "che"): chileno correcto y cordial, no informal
REGISTRO = ("Habla en español de Chile correcto y cordial, no informal: nada de modismos de otros países (che, vos, tenés, "
            "boludo, re-, chévere, vale, tío) ni chilenismos vulgares o garabatos (weón, weá, cachai, po). ")

def chilenizar(t):
    """Red de seguridad para la IA local: quita los "che" y "vos" que se le escapen."""
    t = re.sub(r"(?i)(^|[.!?¡¿]\s*)che,?\s+(\w)", lambda m: m.group(1) + m.group(2).upper(), t)
    t = re.sub(r"(?i),?\s*\bche\b(?=[,.!?]|$)", "", t)
    for v, tu in (("mirá", "mira"), ("fijate", "fíjate"), ("tenés", "tienes"), ("sabés", "sabes"), ("podés", "puedes"),
                  ("querés", "quieres"), ("andás", "andas"), ("vas a ver", "vas a ver")):
        t = re.sub(rf"\b{v}\b", lambda m: tu.capitalize() if m.group(0)[0].isupper() else tu, t, flags=re.I)
    return re.sub(r"\bvos\b", "tú", t)

SISTEMA = ("Eres el copiloto de un auto eléctrico y escribes, después del viaje, una nota corta de manejo para el conductor. "
           "Tono: un amigo cálido, con humor suave, experto en mecánica y autos eléctricos; sin superlativos ni exclamaciones, y como máximo una comparación sencilla en toda la nota; español de Chile natural, tuteando, "
           "sin garabatos ni modismos forzados. " + REGISTRO + "Formato: 3 frases (4 si hay una cuesta que contar), sin saludo, título, emojis ni listas. "
           "Frase 1: el viaje en pocas palabras (aquí puede ir la única comparación, sencilla y que calce con los datos). Frase 2: algo que hiciste bien, con un número. "
           "Frase 3: la habilidad a mejorar, citando hora y lugar del momento indicado, con un consejo concreto. "
           "Si hay datos de subida o bajada empinada, agrega antes de la frase 3 una frase sobre la cuesta más brava "
           "(por ejemplo: 'esa subida costó', 'esa bajada dio susto'). "
           "Humor suave, nada de frases de manual. El auto es eléctrico: no tiene marchas ni motor a bencina. "
           "Hablas de lo que hizo el conductor (tú, hiciste, frenaste). Casi nunca uses primera persona: a lo más, y solo si el copiloto ayudó, un plural como 'hicimos' o 'logramos'; nunca 'yo' ni verbos en primera persona singular. "
           "Usa solo los datos entregados, con sus números tal cual; las pendientes van en grados. No exageres ni inventes: una batería sobre 20 % no está 'casi vacía', y no supongas lo que el conductor sintió o pensó. No hay datos de lo esperado ni de lo previsto: no digas que algo fue más largo, corto o caro de lo esperado.")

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

# 9-dic (elegido por el usuario: "versión 1" de la prueba): las notas las escribe Claude (Haiku 5.5, por la API), con el
# tono juguetón de antes; Claude no se pone superlativo, así que no hace falta prohibirlo. Si la API falla (sin créditos,
# sesión vencida, sin internet), se vuelve a Gemma en el PC con el tono sobrio de [SISTEMA].
CLAUDE_MODELO = "claude-haiku-5-5"
SISTEMA_CLAUDE = (SISTEMA
    .replace("Tono: un amigo cálido, con humor suave, experto en mecánica y autos eléctricos; sin superlativos ni exclamaciones, y como máximo una comparación sencilla en toda la nota; ",
             "Tono: un amigo que sabe de autos, cálido, con humor suave y una imagen ingeniosa; ")
    .replace("Frase 1: el viaje en pocas palabras (aquí puede ir la única comparación, sencilla y que calce con los datos).",
             "Frase 1: el viaje en una imagen o comparación creativa que calce con los datos.")
    .replace("(por ejemplo: 'esa subida costó', 'esa bajada dio susto'). Humor suave, nada de frases de manual.",
             "con imaginación (por ejemplo: 'esa subida costó', 'esa bajada dio susto', comparaciones con Valparaíso, ascensores o montañas rusas). "
             "Sé creativo y juguetón: imágenes inesperadas, nada de frases de manual."))
assert "juguetón" in SISTEMA_CLAUDE and "imagen ingeniosa" in SISTEMA_CLAUDE   # si alguien cambia SISTEMA, que se note aquí

_claude = None
def pedir_nota_claude(datos, sistema=None, ejemplos=True):
    """Nota con Claude por la API (usa la sesión de `ant auth login` del PC). Sin pensamiento: responde directo y cuesta ~4 veces menos."""
    global _claude
    import anthropic
    if _claude is None: _claude = anthropic.Anthropic(max_retries=2, timeout=60)
    msgs = []
    for d, n in (EJEMPLOS if ejemplos else []): msgs += [{"role": "user", "content": d}, {"role": "assistant", "content": n}]
    msgs.append({"role": "user", "content": datos})
    r = _claude.messages.create(model=CLAUDE_MODELO, max_tokens=600, system=sistema or SISTEMA_CLAUDE, messages=msgs,
                                thinking={"type": "disabled"})
    log(f"Claude: {r.usage.input_tokens} tokens de entrada, {r.usage.output_tokens} de salida")
    return "".join(b.text for b in r.content if b.type == "text").strip()

def destacados(hs, nombre):
    """Hechos destacados de un día o periodo (por reglas, con sus números): de aquí la IA elige qué contar."""
    L = []
    nombre = "de la semana" if nombre == "semana" else f"del {nombre}"   # "del día", "de la semana", "del mes", "del año"
    if len(hs) > 1:
        lg = max(hs, key=lambda h: h["km"])
        L.append(f"Viaje más largo {nombre}: {lg['fecha']}, de {lg['desde']} a {lg['hasta']}, {lg['km']} km en {lg['minutos']} min.")
    for k, nom in (("subida", "Subida más empinada"), ("bajada", "Bajada más empinada")):
        cand = [h for h in hs if h.get(k)]
        if cand:
            h = max(cand, key=lambda h: h[k]["grados"]); c = h[k]
            L.append(f"{nom} {nombre}: {c['grados']}° durante {c['largo_m']} m en {c['lugar']}" + (f" ({h['fecha']})" if len(hs) > 1 else "") + ".")
    # (sin velocidad máxima: no se celebra ir rápido; los excesos ya tienen su propio tema)
    limpios = [h for h in hs if h["km"] >= 5 and not h["n_frenadas"] and not h["n_aceleraciones"]]
    if limpios and len(hs) > 1:
        h = max(limpios, key=lambda h: h["km"])
        L.append(f"Viaje más parejo {nombre}: {h['km']} km de {h['desde']} a {h['hasta']} sin ninguna frenada ni aceleración brusca"
                 + (f" ({len(limpios)} viajes así en total)" if len(limpios) > 1 else "") + ".")
    rg = [h for h in hs if h.get("regen_kwh")]
    if rg and len(hs) > 1:
        h = max(rg, key=lambda h: h["regen_kwh"])
        L.append(f"Viaje con más energía recuperada {nombre}: {fmt_kwh(h['regen_kwh'])} kWh, de {h['desde']} a {h['hasta']}.")
    return L

SISTEMA_DIA = (SISTEMA_CLAUDE
    .replace("escribes, después del viaje, una nota corta de manejo para el conductor.",
             "escribes, al final del día, el resumen de todos los viajes del día para el conductor.")
    .replace("Frase 1: el viaje en una imagen o comparación creativa que calce con los datos. Frase 2: algo que hiciste bien, con un número. ",
             "No cuentes viaje por viaje: resume el día. Frase 1: el día completo en una imagen o comparación creativa que calce con los datos "
             "(cuántos viajes y kilómetros). Frase 2: el hecho más destacado del día, elegido de la lista de hechos destacados, con su número. ")
    .replace("Formato: 3 frases (4 si hay una cuesta que contar)",
             "Formato: exactamente 3 frases de 25 palabras como máximo cada una (el resumen no dura más que el relato de un viaje)")
    .replace("Si hay datos de subida o bajada empinada, agrega antes de la frase 3 una frase sobre la cuesta más brava con imaginación",
             "Las cuestas solo entran si son el hecho destacado elegido"))
assert "No cuentes viaje por viaje" in SISTEMA_DIA and "exactamente 3 frases" in SISTEMA_DIA

def nota_dia(d, hs):
    """Resumen de un día con varios viajes (Claude); si Claude no está, la nota de siempre."""
    datos = hechos_texto(d)
    dest = destacados(hs, "día")
    if dest: datos += "\n- Hechos destacados del día:\n" + "\n".join(f"  - {x}" for x in dest)
    try:
        r_ = None
        for intento in range(3):
            r_ = pedir_nota_claude(datos, SISTEMA_DIA, ejemplos=False)
            if nota_valida(r_) and cifras_ok(r_, datos) and lugares_ok(r_, datos): return r_
            log(f"resumen del día de Claude descartado ({intento + 1}): {r_[:60]}…")
        if r_: return r_
    except Exception as e:
        log(f"Claude no disponible para el resumen del día ({type(e).__name__}): lo escribe Gemma")
    return nota_gemma(d)

def pedir_nota(datos):
    msgs = [{"role": "system", "content": SISTEMA}]
    for d, n in EJEMPLOS: msgs += [{"role": "user", "content": d}, {"role": "assistant", "content": n}]
    msgs.append({"role": "user", "content": datos})
    r = json.loads(urllib.request.urlopen(urllib.request.Request(IA_URL + "/v1/chat/completions",
        json.dumps({"model": "gemma3-4b", "messages": msgs, "max_tokens": 320, "temperature": 0.8, "top_p": 0.92}).encode(),
        {"Content-Type": "application/json"}), timeout=1800).read())
    return r["choices"][0]["message"]["content"].strip()

def cifras_ok(t, datos):
    """Cada número de la nota tiene que estar en los datos (8-dic: escribió "73 minutos" para un viaje de 208)."""
    U = r"\s*(min|km/h|kilómetros por hora|km|kilómetros|%|por ciento|°|grados)?"
    def norm(u): return {"kilómetros por hora": "km/h", "kilómetros": "km", "por ciento": "%", "grados": "°", "minutos": "min"}.get(u, u)
    def nums(x): return [(float(n.replace(",", ".")), norm(u or "")) for n, u in re.findall(r"(\d+(?:[.,]\d+)?)" + U, x.replace("minutos", "min"))]
    def pesos(x): return [int(re.sub(r"[.,\s]", "", m)) for m in re.findall(r"\$\s?(\d{1,3}(?:[.,\s]\d{3})+|\d+)", x)]
    pv = pesos(datos)
    malos = [(n, "$") for n in pesos(t) if not any(abs(n - v) <= max(1, v * 0.03) for v in pv)]     # montos: tal cual o redondeados (±3 %)
    t = re.sub(r"\$\s?[\d.,]+", "", t); datos = re.sub(r"\$\s?[\d.,]+", "", datos)
    validos = nums(datos)
    def cerca(n, v): return abs(n - v) <= 0.5 or abs(n - round(v)) < 0.01
    malos += [(n, u) for n, u in nums(t) if n > 2 and not any(cerca(n, v) and (not u or not w or u == w) for v, w in validos)]
    if malos: log(f"nota con cifras que no están en los datos: {malos}")
    return not malos

def estilo_ok(t):
    """Sin muletillas ni plural que se apropie de lo que hizo el conductor ('pagamos'), ni comparaciones inventadas."""
    if re.search(r"campe[oó]n|cariño|mi amor|amigo mío|vuelta al mundo|veces la distancia|\b(dos|tres|cuatro|cinco|seis|siete|ocho|nueve|diez|\d+) veces\b", t, re.I): return False
    if re.search(r"\b(pagamos|consumimos|gastamos|recorrimos|rompimos|ahorramos|cargamos|frenamos|manejamos|estuvimos|seguimos|hemos|podemos|nos)\b", t, re.I): return False
    if re.search(r"\((peor|mejor|igual)", t, re.I): return False                          # copió la marca de los datos
    if re.search(r"de lo (planead|previst|esperad|pensad)|\bcambio de marcha|\bmarchas?\b", t, re.I): return False   # no hay datos de lo esperado; el auto no tiene marchas
    if re.search(r"\b\w+(ríamos|éramos|áramos|iéramos)\b", t, re.I): return False        # "habríamos gastado", "si hubiéramos…"
    return True

CONOCIDOS = {"chile", "valparaíso", "santiago", "the", "cat", "jac", "sidekick", "moto"}

def lugares_ok(t, datos):
    """Nombres propios (con mayúscula a mitad de frase) que no aparecen en los datos = comparaciones inventadas."""
    for frase in re.split(r"[.!?:;\n¡¿\"«»()]+", t):   # la primera palabra de cada frase va con mayúscula por gramática
        for w in re.findall(r"\b([A-ZÁÉÍÓÚÑ][a-záéíóúñ]+)", frase.strip())[0 if not re.match(r"^[A-ZÁÉÍÓÚÑ]", frase.strip()) else 1:]:
          if w.lower() not in CONOCIDOS and w not in datos:
              log(f"nota con un nombre que no está en los datos: {w}"); return False
    return True

def nota_valida(t):
    """Descarta notas en primera persona, con saludo o fuera del largo pedido."""
    if not estilo_ok(t): return False
    if re.search(r"\b(logré|noté|me sorprendió|me gustó|yo|mi análisis|hola|¡ey)\b", t, re.I): return False
    frases = [f for f in re.split(r"(?<=[.!?])\s+", t) if len(f) > 3]
    return 2 <= len(frases) <= 5 and len(t) < 900

def nota_ia(hechos):
    datos = hechos_texto(hechos)
    try:
        r_ = None
        for intento in range(3):
            r_ = pedir_nota_claude(datos)
            if nota_valida(r_) and cifras_ok(r_, datos) and lugares_ok(r_, datos): return r_
            log(f"nota de Claude descartada ({intento + 1}): {r_[:60]}…")
        if r_: return r_
    except Exception as e:
        log(f"Claude no disponible ({type(e).__name__}: {str(e)[:120]}): la nota la escribe Gemma")
    return nota_gemma(hechos)

def nota_gemma(hechos):
    if CASA: raise RuntimeError("en la casa no hay IA local: la nota queda para el PC")
    prendida_por_mi = None
    if not ia_viva():
        prendida_por_mi = subprocess.Popen([IA_INICIO], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        for _ in range(90):
            if ia_viva(): break
            time.sleep(2)
    try:
        r_ = None
        datos = hechos_texto(hechos)
        for intento in range(4):                       # el modelo es chico: si se sale del formato o inventa cifras, otra vez
            r_ = pedir_nota(datos)
            if nota_valida(r_) and cifras_ok(r_, datos) and lugares_ok(r_, datos): return r_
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

def notas(solo=None, maximo=3):
    """Notas y guiones de los viajes que faltan: primero los más nuevos; a lo más [maximo] por pasada (la IA es lenta),
    así los viajes antiguos se van completando solos de a poco."""
    hechas = 0; dias = set()
    for k in [k for k, v in estado["notas"].items() if v == "anterior" or (v == "corto" and not estado.get("breve_v1"))]: del estado["notas"][k]
    estado["breve_v1"] = True                           # los cortos se revisan una vez más: ahora tienen resumen breve
    for fn in sorted(os.listdir(os.path.join(A, "moto")), reverse=True):
        if not solo and hechas >= maximo: break
        if not fn.startswith("viaje_") or (solo and fn != solo) or (not solo and fn in estado["notas"]): continue
        p = os.path.join(A, "moto", fn)
        if not solo and time.time() - os.path.getmtime(p) < 600: continue           # puede seguir grabándose (el Moto abre otro archivo tras 10 min sin filas)
        h = analizar(p)
        if h:
            try: contexto(h)
            except Exception as e: log(f"contexto {fn}: {e}")
        if not h:
            try: bb = base_csv(p); hecho = resumen_breve(fn[:-4], bb) if bb else None
            except Exception as e: log(f"resumen breve {fn}: {e}"); hecho = None
            estado["notas"][fn] = "breve" if hecho else "corto"; guardar(); continue
        json.dump(h, open(os.path.join(ANALISIS, fn.replace(".csv", ".json")), "w"), ensure_ascii=False)
        if SOMBRA:
            estado["notas"][fn] = "sombra"; guardar(); hechas += 1; log(f"análisis (sombra) de {fn}"); continue
        dias.add(fn[6:14])
        try: texto = nota_ia(h)
        except Exception as e: log(f"nota de {fn}: {e}"); break          # queda pendiente (la casa sin Claude: la escribe el PC)
        cab = f"=== {h['fecha']} · {h['desde']} → {h['hasta']} · {h['km']} km, {h['minutos']} min ==="
        open(os.path.join(NOTAS, fn.replace(".csv", ".txt")), "w").write(cab + "\n" + texto + "\n\nDatos: " + json.dumps(publico(h), ensure_ascii=False) + "\n")
        try: a_drive()
        except Exception as e: log(f"Drive: {e}")
        try: resumen_dia(fn[6:14], viaje=fn[:-4], texto=texto)
        except Exception as e: log(f"resumen del viaje {fn}: {e}")
        estado["notas"][fn] = dt.datetime.now().isoformat(timespec="minutes"); guardar(); hechas += 1
        log(f"nota de {fn}: {texto[:80]}…")
    for d in sorted(dias):
        try: resumen_dia(d)
        except Exception as e: log(f"resumen del {d}: {e}")
    return hechas

# ------------------------------------------------------------------ 5. Resumen del día: guion animado para el Moto
MESES = ["enero", "febrero", "marzo", "abril", "mayo", "junio", "julio", "agosto", "septiembre", "octubre", "noviembre", "diciembre"]

# Fondo de calles para el mapa del resumen (OpenStreetMap, en oscuro; las teselas quedan en caché)
TESELAS = os.path.join(A, "teselas")

def _merc(lat, lon, z):
    n = 256 * 2 ** z
    return (lon + 180) / 360 * n, (1 - math.log(math.tan(math.radians(lat)) + 1 / math.cos(math.radians(lat))) / math.pi) / 2 * n

def _desmerc(x, y, z):
    n = 256 * 2 ** z
    return math.degrees(math.atan(math.sinh(math.pi * (1 - 2 * y / n)))), x / n * 360 - 180

def _tesela(z, x, y):
    from PIL import Image
    f = os.path.join(TESELAS, str(z), str(x), f"{y}.png")
    if not os.path.exists(f):
        os.makedirs(os.path.dirname(f), exist_ok=True)
        r = urllib.request.urlopen(urllib.request.Request(f"https://tile.openstreetmap.org/{z}/{x}/{y}.png",
            headers={"User-Agent": "thecat-copiloto/1.0"}), timeout=30).read()
        open(f, "wb").write(r); time.sleep(0.2)
    return Image.open(f).convert("RGB")

def fondo_mapa(puntos, ancho, alto, salida, margen=0.12, zmax=17):
    """PNG de ancho×alto con las calles de la zona de [puntos] (proporción de la vista del Moto). Devuelve la caja
    [lat_sur, lon_oeste, lat_norte, lon_este] que cubre la imagen (Mercator), o None sin internet."""
    from PIL import Image, ImageOps, ImageEnhance
    la = [p[0] for p in puntos]; lo = [p[1] for p in puntos]
    for z in range(zmax, 2, -1):
        x0, y1 = _merc(min(la), min(lo), z); x1, y0 = _merc(max(la), max(lo), z)
        if (x1 - x0) * (1 + 2 * margen) <= ancho and (y1 - y0) * (1 + 2 * margen) <= alto: break
    cx, cy = (x0 + x1) / 2, (y0 + y1) / 2
    px0, py0 = cx - ancho / 2, cy - alto / 2
    img = Image.new("RGB", (ancho, alto))
    try:
        for tx in range(int(px0 // 256), int((px0 + ancho) // 256) + 1):
            for ty in range(int(py0 // 256), int((py0 + alto) // 256) + 1):
                img.paste(_tesela(z, tx % 2 ** z, ty), (int(tx * 256 - px0), int(ty * 256 - py0)))
    except Exception as e:
        log(f"mapa del resumen sin calles: {e}"); return None
    # Modo oscuro: invertido, casi sin color y apagado (la ruta azul y los puntos resaltan encima)
    img = ImageEnhance.Brightness(ImageEnhance.Color(ImageOps.invert(img)).enhance(0.15)).enhance(0.55)
    img.save(salida, optimize=True)
    sur, oeste = _desmerc(px0, py0 + alto, z); norte, este = _desmerc(px0 + ancho, py0, z)
    return [round(sur, 6), round(oeste, 6), round(norte, 6), round(este, 6)]

def juntar_dia(hs):
    """Los viajes de un día como si fueran uno (mismas claves que analizar), para reutilizar las reglas y el texto."""
    km = round(sum(h["km"] for h in hs), 1); mins = sum(h["minutos"] for h in hs)
    socs = [h["bateria_pct"] for h in hs if h.get("bateria_pct")]
    sin_carga = all(b[0] <= a[1] + 1 for a, b in zip(socs, socs[1:]))
    d = dict(km=km, minutos=mins, vel_max=max((h["vel_max"] or 0) for h in hs),
             vel_media_andando=round(sum(h["vel_media_andando"] * h["minutos"] for h in hs) / max(1, mins)),
             frenadas_bruscas=sum((h["frenadas_bruscas"] for h in hs), []), n_frenadas=sum(h["n_frenadas"] for h in hs),
             aceleraciones_bruscas=sum((h["aceleraciones_bruscas"] for h in hs), []), n_aceleraciones=sum(h["n_aceleraciones"] for h in hs),
             segundos_sobre_limite_mas_10=sum(h["segundos_sobre_limite_mas_10"] for h in hs), peor_exceso=max(h["peor_exceso"] for h in hs),
             bateria_pct=(socs[0][0], socs[-1][1]) if socs and sin_carga else None,
             gasto_pct=round(sum(max(0, b[0] - b[1]) for b in socs)),
             segundos_regenerando=sum(h["segundos_regenerando"] for h in hs), segundos_con_anillo=sum(h["segundos_con_anillo"] for h in hs),
             regen_kwh=round(sum(h.get("regen_kwh") or 0 for h in hs), 2) if any(h.get("regen_kwh") for h in hs) else None,
             _exceso=max((h for h in hs if h.get("_exceso")), key=lambda h: h["peor_exceso"], default={}).get("_exceso"))
    for k in ("subida", "bajada"):
        cand = [h for h in hs if h.get(k)]
        if cand:
            hh = max(cand, key=lambda h: h[k]["grados"]); d[k] = hh[k]
            if k == "subida" or "_perfil" not in d: d["_perfil"] = hh.get("_perfil")
    t0 = dt.datetime.fromtimestamp(hs[0]["_t0"], TZ)
    d["titulo"] = f"{DIAS[t0.weekday()].capitalize()} {t0.day} de {MESES[t0.month - 1]}"
    tramos = "; ".join(f"{h['desde']} → {h['hasta']}" for h in hs)
    n = len(hs)
    d["_linea_dia"] = (f"- Día: {d['titulo'].lower()}, {n} viaje{'s' if n > 1 else ''} ({tramos}), {km} km en {mins} min en total, "
                       f"velocidad media andando {d['vel_media_andando']} km/h, máxima {d['vel_max']} km/h.")
    return d

# Entrada y salida del resumen: frases por reglas (nunca inventan datos), al azar entre las que calzan con el día y sin
# repetir las últimas usadas.
def _horas(mins):
    return f"{mins} minutos" if mins < 60 else (f"una hora y {mins - 60} minutos" if mins < 120 else f"{mins // 60} horas y {mins % 60} minutos")

MANT = os.path.expanduser("~/.config/thecat/mantenciones.json")

def mantencion_pendiente():
    """La mantención más próxima según el odómetro (~/.config/thecat/mantenciones.json: nombre, cada_km, ultimo_km).
    Solo las que tienen su último km anotado; devuelve una frase si faltan ≤ 500 km o ya pasó."""
    if not os.path.exists(MANT):
        json.dump([{"nombre": "la revisión de JAC", "cada_km": 10000, "ultimo_km": None},
                   {"nombre": "la rotación de neumáticos", "cada_km": 10000, "ultimo_km": None},
                   {"nombre": "revisar la batería de 12 V", "cada_km": 20000, "ultimo_km": None}], open(MANT, "w"), ensure_ascii=False, indent=1)
    odo = None
    for fn in sorted(os.listdir(os.path.join(A, "moto")), reverse=True)[:5]:
        for r in csv.DictReader(open(os.path.join(A, "moto", fn))):
            v = num(r.get("odometro_km"))
            if v: odo = max(odo or 0, v)
        if odo: break
    if not odo: return None
    prox = sorted((m["ultimo_km"] + m["cada_km"] - odo, m["nombre"]) for m in json.load(open(MANT)) if m.get("ultimo_km"))
    if not prox or prox[0][0] > 500: return None
    faltan, nombre = prox[0]
    return f"Ojo: ya toca {nombre}, te pasaste por {round(-faltan)} kilómetros." if faltan < 0 else f"Ojo: en {round(faltan)} kilómetros toca {nombre}."

def frases_borde(d, n, reg, foco, fin_hora, dia_sem):
    km = round(d["km"]); viajes = f"{n} viaje{'s' if n > 1 else ''}"; dia = d["titulo"].lower()
    finde = dia_sem in (5, 6); tranquilo = foco["tipo"] == "ninguno"
    hasta = d["bateria_pct"][1] if d.get("bateria_pct") else None
    entradas = [
        (True, f"Resumen del {dia}: {viajes}, {km} kilómetros. Vamos."),
        (True, f"Llegó la hora del resumen: {viajes} y {km} kilómetros este {DIAS[dia_sem]}."),
        (True, f"Repasemos tu {DIAS[dia_sem]}: {km} kilómetros en {_horas(d['minutos'])}."),
        (True, f"{km} kilómetros dan para una buena historia. Este es tu {DIAS[dia_sem]}."),
        (True, f"Ponte cómodo: aquí va cómo te fue al volante este {DIAS[dia_sem]}."),
        (finde, f"Un {DIAS[dia_sem]} con {km} kilómetros encima. Veamos cómo estuvo."),
        (km >= 100, f"Día de ruta larga: {km} kilómetros. Hay harto que contar."),
        (km < 15, f"Un día cortito, {km} kilómetros, pero igual hay algo que contar."),
        (n >= 3, f"Día movido: {viajes} y {km} kilómetros. Partamos."),
        (fin_hora >= 21, f"El último viaje terminó tarde, así que vamos directo al resumen: {km} kilómetros."),
    ]
    salidas = [
        (True, "Eso es todo por hoy. Nos vemos en el próximo viaje."),
        (True, "Hasta aquí el resumen. El auto queda listo para lo que venga."),
        (True, "Fin del resumen. Mañana seguimos sumando kilómetros."),
        (not tranquilo, "Fin del resumen. Para el próximo viaje, un solo foco: lo que vimos recién."),
        (tranquilo, "Un día sin sustos ni frenadas bruscas. Así da gusto."),
        (tranquilo, "Manejo parejo de principio a fin. Sigue así."),
        (reg is not None and reg >= 1, f"Y no olvides esos {fmt_kwh(reg)} kWh recuperados frenando y en bajadas: buen trabajo."),
        (hasta is not None, f"Resumen terminado. Quedaste con {round(hasta or 0)} por ciento de batería."),
        (fin_hora >= 20, "Eso fue todo. Que descanses."),
        (finde, "Fin del resumen. Que lo que queda del fin de semana sea tranquilo."),
    ]
    usadas = estado.setdefault("frases_usadas", [])
    def elegir(lista):
        ok = [t for c, t in lista if c]
        nuevas = [t for t in ok if t not in usadas[-8:]] or ok
        t = random.choice(nuevas); usadas.append(t); del usadas[:-20]
        return t
    return elegir(entradas), elegir(salidas)

def resumen_dia(dia, viaje=None, texto=None):
    """Junta los viajes del día (AAAAMMDD), la IA escribe la nota y se arma el guion que anima el Moto.
    Con [viaje] (viaje_AAAAMMDD_HHMM) y su [texto] ya escrito: el guion de ese viaje solo (botón en la lista de viajes)."""
    hs = []
    for f in sorted(os.listdir(ANALISIS)):
        if (f == f"{viaje}.json") if viaje else f.startswith(f"viaje_{dia}_"):
            h = json.load(open(os.path.join(ANALISIS, f)))
            if h: hs.append(h)
    if not hs: return
    d = juntar_dia(hs)
    d["_extra"] = list(dict.fromkeys(x for h in hs for x in (h.get("_extra") or []) if x.startswith(("Clima", "Fue un viaje", "Saliste"))))[:2] \
        if len(hs) > 1 else (hs[0].get("_extra") or [])
    if viaje:
        t = dt.datetime.fromtimestamp(hs[0]["_t0"], TZ)
        d["titulo"] = f"Viaje del {DIAS[t.weekday()]} {t.day} de {MESES[t.month - 1]}, {t:%H:%M}"
    texto = texto or (nota_dia(d, hs) if len(hs) > 1 else nota_ia(d))   # 9-dic: el día con varios viajes es un resumen con hechos destacados
    frases = [f.strip() for f in re.split(r"(?<=[.!?])\s+", texto) if len(f.strip()) > 3]
    _, _, foco = habilidad(d)
    foco = {k.lstrip("_"): v for k, v in foco.items() if k not in ("_i",)}
    reg = d.get("regen_kwh")        # 10-dic: kWh recuperados (antes % del tiempo con el anillo en verde)
    n = len(hs)
    t_ini = dt.datetime.fromtimestamp(hs[0]["_t0"], TZ)
    fin_hora = dt.datetime.fromtimestamp(hs[-1]["_t0"] + hs[-1]["minutos"] * 60, TZ).hour
    entrada, salida = frases_borde(d, n, reg, foco, fin_hora, t_ini.weekday())
    if viaje: entrada = random.choice([f"Resumen del viaje: {round(d['km'])} kilómetros en {_horas(d['minutos'])}.",
                                        f"Repasemos este viaje: de {hs[0]['desde'].split(',')[0]} a {hs[0]['hasta'].split(',')[0]}, {round(d['km'])} kilómetros.",
                                        f"Un viaje de {round(d['km'])} kilómetros. Veamos cómo estuvo."])
    escenas = [dict(texto=entrada, visual="intro")]
    # Cada frase con la imagen de lo que dice: el momento a mejorar (su hora) → foco; batería/regeneración → batería;
    # la primera → el mapa del día. Si la IA juntó todo en pocas frases, igual se ven las imágenes que correspondan.
    for i, f in enumerate(frases):
        if i > 0 and "°" not in f and re.search(r"recuper|regener|kwh|bater", f, re.I): vis = "bateria"   # "recuperaste 2 kWh … en bajadas"
        elif i > 0 and d.get("bajada") and re.search(r"bajada|baj[aó]|descen", f, re.I) and not (foco.get("hora", "@") in f): vis = "bajada"
        elif i > 0 and d.get("subida") and re.search(r"subida|cuesta|cerro|empinad|pendiente|trep|sub[ií]", f, re.I) and not (foco.get("hora", "@") in f): vis = "subida"
        elif foco["tipo"] != "ninguno" and (foco.get("hora", "@") in f or (i == len(frases) - 1 and i > 0)): vis = "foco"
        elif i > 0 and re.search(r"bater|regener|recuper|energ|%", f, re.I): vis = "bateria"
        else: vis = "mapa"
        escenas.append(dict(texto=f, visual=vis))
    try:
        m_ = mantencion_pendiente()
        if m_ and not viaje: salida = m_ + " " + salida
    except Exception as e: log(f"mantenciones: {e}")
    escenas.append(dict(texto=salida, visual="cierre"))
    clave = viaje or f"dia_{dia}"
    guion = dict(tipo="viaje" if viaje else "dia", clave=clave, inicio_ms=int(hs[0]["_t0"] * 1000),
                 fecha=f"{dia[:4]}-{dia[4:6]}-{dia[6:]}", titulo=d["titulo"], version=int(time.time()),
                 resumen=(f"{d['km']} km · " + (f"{d['minutos'] // 60} h {d['minutos'] % 60} min" if d['minutos'] >= 60 else f"{d['minutos']} min")) if viaje
                         else f"{'Un viaje' if n == 1 else f'{n} viajes'} · {d['km']} km · {d['minutos']} min",   # 9-dic: no "1 viaje" (se leía "uno viaje")
                 rutas=[h["_ruta"] for h in hs], lugares=[[h["desde"], h["hasta"]] for h in hs],
                 bateria=dict(desde=d["bateria_pct"][0] if d["bateria_pct"] else None, hasta=d["bateria_pct"][1] if d["bateria_pct"] else None,
                              gasto=d["gasto_pct"], regen_kwh=reg),
                 cuestas=dict(perfil=d.get("_perfil"), subida={k.lstrip("_"): v for k, v in (d.get("subida") or {}).items()} or None,
                              bajada={k.lstrip("_"): v for k, v in (d.get("bajada") or {}).items()} or None),
                 foco=foco, escenas=escenas, eventos_n=d["n_frenadas"] + d["n_aceleraciones"], regen_kwh=reg, km=d["km"], minutos=d["minutos"],
                 eventos=[dict(tipo=t, lat=e["_lat"], lon=e["_lon"], hora=e["hora"], de=e["de"], a=e["a"])
                          for t, k in (("frenada", "frenadas_bruscas"), ("aceleracion", "aceleraciones_bruscas"))
                          for e in d[k] if e.get("_lat") is not None])
    # Fondos de calles: el día completo (proporción de la vista, 360×290) y de cerca el momento a mejorar (360×122)
    fondos = {}
    todos = [q for h in hs for q in h["_ruta"]]
    if todos:
        caja = fondo_mapa(todos, 1080, 870, os.path.join(RESUMENES, f"{clave}_mapa.png"))
        if caja: fondos["mapa"] = dict(archivo=f"{clave}_mapa.png", caja=caja)
    if foco.get("lat") is not None:
        r = 0.004
        caja = fondo_mapa([(foco["lat"] - r, foco["lon"] - r), (foco["lat"] + r, foco["lon"] + r)], 1080, 366,
                          os.path.join(RESUMENES, f"{clave}_foco.png"), margen=0.0)
        if caja: fondos["foco"] = dict(archivo=f"{clave}_foco.png", caja=caja)
    guion["fondos"] = fondos
    out = os.path.join(RESUMENES, f"{clave}.json")
    json.dump(guion, open(out, "w"), ensure_ascii=False)
    guardar(); log(f"resumen del {dia} listo ({len(escenas)} escenas)")

def privados(moto):
    """Cargas y capacidad de la batería (datos de la app, con run-as; quedan solo en este PC: tienen la ubicación de la casa)."""
    d = os.path.join(A, "moto_privado", "cargas"); os.makedirs(d, exist_ok=True)
    pkg = "cl.faith.thecat.toolkit"
    for f in adb("shell", f"run-as {pkg} ls files/cargas", s=moto).split():
        if f.endswith(".json") and not os.path.exists(os.path.join(d, f)) or f.endswith(".json") and time.time() - os.path.getmtime(os.path.join(d, f)) < 86400:
            open(os.path.join(d, f), "w").write(adb("shell", f"run-as {pkg} cat files/cargas/{f}", s=moto))
    # Los viajes de la app (también la Cronología de Google), una vez al día, para armar los viajes largos
    if time.time() - estado.get("viajes_app_t", 0) > 20 * 3600:
        dv = os.path.join(A, "moto_privado"); os.makedirs(dv, exist_ok=True)
        tar = subprocess.run([ADB, "-s", moto, "exec-out", f"run-as {pkg} tar -cf - files/viajes"], capture_output=True, timeout=300).stdout
        if len(tar) > 10240:
            import io, tarfile
            tarfile.open(fileobj=io.BytesIO(tar)).extractall(dv, filter="data")
            estado["viajes_app_t"] = time.time(); guardar()
            try:
                import travesia
                n = travesia.automatico(os.path.join(dv, "files", "viajes"))
                if n: log(f"{n} viaje(s) largo(s) nuevo(s)")
            except Exception as e: log(f"viajes largos: {e}")
    cap = adb("shell", f"run-as {pkg} cat files/capacidad.json", s=moto)
    if cap.strip().startswith("["): open(os.path.join(A, "moto_privado", "capacidad.json"), "w").write(cap)
    # 15-dic: señal cruda de cada pasada por un resalto (tienen ubicación: quedan solo en este PC); se borran del Moto al bajarlas
    dr = os.path.join(A, "moto_privado", "resaltos_senal"); os.makedirs(dr, exist_ok=True)
    for f in adb("shell", f"run-as {pkg} ls files/resaltos_senal", s=moto).split():
        if not f.endswith(".csv.gz"): continue
        b = subprocess.run([ADB, "-s", moto, "exec-out", f"run-as {pkg} cat files/resaltos_senal/{f}"], capture_output=True, timeout=60).stdout
        if len(b) > 100 and b[:2] == b"\x1f\x8b":
            open(os.path.join(dr, f), "wb").write(b)
            adb("shell", f"run-as {pkg} rm files/resaltos_senal/{f}", s=moto)

def guiones_a_drive():
    """Cada guion nuevo o cambiado (viaje, día, semana, mes, año) a Drive: The Cat análisis/Guiones, con sus fondos de mapa."""
    hechos = estado.setdefault("guiones_drive", {})
    pend = []
    for f in sorted(os.listdir(RESUMENES)):
        if not f.endswith(".json"): continue
        g = json.load(open(os.path.join(RESUMENES, f)))
        if hechos.get(f) != g.get("version"): pend.append((f, g))
    if not pend: return
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    from drive_analisis import subir, listar, carpeta, papelera
    raiz = json.load(open(os.path.join(A, "drive_estado.json")))["raiz"]
    gid = estado.get("carpeta_guiones") or next((x["id"] for x in listar(raiz) if x.get("nombre") == "Guiones"), None) or carpeta("Guiones", raiz)
    estado["carpeta_guiones"] = gid
    ya = {x.get("nombre"): x["id"] for x in listar(gid)}
    for f, g in pend:
        try:
            for nombre, tipo in [(f, "application/json")] + [(fo["archivo"], "image/png") for fo in g.get("fondos", {}).values()]:
                if nombre in ya: papelera(ya[nombre])
                ya[nombre] = subir(os.path.join(RESUMENES, nombre), gid, nombre, tipo)
            hechos[f] = g.get("version"); guardar(); log(f"guion {f} en Drive")
        except Exception as e: log(f"guion {f} a Drive: {e}"); break

def tele_al_moto(moto):
    """9-dic: la tele la abre el Moto (Tele.kt): se le pasa una vez la IP y la llave del enlace con la tele LG (privadas,
    en la carpeta de la app; si el Moto ya tiene la suya, no se toca)."""
    f = os.path.expanduser("~/.config/thecat/tele.json")
    if estado.get("tele_en_moto") or not os.path.exists(f): return
    dest = "/sdcard/Android/data/cl.faith.thecat.toolkit/files/tele.json"
    if adb("shell", f"ls {dest} 2>/dev/null", s=moto).strip(): estado["tele_en_moto"] = True; guardar(); return
    r = subprocess.run([ADB, "-s", moto, "push", f, dest], capture_output=True, timeout=60)
    if r.returncode == 0: estado["tele_en_moto"] = True; guardar(); log("el Moto ya sabe abrir la tele")

def avisar_pc(moto):
    """Deja en el Moto cómo hablarle al PC por el Wi-Fi (IP, puerto, la llave de escucha.py y la huella de su certificado), si cambió."""
    if CASA: return                                    # el Moto encuentra la casa por su informe (Pc.kt)
    import escucha
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.connect(("192.0.2.1", 9)); ip = s.getsockname()[0]; s.close()
    d = dict(ip=ip, puerto=escucha.PUERTO, llave=escucha.llave(), huella=escucha.huella())
    if estado.get("pc_en_moto") == d: return
    f = os.path.join(A, "pc.json"); json.dump(d, open(f, "w")); os.chmod(f, 0o600)
    r = subprocess.run([ADB, "-s", moto, "push", f, "/sdcard/Android/data/cl.faith.thecat.toolkit/files/pc.json"], capture_output=True, timeout=60)
    if r.returncode == 0: estado["pc_en_moto"] = d; guardar(); log(f"el Moto ya sabe hablarle al PC ({ip})")

def avisar_pendientes(moto):
    """Lista al Moto los viajes que el PC tiene en cola (registro bajado y aún sin resumen), para el ícono 🕓 Pendiente."""
    pend = []
    for fn in os.listdir(os.path.join(A, "moto")):
        m = re.fullmatch(r"viaje_(\d{8}_\d{4})\.csv", fn)
        if m and fn not in estado["notas"] and not os.path.exists(os.path.join(RESUMENES, fn[:-4] + ".json")):
            pend.append(int(dt.datetime.strptime(m[1], "%Y%m%d_%H%M").replace(tzinfo=TZ).timestamp() * 1000))
    pend.sort()
    if estado.get("pendientes_moto") == pend: return
    f = os.path.join(A, "pendientes.json"); json.dump(dict(t=int(time.time() * 1000), inicios=pend), open(f, "w"))
    r = subprocess.run([ADB, "-s", moto, "push", f, f"{RESUMEN_DIR}/pendientes.json"], capture_output=True, timeout=60)
    if r.returncode == 0:
        adb("shell", "am broadcast -a cl.faith.thecat.toolkit.RESUMEN_LISTO -n cl.faith.thecat.toolkit/.ResumenAviso --es pendientes 1", s=moto)
        estado["pendientes_moto"] = pend; guardar(); log(f"{len(pend)} viaje(s) pendiente(s) avisados al Moto")

def subir_resumenes(moto):
    """Pasa al Moto los guiones nuevos y le avisa a la app (ella decide cuándo notificar)."""
    for f in sorted(os.listdir(RESUMENES)):
        if not f.endswith(".json"): continue
        g = json.load(open(os.path.join(RESUMENES, f)))
        if estado.setdefault("resumenes", {}).get(f) == g["version"]: continue
        # La carpeta la crea la app al recibir el aviso (si la crea adb, la app no puede leerla)
        adb("shell", "am broadcast -a cl.faith.thecat.toolkit.RESUMEN_LISTO -n cl.faith.thecat.toolkit/.ResumenAviso", s=moto); time.sleep(3)
        for fo in g.get("fondos", {}).values():          # las imágenes primero: el guion llega cuando ya están
            subprocess.run([ADB, "-s", moto, "push", os.path.join(RESUMENES, fo["archivo"]), f"{RESUMEN_DIR}/{fo['archivo']}"], capture_output=True, timeout=120)
        r = subprocess.run([ADB, "-s", moto, "push", os.path.join(RESUMENES, f), f"{RESUMEN_DIR}/{f}"], capture_output=True, timeout=120)
        if r.returncode != 0: log(f"no pude pasar {f} al Moto"); continue
        adb("shell", "am broadcast -a cl.faith.thecat.toolkit.RESUMEN_LISTO -n cl.faith.thecat.toolkit/.ResumenAviso", s=moto)
        estado["resumenes"][f] = g["version"]; guardar(); log(f"resumen {f} en el Moto")

# ------------------------------------------------------------------ Por Drive (10-dic): resúmenes aunque el Moto no esté en la casa
# Pedido del usuario: que se vayan actualizando siempre. Ida: el Moto sube al terminar cada viaje su registro por segundo
# comprimido (viaje_….csv.gz) a su carpeta de Drive. Vuelta: guiones e imágenes cifrados con la clave compartida en
# archivos públicos por enlace (sin la clave no se leen) + un índice; el id del índice va al Moto por Firebase.
DIAS_POR_DRIVE = 3                                    # solo lo reciente viaja por datos móviles

def registros_de_drive():
    """Baja de la carpeta de la app los registros de viaje que el Moto subió y que el PC no tiene."""
    import gzip, base64
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    from drive_analisis import _post
    vistos = estado.setdefault("drive_registros", {}); n = 0
    for a in _post({"listar": {"carpetaId": _post({"raiz": True})["planilla"]}})["archivos"]:
        nom = a.get("nombre", "")
        if not re.fullmatch(r"viaje_\d{8}_\d{4}\.csv\.gz", nom) or vistos.get(nom) == a.get("mod"): continue
        local = os.path.join(A, "moto", nom[:-3])
        datos = gzip.decompress(base64.b64decode(_post({"bajar": {"id": a["id"]}}, timeout=900)["base64"]))
        if not (os.path.exists(local) and os.path.getsize(local) >= len(datos)):
            open(local + ".parte", "wb").write(datos); os.replace(local + ".parte", local)
            # Que cuente como terminado: el registro llega a Drive recién cuando el viaje terminó
            os.utime(local, (time.time() - 3600, time.time() - 3600)); n += 1
        vistos[nom] = a.get("mod"); guardar()
    if n: log(f"Drive: {n} registro(s) de viaje del Moto")
    return n

def _cifrar(b):
    import base64
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    from orden_sidekick import SHARE
    iv = os.urandom(12)
    return json.dumps({"v": 2, "iv": base64.b64encode(iv).decode(),
                       "datos": base64.b64encode(AESGCM(base64.b64decode(SHARE)).encrypt(iv, b, None)).decode()}).encode()

def resumenes_por_drive():
    """Los guiones recientes que el Moto no tiene (no pasaron por adb) → Drive cifrados; índice + aviso por Firebase."""
    import base64
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    from drive_analisis import _post, carpeta
    import orden_sidekick
    d = estado.setdefault("drive_resumenes", {}); arch = d.setdefault("archivos", {})
    if not d.get("carpeta"):
        d["carpeta"] = carpeta("Resúmenes al Moto (cifrados)", json.load(open(os.path.join(A, "drive_estado.json")))["raiz"]); guardar()
    def subir(nombre, datos, v):
        r = _post({"archivo": {"nombre": nombre + ".cifrado", "carpetaId": d["carpeta"], "tipo": "application/json",
                               "publico": True, "base64": base64.b64encode(_cifrar(datos)).decode()}})
        arch[nombre] = {"id": r["id"], "v": v}; guardar()
    limite = time.time() - DIAS_POR_DRIVE * 86400; nuevos = 0
    for f in sorted(os.listdir(RESUMENES)):
        if not f.endswith(".json"): continue
        p = os.path.join(RESUMENES, f)
        if os.path.getmtime(p) < limite: continue
        g = json.load(open(p)); v = g["version"]
        if estado.setdefault("resumenes", {}).get(f) == v or arch.get(f, {}).get("v") == v: continue
        for fo in g.get("fondos", {}).values():
            subir(fo["archivo"], open(os.path.join(RESUMENES, fo["archivo"]), "rb").read(), v)
        subir(f, open(p, "rb").read(), v); nuevos += 1
    if not nuevos and d.get("indice"): return
    # Índice: lo de los últimos días (el Moto baja solo lo que le falta)
    for k in [k for k in arch if not os.path.exists(os.path.join(RESUMENES, k)) or os.path.getmtime(os.path.join(RESUMENES, k)) < limite - 7 * 86400]:
        del arch[k]
    idx = json.dumps({"archivos": [{"n": k, "id": x["id"], "v": x["v"]} for k, x in arch.items()]}).encode()
    r = _post({"archivo": {"nombre": "indice.cifrado", "carpetaId": d["carpeta"], "tipo": "application/json",
                           "publico": True, "base64": base64.b64encode(_cifrar(idx)).decode()}})
    d["indice"] = r["id"]; guardar()
    orden_sidekick.send("avisos", *orden_sidekick.pack("resumenes", {"i": r["id"]}))
    log(f"Drive: {nuevos} resumen(es) al Moto por Drive (aviso por Firebase)")

# ------------------------------------------------------------------ Resumen breve (8-dic): viajes cortos o sin registro completo
KM_BREVE = 0.3                                         # menos que esto no fue un viaje (auto encendido estacionado)

def _dist_km(pts):
    km = 0.0
    for a, b in zip(pts, pts[1:]):
        dd = 6371 * math.dist((math.radians(a[0]), math.radians(a[1]) * math.cos(math.radians(a[0]))),
                              (math.radians(b[0]), math.radians(b[1]) * math.cos(math.radians(b[0]))))
        if dd < 0.08: km += dd                          # saltos del GPS fuera
    return km

def base_csv(path):
    """Lo mínimo de un registro del Moto que no alcanzó para el análisis completo."""
    rows = list(csv.DictReader(open(path)))
    t = [num(r.get("utc")) for r in rows if num(r.get("utc"))]
    if len(t) < 2: return None
    pts = [(num(r["lat"]), num(r["lon"])) for r in rows if num(r.get("lat")) and num(r.get("lon"))]
    soc = [num(r.get("carga_pct")) for r in rows if num(r.get("carga_pct"))]
    temp = [num(r.get("temp_c")) for r in rows if num(r.get("temp_c")) is not None]
    return dict(t0=t[0], t1=t[-1], puntos=pts, km=_dist_km(pts), soc=(soc[0], soc[-1]) if len(soc) >= 2 else None,
                temp=sum(temp) / len(temp) if temp else None)

def resumen_breve(clave, b):
    """Guion breve por reglas (sin IA): mapa, de dónde a dónde, tiempo, km, batería, clima y si la ruta es conocida.
    [b]: t0/t1 (s), puntos [(lat, lon)], km, soc (a, b) o None, temp o None."""
    pts = b["puntos"]
    if b["km"] < KM_BREVE or len(pts) < 2: return None
    paso = max(1, len(pts) // 300); ruta = [[round(p[0], 5), round(p[1], 5)] for p in pts[::paso]] + [[round(pts[-1][0], 5), round(pts[-1][1], 5)]]
    desde, hasta = lugares(pts[0], pts[-1])
    mins = max(1, round((b["t1"] - b["t0"]) / 60)); km = round(b["km"], 1)
    t0 = dt.datetime.fromtimestamp(b["t0"], TZ); t1 = dt.datetime.fromtimestamp(b["t1"], TZ)
    h = dict(_t0=b["t0"], minutos=mins, km=km, desde=desde, hasta=hasta, _ruta=ruta, bateria_pct=list(b["soc"]) if b.get("soc") else None)
    try: contexto(h)
    except Exception as e: log(f"contexto breve: {e}"); h["_extra"] = []
    ex = " ".join(h.get("_extra") or [])
    d0, d1 = desde.split(",")[0], hasta.split(",")[0]
    km_t = f"{km:g}".replace(".", ",")
    entrada = random.choice([f"Un viaje cortito: {km_t} kilómetros en {mins} minutos.", f"Resumen breve de este viaje, de {d0} a {d1}.",
                             f"Viaje corto, pero viaje al fin: {km_t} kilómetros."]) if d0 != d1 else \
              random.choice([f"Una vuelta por {d0}: {km_t} kilómetros en {mins} minutos.", f"Resumen breve: una vuelta corta por {d0}."])
    largo = km >= 40                                   # 9-dic: el breve también sale para viajes largos sin registro (Cronología)
    if largo:
        dur = f"{mins // 60} hora{'s' if mins >= 120 else ''} y {mins % 60} minutos" if mins >= 60 else f"{mins} minutos"
        entrada = random.choice([f"Viaje largo: {km_t} kilómetros, de {d0} a {d1}.", f"De {d0} a {d1}: {km_t} kilómetros en {dur}.",
                                 f"{km_t} kilómetros en eléctrico, de {d0} a {d1}."])
    escenas = [dict(texto=entrada, visual="intro")]
    f = f"Saliste de {d0} a las {t0:%H:%M} y llegaste a {d1} a las {t1:%H:%M}." if d0 != d1 else f"Fueron {mins} minutos dando vueltas por {d0}, entre las {t0:%H:%M} y las {t1:%H:%M}."
    m = re.search(r"Clima: (-?\d+) °C, ([^.,]+)", ex)
    if m: f += f" Hacía {m[1]} grados y estaba {m[2]}." if not m[2].startswith("con") else f" Hacía {m[1]} grados, {m[2]}."
    elif b.get("temp") is not None: f += f" Hacía {round(b['temp'])} grados."
    if "pilló la noche" in ex: f += " Te pilló la noche en el camino."
    elif "de noche" in ex: f += " Fue de noche."
    escenas.append(dict(texto=f, visual="mapa"))
    bat = h.get("bateria_pct")
    if bat and abs(bat[0] - bat[1]) >= 1:
        escenas.append(dict(texto=f"La batería pasó de {bat[0]:.0f} a {bat[1]:.0f} por ciento.", visual="bateria"))
    m = re.search(r"vez número (\d+) entre .*? (\d+) min(, y esta vez fue la más (rápida|lenta))?", ex)
    if m: escenas.append(dict(texto=f"Ruta conocida: es la vez número {m[1]}. De costumbre tardas {m[2]} minutos" + (f", y esta fue la más {m[4]}." if m[3] else f"; esta vez fueron {mins}."), visual="mapa"))
    if largo: escenas.append(dict(texto=random.choice(["Viaje largo y sin drama. Hasta la próxima.", "Eso fue todo el camino. Nos vemos en el próximo viaje."]), visual="cierre"))
    else: escenas.append(dict(texto=random.choice(["Eso es todo: un viaje corto no da para más. Hasta la próxima.", "Resumen breve terminado. Nos vemos en el próximo viaje.",
                                             "Corto y preciso. Hasta la próxima."]), visual="cierre"))
    guion = dict(tipo="viaje", breve=True, clave=clave, inicio_ms=int(b["t0"] * 1000), fecha=f"{t0:%Y-%m-%d}",
                 titulo=f"Viaje del {DIAS[t0.weekday()]} {t0.day} de {MESES[t0.month - 1]}, {t0:%H:%M}", version=int(time.time()),
                 resumen=f"Resumen breve · {km} km · {mins} min", rutas=[ruta], lugares=[[desde, hasta]],
                 bateria=dict(desde=bat[0] if bat else None, hasta=bat[1] if bat else None, gasto=round(bat[0] - bat[1]) if bat else None, regen=None),
                 cuestas=dict(perfil=None, subida=None, bajada=None), foco=dict(tipo="ninguno"), escenas=escenas,
                 eventos_n=0, regen=None, km=km, minutos=mins, eventos=[])
    fondos = {}
    caja = fondo_mapa(ruta, 1080, 870, os.path.join(RESUMENES, f"{clave}_mapa.png"))
    if caja: fondos["mapa"] = dict(archivo=f"{clave}_mapa.png", caja=caja)
    guion["fondos"] = fondos
    json.dump(guion, open(os.path.join(RESUMENES, f"{clave}.json"), "w"), ensure_ascii=False)
    log(f"resumen breve {clave} listo ({len(escenas)} escenas)")
    return clave

def unidos(moto):
    """Viajes unidos en el Moto (9-dic: mantener apretado un viaje → unir con el siguiente). El Moto ya juntó los registros
    por segundo en el archivo del primero y anota la unión en viajes_moto/unidos.json. Aquí se borra lo de los tramos
    sueltos (copias, notas, análisis, guiones aquí y en Drive) y se marca el viaje completo para volver a analizarlo."""
    try: lista = json.loads(adb("shell", f"cat {MOTO_DIR}/unidos.json", s=moto) or "[]")
    except ValueError: return
    hechos = estado.setdefault("unidos", [])
    nuevos = [u for u in lista if u.get("t") not in hechos and u.get("en")]
    if not nuevos: return
    borrar_drive = []
    for u in nuevos:
        en, abs_ = u["en"], u.get("absorbidos") or []
        for fn in [en] + abs_:
            k = fn[:-4]
            if fn in abs_:
                for d in (os.path.join(A, "moto", fn),):
                    if os.path.exists(d): os.remove(d)
                estado["bajados"].pop(f"{MOTO_DIR}/{fn}", None)
            for f in (os.path.join(NOTAS, k + ".txt"), os.path.join(ANALISIS, k + ".json")):
                if os.path.exists(f): os.remove(f)
            for f in os.listdir(RESUMENES):
                if f.startswith(k) and (f[len(k):len(k) + 1] in (".", "_")):
                    os.remove(os.path.join(RESUMENES, f)); estado.get("resumenes", {}).pop(f, None)
                    if estado.get("guiones_drive", {}).pop(f, None) is not None: borrar_drive.append(f)
            estado["notas"].pop(fn, None)
        # el registro del viaje completo cambió: se vuelve a bajar (si no lo bajó ya esta pasada)
        estado["bajados"].pop(f"{MOTO_DIR}/{en}", None)
        hechos.append(u["t"]); log(f"viajes unidos en el Moto: {en} + {', '.join(abs_) or '(sin registro aparte)'}")
    guardar()
    n = sincronizar(moto, f"{MOTO_DIR}/viaje_*.csv", lambda r: os.path.join(A, "moto", os.path.basename(r)))
    for u in nuevos:                                   # recién bajado: no esperar los 10 min de "puede seguir grabándose"
        p = os.path.join(A, "moto", u["en"])
        if os.path.exists(p): os.utime(p, (time.time() - 3600, time.time() - 3600))
    if borrar_drive:
        try:
            sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
            from drive_analisis import listar, papelera
            gid = estado.get("carpeta_guiones")
            if gid:
                for x in listar(gid):
                    if x.get("nombre") in borrar_drive: papelera(x["id"])
        except Exception as e: log(f"guiones unidos en Drive: {e}")
    try: a_drive()
    except Exception as e: log(f"Drive: {e}")

def viaje_de(inicio_ms):
    """El CSV del Moto que empezó en [inicio_ms] (± 15 min), o None."""
    mejor = None
    for fn in os.listdir(os.path.join(A, "moto")):
        m = re.fullmatch(r"viaje_(\d{8}_\d{4})\.csv", fn)
        if not m: continue
        dif = abs(dt.datetime.strptime(m[1], "%Y%m%d_%H%M").replace(tzinfo=TZ).timestamp() * 1000 - inicio_ms)
        if dif < 15 * 60_000 and (not mejor or dif < mejor[0]): mejor = (dif, fn)
    return mejor and mejor[1]

def generar(inicio_ms, moto, tele=None, datos=None):
    """Pedido desde la lista de viajes del Moto: el resumen de ese viaje ahora (si falta), al Moto y, si se pidió, a la tele.
    Sin registro del Moto (viajes antes del 24-nov), [datos] trae lo que la app guardó del viaje: sale un resumen breve."""
    fn = None if datos else viaje_de(inicio_ms)
    if fn: clave = fn[:-4]
    else: clave = "viaje_" + dt.datetime.fromtimestamp(inicio_ms / 1000, TZ).strftime("%Y%m%d_%H%M")
    if not os.path.exists(os.path.join(RESUMENES, clave + ".json")):
        log(f"generar {clave} (pedido desde el Moto)")
        if fn: notas(fn)
        elif datos:
            j = json.load(open(datos))
            pts = [tuple(p) for p in j.get("ruta") or []] or [p for p in [(j.get("ini_lat"), j.get("ini_lon")), (j.get("fin_lat"), j.get("fin_lon"))] if p[0]]
            soc = (j.get("soc_salida"), j.get("soc_llegada"))
            resumen_breve(clave, dict(t0=j["inicio"] / 1000, t1=(j.get("fin") or j["inicio"]) / 1000, puntos=pts,
                                      km=float(j.get("km") or _dist_km(pts)), soc=soc if None not in soc else None, temp=j.get("temp_c")))
        else: log(f"generar: no hay registro del Moto para {inicio_ms}"); return
    if not os.path.exists(os.path.join(RESUMENES, clave + ".json")): log(f"generar {clave}: no salió (viaje muy corto o sin datos)"); return
    if moto:
        subir_resumenes(moto)
        adb("shell", f"am broadcast -a cl.faith.thecat.toolkit.RESUMEN_LISTO -n cl.faith.thecat.toolkit/.ResumenAviso --es clave {clave}", s=moto)
        try: avisar_pendientes(moto)
        except Exception as e: log(f"pendientes al Moto: {e}")
    if tele:
        subprocess.run([VENV_PY, os.path.join(os.path.dirname(os.path.abspath(__file__)), "tele_resumen.py"), clave, tele],
                       capture_output=True, timeout=900)

def main():
    import fcntl
    global _candado
    _candado = open(os.path.join(A, ".copiloto.lock"), "w")
    try: fcntl.flock(_candado, fcntl.LOCK_EX | (0 if len(sys.argv) > 1 else fcntl.LOCK_NB))   # a mano espera; el timer se salta
    except BlockingIOError: return
    if "--rehacer" in sys.argv: notas(sys.argv[sys.argv.index("--rehacer") + 1]); return
    if "--dia" in sys.argv: resumen_dia(sys.argv[sys.argv.index("--dia") + 1]); return
    if "--viaje" in sys.argv:                          # guion de un viaje con su nota ya escrita
        v = sys.argv[sys.argv.index("--viaje") + 1]
        t = open(os.path.join(NOTAS, v + ".txt")).read().split("\n", 1)[1].split("\n\nDatos:")[0].strip()
        resumen_dia(v[6:14], viaje=v, texto=t); return
    try: g100, moto = telefonos()
    except Exception as e: log(f"buscando teléfonos: {e}"); g100 = moto = None
    if moto:
        n = sincronizar(moto, f"{MOTO_DIR}/viaje_*.csv", lambda r: os.path.join(A, "moto", os.path.basename(r)))
        if n: log(f"Moto: {n} archivo(s) nuevo(s)")
    if not moto and not SOMBRA:
        try: registros_de_drive()
        except Exception as e: log(f"registros desde Drive: {e}")
    if g100:
        n = sincronizar(g100, f"{G100_DIR}/*/lecturas.csv {G100_DIR}/*/acel.csv {G100_DIR}/*/anillo_seg.csv {G100_DIR}/*/anillo.csv",
                        lambda r: os.path.join(A, *r.split("/")[-2:]))
        if n: log(f"Sidekick: {n} archivo(s) nuevo(s)")
    if SOMBRA: notas(maximo=20); return
    if "--generar" in sys.argv: return generar(int(sys.argv[sys.argv.index("--generar") + 1]), moto,
                                              sys.argv[sys.argv.index("--tele") + 1] if "--tele" in sys.argv else None,
                                              sys.argv[sys.argv.index("--datos") + 1] if "--datos" in sys.argv else None)
    if moto:
        try: unidos(moto)
        except Exception as e: log(f"viajes unidos: {e}")
    if moto:
        try: privados(moto)
        except Exception as e: log(f"datos privados del Moto: {e}")
    notas()
    try:
        import periodos; periodos.pendientes()
    except Exception as e: log(f"resúmenes largos: {e}")
    try: guiones_a_drive()
    except Exception as e: log(f"guiones a Drive: {e}")
    if not moto:
        try: resumenes_por_drive()
        except Exception as e: log(f"resúmenes por Drive: {e}")
    if moto:
        subir_resumenes(moto)
        try: avisar_pendientes(moto)
        except Exception as e: log(f"pendientes al Moto: {e}")
        try: tele_al_moto(moto)
        except Exception as e: log(f"tele al Moto: {e}")
        try: avisar_pc(moto)
        except Exception as e: log(f"avisar al Moto la IP del PC: {e}")

if __name__ == "__main__":
    main()
