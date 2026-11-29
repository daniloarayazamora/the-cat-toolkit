#!/usr/bin/env python3
"""
Convierte cuadros Copernicus GLO-30 (GeoTIFF 1°×1°, 3600×3600, float32) en bloques para The Cat Toolkit.

Cada bloque cubre 0,25° × 0,25° (900×900 puntos, ~30 m): enteros de 16 bits big-endian en metros, fila 0 = norte,
comprimidos con zlib. Nombre: "<fila>_<col>.dem" con fila = floor(lat/0.25), col = floor(lon/0.25).
Se omiten los bloques fuera de las zonas pedidas y los que son solo mar.

Uso: python3 -I dem_bloques.py <carpeta_tif> <carpeta_salida>
"""
import math, os, struct, sys, zlib
from PIL import Image

BLOCK = 0.25
N = 900  # puntos por lado de bloque (1" de arco)

# Zonas: (lat_min, lat_max, lon_min, lon_max)
ZONES = [
    (-34.50, -32.00, -72.00, -69.75),   # Región Metropolitana y V Región
    (-32.00, -29.00, -71.75, -71.00),   # Ruta 5 Norte: Valparaíso → Punta de Choros
]
# Chile poblado, Arica → Chiloé (28-nov): misma lista que dem_descarga.py
import importlib.util as _u
_spec = _u.spec_from_file_location("dem_descarga", os.path.join(os.path.dirname(os.path.abspath(__file__)), "dem_descarga.py"))
_m = _u.module_from_spec(_spec); _spec.loader.exec_module(_m)
ZONES += _m.CHILE

def wanted(lat0, lon0):
    lat1, lon1 = lat0 + BLOCK, lon0 + BLOCK
    return any(lat0 < z[1] and lat1 > z[0] and lon0 < z[3] and lon1 > z[2] for z in ZONES)

def main(src, out):
    os.makedirs(out, exist_ok=True)
    total = kept = 0
    sea = set()
    for name in sorted(os.listdir(src)):
        if not name.endswith("_DEM.tif"):
            continue
        parts = name.split("_")        # Copernicus_DSM_COG_10_S34_00_W072_00_DEM.tif
        lat_s = -int(parts[4][1:]) if parts[4][0] == "S" else int(parts[4][1:])
        lon_w = -int(parts[6][1:]) if parts[6][0] == "W" else int(parts[6][1:])
        im = Image.open(os.path.join(src, name)); im.load()
        if im.size != (3600, 3600):
            print("tamaño inesperado", name, im.size); continue
        top = lat_s + 1                  # fila 0 = borde norte del cuadro
        for bi in range(4):              # bloques de norte a sur
            for bj in range(4):          # bloques de oeste a este
                lat0 = top - (bi + 1) * BLOCK
                lon0 = lon_w + bj * BLOCK
                total += 1
                if not wanted(lat0, lon0):
                    continue
                fila = math.floor(lat0 / BLOCK + 1e-9); col = math.floor(lon0 / BLOCK + 1e-9)
                if os.path.exists(os.path.join(out, f"{fila}_{col}.dem")):
                    kept += 1; continue
                crop = im.crop((bj * N, bi * N, (bj + 1) * N, (bi + 1) * N))
                vals = [max(-500, min(9000, int(round(v)))) for v in crop.getdata()]
                if max(vals) < 1:
                    sea.add(f"{fila}_{col}")   # solo mar: el teléfono no lo vuelve a pedir
                    continue
                data = zlib.compress(struct.pack(">%dh" % len(vals), *vals), 9)
                fila = math.floor(lat0 / BLOCK + 1e-9); col = math.floor(lon0 / BLOCK + 1e-9)
                with open(os.path.join(out, f"{fila}_{col}.dem"), "wb") as f:
                    f.write(data)
                kept += 1
        print(name, "listo", flush=True)
    # Cuadros que no existen (404 al descargar): sus 16 bloques son mar
    miss = os.path.join(src, "sin_datos.txt")
    if os.path.exists(miss):
        for n in open(miss).read().split():
            p = n.split("_")
            la = -int(p[4][1:]) if p[4][0] == "S" else int(p[4][1:]); lo = -int(p[6][1:]) if p[6][0] == "W" else int(p[6][1:])
            for i in range(4):
                for j in range(4):
                    sea.add(f"{la * 4 + i}_{lo * 4 + j}")
    old = os.path.join(out, "mar.txt")
    if os.path.exists(old): sea |= set(open(old).read().split())
    with open(old, "w") as m: m.write("\n".join(sorted(sea)) + "\n")
    size = sum(os.path.getsize(os.path.join(out, f)) for f in os.listdir(out) if f.endswith(".dem"))
    print(f"bloques: {kept} de {total} · {size / 1e6:.1f} MB")

if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
