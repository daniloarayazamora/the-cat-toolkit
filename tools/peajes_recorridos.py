#!/usr/bin/env python3
"""Peajes que no llegan por correo, a partir de los recorridos: plazas manuales (Ruta 60 CH, Túnel El Melón) y las de
Autopase (Las Vegas, Pichidangui), que cobra por TAG pero no envía las boletas por correo.

- Recorridos: cronología de Google (Rutas.json, un punto cada ~2 min, solo tramos en auto) y viajes grabados por la app.
  Una plaza troncal cuenta si el trazado pasa a menos de 600 m (entre dos puntos seguidos con ≤ 7 min de diferencia).
  Las laterales de la Ruta 60 CH no se cuentan: solo se pagan al entrar o salir por esa rampa, y con un punto cada
  2 min no se sabe por dónde se salió.
- Tarifas de autos, oficiales por período:
    Ruta 60 CH (Autopista Los Andes), vigencia 10-ene a 9-ene: 2025 Troncal Quillota 5.000 / punta 7.550,
      Panquehue 2.150 / 3.250; 2026 Troncal Quillota 5.350 / 8.050, Panquehue 2.300 / 3.450 (tarifario 2026 publicado).
    Hora punta Ruta 60 CH: hacia Viña (poniente) temporada alta 20-dic a 5-mar viernes 18-22 y sábado 11-14; fines de
      semana largos víspera 18-22 y primer día 11-14. Hacia Los Andes (oriente) temporada alta domingo 17-21; fin de
      semana largo último día 17-21; resto del año domingo 17-19.
    Las Vegas, Pichidangui (Autopase) y Túnel El Melón: 2.800 en 2025, 2.900 desde el 1-ene-2026 (tarifa plana; El Melón
      antes de mediados de julio de 2025 cobraba 3.100 normal / 5.150 punta).
Sube las filas a la pestaña Peajes (Id "recorrido:…"; se reemplazan en cada corrida).
Uso: python3 tools/peajes_recorridos.py [--no-subir]
"""
import csv, datetime as dt, glob, json, math, os, sys, urllib.request

RUTAS = os.path.expanduser('~/Documentos/Electricidad/Rutas.json')
VIAJES = os.path.expanduser('~/Documentos/Electricidad/viajes_moto')
from zoneinfo import ZoneInfo
TZ = ZoneInfo('America/Santiago')   # -4 en invierno, -3 en verano
VINA = (-33.0245, -71.5518)

# nombre, (lat, lon), concesión, forma de pago
PLAZAS = [
    ('Troncal Quillota', (-32.93497, -71.2883), 'Autopista Los Andes (Ruta 60 CH)', 'manual'),
    ('Panquehue', (-32.76025, -70.8283), 'Autopista Los Andes (Ruta 60 CH)', 'manual'),
    ('Túnel El Melón', (-32.6296, -71.2307), 'Túnel El Melón (Ruta 5)', 'manual'),
    ('Las Vegas', (-32.8438, -70.9892), 'Autopase (Ruta 5 Norte)', 'TAG, estimado'),
    ('Pichidangui', (-32.1749, -71.5209), 'Autopase (Ruta 5 Norte)', 'TAG, estimado'),
]

# Feriados de Chile (para los fines de semana largos de la Ruta 60 CH)
FERIADOS = {dt.date.fromisoformat(d) for d in (
    '2025-01-01 2025-04-18 2025-04-19 2025-05-01 2025-05-21 2025-06-20 2025-06-29 2025-07-16 2025-08-15 2025-09-18 '
    '2025-09-19 2025-10-12 2025-10-31 2025-11-01 2025-11-16 2025-12-08 2025-12-14 2025-12-25 2026-01-01 2026-04-03 '
    '2026-04-04 2026-05-01 2026-05-21 2026-06-21 2026-06-29 2026-07-16 2026-08-15 2026-09-18 2026-09-19 2026-10-12 '
    '2026-10-31 2026-11-01 2026-12-08 2026-12-25').split()}


def fines_largos():
    """Bloques de días libres que incluyen un fin de semana y un feriado en jueves, viernes, lunes o martes."""
    libres = lambda d: d.weekday() >= 5 or d in FERIADOS
    out, d = [], dt.date(2025, 1, 1)
    while d < dt.date(2027, 1, 1):
        if libres(d):
            a = d
            while libres(d + dt.timedelta(days=1)): d += dt.timedelta(days=1)
            dias = [a + dt.timedelta(days=i) for i in range((d - a).days + 1)]
            if any(x.weekday() >= 5 for x in dias) and any(x in FERIADOS and x.weekday() in (0, 1, 3, 4) for x in dias):
                out.append((a, d))
        d += dt.timedelta(days=1)
    return out


LARGOS = fines_largos()


def punta_60ch(t, oriente):
    """¿Hora punta en la Ruta 60 CH? t local; oriente = hacia Los Andes."""
    d, h = t.date(), t.hour + t.minute / 60
    for a, b in LARGOS:
        if oriente and d == b and 17 <= h < 21: return True
        if not oriente and ((d == a - dt.timedelta(days=1) and 18 <= h < 22) or (d == a and 11 <= h < 14)): return True
        if a - dt.timedelta(days=1) <= d <= b: return False          # dentro de un fin de semana largo no rige lo demás
    alta = (d.month, d.day) >= (12, 20) or (d.month, d.day) <= (3, 5)
    if oriente:
        return d.weekday() == 6 and (17 <= h < 21 if alta else 17 <= h < 19)
    return alta and ((d.weekday() == 4 and 18 <= h < 22) or (d.weekday() == 5 and 11 <= h < 14))


