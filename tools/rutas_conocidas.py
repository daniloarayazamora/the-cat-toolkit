#!/usr/bin/env python3
"""Caminos conocidos para The Cat Toolkit (KnownRoutes.kt) desde la cronología de Google Maps.

Uso: python3 tools/rutas_conocidas.py Rutas.json salida/rutas_conocidas.txt
Toma los tramos en auto (timelinePath de los segmentos con actividad IN_PASSENGER_VEHICLE y las posiciones
crudas seguidas) y cuenta por qué cuadritos de 60 m y en qué rumbo (8) pasaste. Misma clave que KnownRoutes.pack.
Luego: adb push salida/rutas_conocidas.txt /sdcard/Android/data/cl.faith.thecat.toolkit/files/
"""
import json, math, sys, datetime as dt
from collections import defaultdict

CELL_M = 60.0; MAX_GAP_M = 3000.0
DLAT = CELL_M / 110540.0
DLON = CELL_M / (111320.0 * math.cos(math.radians(33.0)))
cells = defaultdict(int)

def ll(s): a, b = s.replace('°', '').split(','); return float(a), float(b)
def t(s): return dt.datetime.fromisoformat(s)
def meters(a, b):
    kx = 111320.0 * math.cos(math.radians(a[0])); return math.hypot((b[1]-a[1])*kx, (b[0]-a[0])*110540.0)
def bearing(a, b):
    kx = 111320.0 * math.cos(math.radians(a[0])); return (math.degrees(math.atan2((b[1]-a[1])*kx, (b[0]-a[0])*110540.0)) + 360) % 360
def octant(br): return round(br / 45.0) % 8   # Kotlin: Math.round(x/45) (mitad hacia arriba); casi nunca difiere
def pack(i, j, o):
    v = ((i & 0x1FFFFF) << 24) | ((j & 0x1FFFFF) << 3) | (o & 7)
    return v
def add_track(pts):
    for a, b in zip(pts, pts[1:]):
        d = meters(a, b)
        if d < 1 or d > MAX_GAP_M: continue
        o = octant(bearing(a, b)); n = max(1, int(d / (CELL_M / 2))); last = None
        for k in range(n + 1):
            f = k / n; la = a[0] + (b[0]-a[0])*f; lo = a[1] + (b[1]-a[1])*f
            key = pack(math.floor(la / DLAT), math.floor(lo / DLON), o)
            if key != last: cells[key] += 1; last = key

d = json.load(open(sys.argv[1]))
segs = d['semanticSegments']
drives = [(t(s['startTime']), t(s['endTime'])) for s in segs
          if s.get('activity', {}).get('topCandidate', {}).get('type') == 'IN_PASSENGER_VEHICLE']
drives.sort()
import bisect
_starts = [a for a, _ in drives]
def in_drive(x):
    i = bisect.bisect_right(_starts, x) - 1
    return i >= 0 and x <= drives[i][1]

# 1) timelinePath: puntos cada ~1 min dentro de los viajes en auto (rectas entre puntos: sirve en carretera)
n1 = 0
path = []
for s in segs:
    for p in s.get('timelinePath', []):
        path.append((t(p['time']), ll(p['point'])))
path.sort(key=lambda x: x[0])
run = []
for (tm, p) in path:
    if in_drive(tm) and (not run or (tm - run[-1][0]).total_seconds() <= 180): run.append((tm, p))
    else:
        if len(run) > 1: add_track([q for _, q in run]); n1 += len(run)
        run = [(tm, p)] if in_drive(tm) else []
if len(run) > 1: add_track([q for _, q in run]); n1 += len(run)

# 2) posiciones crudas (más densas, último mes del archivo), seguidas ≤ 60 s y a velocidad de auto
raw = sorted((t(r['position']['timestamp']), ll(r['position']['LatLng']), r['position'].get('accuracyMeters', 99))
             for r in d.get('rawSignals', []) if 'position' in r)
n2 = 0; run = []
for tm, p, acc in raw:
    if acc > 50: continue
    if run and (tm - run[-1][0]).total_seconds() <= 60 and meters(run[-1][1], p) / max(1, (tm - run[-1][0]).total_seconds()) > 4:
        run.append((tm, p))
    else:
        if len(run) > 2: add_track([q for _, q in run]); n2 += len(run)
        run = [(tm, p)]
if len(run) > 2: add_track([q for _, q in run]); n2 += len(run)

with open(sys.argv[2], 'w') as f:
    for k, n in cells.items(): f.write(f"{k} {n}\n")
print(f"{len(cells)} cuadritos (timelinePath {n1} puntos, crudos {n2} puntos)")
