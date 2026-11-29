#!/usr/bin/env python3
"""
Descarga los cuadros Copernicus GLO-30 (1°×1°) de las zonas de Chile poblado (Arica → Chiloé) desde el
servidor público de AWS. Los que no existen (solo mar) responden 404 y se anotan en sin_datos.txt.

Uso: python3 -I dem_descarga.py <carpeta_tif>
"""
import math, os, sys, urllib.request, urllib.error

# (lat_min, lat_max, lon_min, lon_max): misma lista que CHILE en dem_bloques.py
CHILE = [
    (-26.0, -17.5, -70.75, -67.0),   # Arica → Taltal (costa y altiplano)
    (-31.0, -26.0, -71.75, -68.5),   # Chañaral → Ovalle
    (-35.0, -31.0, -72.0, -69.75),   # Coquimbo sur, V Región, RM, O'Higgins norte
    (-38.0, -35.0, -73.75, -70.25),  # Maule, Ñuble, Biobío
    (-41.5, -38.0, -74.0, -71.0),    # Araucanía, Los Ríos, Los Lagos
    (-43.5, -41.5, -74.5, -72.0),    # Chiloé y Chaitén
]

def name(lat, lon):
    ns = "S%02d" % -lat if lat < 0 else "N%02d" % lat
    ew = "W%03d" % -lon if lon < 0 else "E%03d" % lon
    return f"Copernicus_DSM_COG_10_{ns}_00_{ew}_00_DEM"

def cells():
    out = set()
    for a0, a1, o0, o1 in CHILE:
        for la in range(math.floor(a0), math.ceil(a1)):
            for lo in range(math.floor(o0), math.ceil(o1)):
                out.add((la, lo))
    return sorted(out, reverse=True)

def main(dst):
    os.makedirs(dst, exist_ok=True)
    missing = os.path.join(dst, "sin_datos.txt")
    todo = cells()
    for i, (la, lo) in enumerate(todo, 1):
        n = name(la, lo); f = os.path.join(dst, n + ".tif")
        if os.path.exists(f):
            continue
        url = f"https://copernicus-dem-30m.s3.amazonaws.com/{n}/{n}.tif"
        try:
            urllib.request.urlretrieve(url, f + ".part"); os.replace(f + ".part", f)
            print(f"{i}/{len(todo)} {n} ok", flush=True)
        except urllib.error.HTTPError as e:
            if e.code == 404:
                with open(missing, "a") as m: m.write(n + "\n")
            print(f"{i}/{len(todo)} {n} HTTP {e.code}", flush=True)

if __name__ == "__main__":
    main(sys.argv[1])