def tarifa(plaza, t, oriente):
    d = t.date()
    if plaza in ('Troncal Quillota', 'Panquehue'):
        anio = 2026 if d >= dt.date(2026, 1, 10) else 2025
        normal, punta = {('Troncal Quillota', 2025): (5000, 7550), ('Troncal Quillota', 2026): (5350, 8050),
                         ('Panquehue', 2025): (2150, 3250), ('Panquehue', 2026): (2300, 3450)}[(plaza, anio)]
        p = punta_60ch(t, oriente)
        return (punta if p else normal), ('punta' if p else 'normal')
    if plaza == 'Túnel El Melón' and d < dt.date(2025, 7, 15): return 3100, 'normal'
    return (2900 if d >= dt.date(2026, 1, 1) else 2800), 'plana'


def puntos():
    """(hora local, lat, lon, fuente) de los recorridos en auto, ordenados."""
    R = json.load(open(RUTAS))['semanticSegments']
    car = [(dt.datetime.fromisoformat(s['startTime']), dt.datetime.fromisoformat(s['endTime'])) for s in R
           if (s.get('activity') or {}).get('topCandidate', {}).get('type') == 'IN_PASSENGER_VEHICLE']
    enc = lambda t: any(a - dt.timedelta(minutes=5) <= t <= b + dt.timedelta(minutes=5) for a, b in car)
    pts = []
    for s in R:
        for q in s.get('timelinePath', []):
            t = dt.datetime.fromisoformat(q['time'])
            if enc(t):
                la, lo = (float(x.strip().rstrip('°')) for x in q['point'].split(','))
                pts.append((t.astimezone(TZ), la, lo, 'cronología'))
    for f in sorted(glob.glob(os.path.join(VIAJES, '*.csv'))):
        for r in csv.DictReader(open(f)):
            if r.get('lat'): pts.append((dt.datetime.fromtimestamp(int(r['utc']), TZ), float(r['lat']), float(r['lon']), 'app'))
    return sorted(pts)


def lejos_de_vina(la, lo): return math.hypot((la - VINA[0]) * 111, (lo - VINA[1]) * 93)


def cruces(pts):
    import bisect
    tiempos = [p[0] for p in pts]
    def cerca(t, s):                                       # punto de la misma fuente más cercano a la hora t
        i = min(max(bisect.bisect_left(tiempos, t), 0), len(pts) - 1)
        cands = [p for p in pts[max(0, i - 8):i + 8] if p[3] == s and abs((p[0] - t).total_seconds()) < 900]
        return min(cands, key=lambda p: abs((p[0] - t).total_seconds())) if cands else None
    out, ult = [], {}
    for (t0, a0, o0, s0), (t1, a1, o1, s1) in zip(pts, pts[1:]):
        if (t1 - t0).total_seconds() > 420 or s0 != s1: continue
        for nombre, (la, lo), conc, pago in PLAZAS:
            ax, ay = (o0 - lo) * 93e3, (a0 - la) * 111e3
            bx, by = (o1 - lo) * 93e3, (a1 - la) * 111e3
            dx, dy = bx - ax, by - ay; L = dx * dx + dy * dy
            if L == 0: continue
            k = max(0, min(1, -(ax * dx + ay * dy) / L))
            if math.hypot(ax + k * dx, ay + k * dy) > 600: continue
            t = t0 + (t1 - t0) * k
            if nombre in ult and (t - ult[nombre]).total_seconds() < 1800: continue
            ult[nombre] = t
            # Sentido: alejándose de Viña (10 min después más lejos que 10 min antes) = hacia Los Andes
            antes, despues = cerca(t - dt.timedelta(minutes=10), s0), cerca(t + dt.timedelta(minutes=10), s0)
            if antes and despues: oriente = lejos_de_vina(despues[1], despues[2]) > lejos_de_vina(antes[1], antes[2])
            else: oriente = lejos_de_vina(a1, o1) > lejos_de_vina(a0, o0)
            v, tipo = tarifa(nombre, t, oriente)
            out.append((t, nombre, conc, pago, v, tipo, 'hacia Los Andes' if oriente else 'hacia Viña', s0))
    return out


def main():
    cs = cruces(puntos())
    filas = []
    for t, nombre, conc, pago, v, tipo, sentido, fuente in cs:
        filas.append([t.strftime('%Y-%m-%d %H:%M'), f'{conc} – {nombre} ({pago})', v, 0, v,
                      f'{tipo}, {sentido}, según {fuente}', '', f'recorrido:{t.isoformat()}:{nombre}'])
        print(filas[-1][:6])
    tot = {}
    for f in filas: tot[f[1]] = tot.get(f[1], 0) + f[2]
    print(json.dumps(tot, ensure_ascii=False, indent=1), 'total', sum(tot.values()))
    if '--no-subir' in sys.argv: return
    conf = json.load(open(os.path.expanduser('~/.config/thecat/webapp.json')))
    req = urllib.request.Request(conf['url'], data=json.dumps({'clave': conf['clave'], 'peajesRecorridos': filas}).encode(),
                                 headers={'Content-Type': 'application/json'})
    print(json.loads(urllib.request.urlopen(req, timeout=300).read()))


if __name__ == '__main__':
    main()
