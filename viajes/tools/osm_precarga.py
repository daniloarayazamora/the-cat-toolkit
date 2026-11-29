#!/usr/bin/env python3
"""
Precarga las calles de OpenStreetMap (Overpass) para zonas y rutas, en el formato de cuadros de The Cat Toolkit
(SpeedLimits.toJson, un archivo "<fila>_<col>.json" por cuadro de 0,01°). Así el teléfono no depende del servidor
gratuito mientras va por carretera.

Pide de a trozos de 0,1° (con pausas, para no abusar del servicio) y reparte cada calle en los cuadros por los que pasa.
También crea vacíos los cuadros vecinos de cada calle que no tienen calles (para que el teléfono no los pida).

Uso: python3 -I osm_precarga.py <carpeta_salida>
"""
import json, math, os, sys, time, urllib.parse, urllib.request

TILE = 0.01
CHUNK = 0.1
SERVERS = ["https://overpass-api.de/api/interpreter", "https://overpass.kumi.systems/api/interpreter"]
HIGHWAYS = ("motorway|trunk|primary|secondary|tertiary|unclassified|residential|living_street|"
            "motorway_link|trunk_link|primary_link|secondary_link|tertiary_link")

# (lat_min, lat_max, lon_min, lon_max)
AREAS = {
    "Gran Valparaíso": (-33.15, -32.88, -71.70, -71.35),
    "Ruta 68 a Santiago": (-33.45, -33.00, -71.40, -70.75),
    "Corredor norte hasta Punta de Choros": (-32.95, -29.20, -71.75, -71.00),
}

def key(lat, lon):
    return f"{math.floor(lat / TILE)}_{math.floor(lon / TILE)}"

def fetch(s, w, n, e):
    q = f'[out:json][timeout:120];way["highway"~"^({HIGHWAYS})$"]({s},{w},{n},{e});out tags geom;'
    body = urllib.parse.urlencode({"data": q}).encode()
    for attempt in range(4):
        url = SERVERS[attempt % len(SERVERS)]
        try:
            req = urllib.request.Request(url, data=body, headers={"User-Agent": "TheCatToolkit/1.0 (uso personal)"})
            with urllib.request.urlopen(req, timeout=180) as r:
                return json.loads(r.read())["elements"]
        except Exception as ex:
            print(f"   reintento {attempt + 1} ({url.split('/')[2]}): {ex}", flush=True)
            time.sleep(20 + 20 * attempt)
    raise RuntimeError("sin respuesta")

def chunks():
    for name, (lat0, lat1, lon0, lon1) in AREAS.items():
        nlat = math.ceil((lat1 - lat0) / CHUNK - 1e-9); nlon = math.ceil((lon1 - lon0) / CHUNK - 1e-9)
        for i in range(nlat):
            for j in range(nlon):
                s = lat0 + i * CHUNK; w = lon0 + j * CHUNK
                yield name, (round(s, 4), round(w, 4), round(min(s + CHUNK, lat1), 4), round(min(w + CHUNK, lon1), 4))

def main(out):
    """Cada trozo se guarda apenas llega (carpeta 'trozos'); si falla se salta y se reintenta en otra pasada.
    Se puede volver a ejecutar: no repite los trozos ya descargados."""
    raw = os.path.join(out, "trozos"); tiles_dir = os.path.join(out, "cuadros")
    os.makedirs(raw, exist_ok=True); os.makedirs(tiles_dir, exist_ok=True)
    todo = list(chunks())
    for pasada in range(3):
        pending = [(n, b) for n, b in todo if not os.path.exists(os.path.join(raw, "%s_%s_%s_%s.json" % b))]
        print(f"pasada {pasada + 1}: faltan {len(pending)} de {len(todo)} trozos", flush=True)
        for k, (name, b) in enumerate(pending):
            try:
                els = fetch(*b)
            except Exception as ex:
                print(f"  {name} {b}: se salta ({ex})", flush=True); continue
            tmp = os.path.join(raw, "tmp.json")
            with open(tmp, "w") as f: json.dump(els, f, separators=(",", ":"))
            os.replace(tmp, os.path.join(raw, "%s_%s_%s_%s.json" % b))
            if k % 20 == 0: print(f"  {k + 1}/{len(pending)}", flush=True)
            time.sleep(2)
    # Repartir en cuadros
    tiles = {}
    for fn in os.listdir(raw):
        if not fn.endswith(".json") or fn == "tmp.json": continue
        for e in json.load(open(os.path.join(raw, fn))):
            tags = e.get("tags", {}); geom = e.get("geometry") or []
            if len(geom) < 2: continue
            typ = tags.get("highway", "")
            road = {"i": e["id"], "t": typ, "m": tags.get("maxspeed"), "n": tags.get("name"),
                    "o": tags.get("oneway") == "yes" or typ.startswith("motorway"),
                    "p": [c for g in geom for c in (g["lat"], g["lon"])]}
            ks = set()
            for a, b in zip(geom, geom[1:]):
                steps = max(1, int(math.hypot(b["lat"] - a["lat"], b["lon"] - a["lon"]) / 0.003))
                for k in range(steps + 1):
                    f = k / steps
                    ks.add(key(a["lat"] + (b["lat"] - a["lat"]) * f, a["lon"] + (b["lon"] - a["lon"]) * f))
            for k in ks: tiles.setdefault(k, {})[e["id"]] = road
    for k in list(tiles):
        x, y = map(int, k.split("_"))
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                tiles.setdefault(f"{x + dx}_{y + dy}", {})
    for k, roads in tiles.items():
        with open(os.path.join(tiles_dir, k + ".json"), "w") as f:
            json.dump(list(roads.values()), f, separators=(",", ":"))
    done = len([f for f in os.listdir(raw) if f.endswith(".json") and f != "tmp.json"])
    size = sum(os.path.getsize(os.path.join(tiles_dir, f)) for f in os.listdir(tiles_dir))
    print(f"listo: {done}/{len(todo)} trozos · {len(tiles)} cuadros · {size / 1e6:.1f} MB", flush=True)

if __name__ == "__main__":
    main(sys.argv[1])
