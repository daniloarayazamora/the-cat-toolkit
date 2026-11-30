#!/usr/bin/env python3
"""Historia de "bencina equivalente" (Kia Morning 1.0) para la planilla, desde antes de que la app la mida sola.

Arma dos cosas y las sube a la web app del script (google_apps_script/bencina.gs):
  1. Precio de la 93 por semana desde ene-2025: cambios semanales de ENAP (tools/enap_93_semanal.csv) hacia atrás
     desde el precio de hoy de la región (Bencina en Línea). Coincide con los promedios mensuales publicados ±2 %.
  2. Km y litros por día, según lo que haya para cada período:
       - viajes grabados por la app (CSV segundo a segundo): modelo físico con la pendiente del terreno (morning.py);
       - cronología de Google Maps (Rutas.json): cada trayecto en auto con su velocidad media, con la curva
         km/l ↔ velocidad media ajustada a los viajes grabados;
       - el resto (sin cronología ni app): kWh cargados × km por kWh de los meses con cronología, a los km/l medios.
Odómetro: el script ajusta los km estimados (cronología y kWh) a la última lectura del odómetro (pestaña Odómetro,
que llena la app con la cámara, o Config odometro_manual); aquí se sube la historia sin ajustar.
Uso: python3 tools/bencina_historia.py [--odometro AAAA-MM-DD:KM]   (config de la web app en ~/.config/thecat/webapp.json)
"""
import csv, collections, datetime as dt, glob, json, os, re, sys, urllib.parse, urllib.request

sys.path.insert(0, os.path.dirname(__file__))
import morning as M

AQUI = os.path.dirname(os.path.abspath(__file__))
VIAJES = os.path.expanduser('~/Documentos/Electricidad/viajes_moto')
RUTAS = os.path.expanduser('~/Documentos/Electricidad/Rutas.json')
TZ = dt.timezone(dt.timedelta(hours=-3))


def web(conf, params=None, datos=None):
    url = conf['url'] + ('?' + urllib.parse.urlencode(params) if params else '')
    req = urllib.request.Request(url, data=json.dumps(datos).encode() if datos else None,
                                 headers={'Content-Type': 'application/json'} if datos else {})
    with urllib.request.urlopen(req, timeout=360) as r:
        return json.loads(r.read().decode())


def precio_region_hoy():
    req = urllib.request.Request('https://api.bencinaenlinea.cl/api/busqueda_estacion_filtro', headers={'User-Agent': 'Mozilla/5.0'})
    raw = urllib.request.urlopen(req, timeout=60).read()
    if raw[:2] == b'\x1f\x8b':
        import gzip; raw = gzip.decompress(raw)
    d = json.loads(raw.decode())['data']
    def prom(f):
        ps = [float(c['precio']) for e in d if f(e) for c in e.get('combustibles') or []
              if c['nombre_corto'] == '93' and c.get('precio') and 500 < float(c['precio']) < 5000]
        return sum(ps) / len(ps)
    return prom(lambda e: str(e.get('region') or '').startswith('Valparaíso')), prom(lambda e: True)


def precios():
    region, nacional = precio_region_hoy()
    cambios = [(dt.date.fromisoformat(r['fecha']), float(r['cambio_clp_l'])) for r in csv.DictReader(open(os.path.join(AQUI, 'enap_93_semanal.csv')))]
    fechas = [dt.date(2025, 1, 1)] + [f for f, c in cambios if c]
    filas = []
    for f in fechas:
        p = region - sum(c for g, c in cambios if g > f)
        filas.append([f.isoformat(), round(p), 'ENAP (cambios semanales hacia atrás desde el precio de hoy)'])
    return filas, round(region), round(nacional)


def curva(puntos):
    """L/100 km = a + b/v + c·v² (mínimos cuadrados ponderados por km)."""
    X = [(1, 1 / v, v * v) for v, _, _ in puntos]; y = [l for _, l, _ in puntos]; w = [k for *_, k in puntos]
    A = [[sum(w[i] * X[i][r] * X[i][c] for i in range(len(X))) for c in range(3)] + [sum(w[i] * X[i][r] * y[i] for i in range(len(X)))] for r in range(3)]
    for i in range(3):
        p = max(range(i, 3), key=lambda r: abs(A[r][i])); A[i], A[p] = A[p], A[i]
        for r in range(3):
            if r != i:
                f = A[r][i] / A[i][i]; A[r] = [A[r][c] - f * A[i][c] for c in range(4)]
    a, b, c = (A[i][3] / A[i][i] for i in range(3))
    return lambda v: a + b / max(v, 3) + c * v * v


def main():
    conf = json.load(open(os.path.expanduser('~/.config/thecat/webapp.json')))
    dia = collections.defaultdict(lambda: [0.0, 0.0])      # (fecha, fuente) → [km, litros]

    # 1) Viajes grabados por la app
    puntos, primero = [], None
    for f in sorted(glob.glob(os.path.join(VIAJES, '*.csv'))):
        filas = list(csv.DictReader(open(f)))
        if not filas: continue
        vel, pend = M.preparar(filas)
        k = M.km(vel)
        if k < 0.3: continue
        l = M.litros(vel, pend)
        fecha = dt.datetime.fromtimestamp(int(filas[0]['utc']), TZ).date()
        primero = min(primero or fecha, fecha)
        dia[(fecha.isoformat(), 'viajes grabados')][0] += k; dia[(fecha.isoformat(), 'viajes grabados')][1] += l
        while len(vel) > 1 and vel[-1] < 1: vel.pop()
        if k >= 1: puntos.append((k / (len(vel) / 3600), l / k * 100, k))
    l100 = curva(puntos)

    # 2) Cronología de Google Maps (trayectos en auto)
    segs = json.load(open(RUTAS))['semanticSegments']
    crono_ini = crono_fin = None
    for s in segs:
        a = s.get('activity') or {}
        if (a.get('topCandidate') or {}).get('type') != 'IN_PASSENGER_VEHICLE': continue
        t0, t1 = dt.datetime.fromisoformat(s['startTime']), dt.datetime.fromisoformat(s['endTime'])
        k = a.get('distanceMeters', 0) / 1000
        h = (t1 - t0).total_seconds() / 3600
        if k < 0.3 or h <= 0: continue
        fecha = t0.date()
        if primero and fecha >= primero: continue
        crono_ini = min(crono_ini or fecha, fecha); crono_fin = max(crono_fin or fecha, fecha)
        v = min(k / h, 120)
        dia[(fecha.isoformat(), 'cronología')][0] += k; dia[(fecha.isoformat(), 'cronología')][1] += k * l100(v) / 100

    # 3) kWh cargados, donde no hay ni cronología ni app
    cargas = web(conf, {'clave': conf['clave'], 'accion': 'tabla', 'nombre': 'Cargas'})['filas']
    h = cargas[0]; ii, ik = h.index('Inicio'), h.index('kWh')
    kwh_dia = collections.defaultdict(float)
    for r in cargas[1:]:
        m = re.search(r'(\d{2})-(\d{2})-(\d{4})', r[ii]) or re.search(r'(\d{4})-(\d{2})-(\d{2})', r[ii])
        if not m or not r[ik]: continue
        g = m.groups()
        fecha = dt.date(int(g[2]), int(g[1]), int(g[0])) if len(g[0]) == 2 else dt.date(int(g[0]), int(g[1]), int(g[2]))
        kwh_dia[fecha] += float(r[ik].replace('.', '').replace(',', '.')) if r[ik].count(',') else float(r[ik])
    km_crono = sum(v[0] for (f, fu), v in dia.items() if fu == 'cronología')
    l_crono = sum(v[1] for (f, fu), v in dia.items() if fu == 'cronología')
    kwh_crono = sum(v for f, v in kwh_dia.items() if crono_ini <= f <= crono_fin)
    km_por_kwh, kml = km_crono / kwh_crono, km_crono / l_crono
    for f, kwh in kwh_dia.items():
        if crono_ini <= f <= crono_fin or (primero and f >= primero): continue
        dia[(f.isoformat(), 'kWh')][0] += kwh * km_por_kwh; dia[(f.isoformat(), 'kWh')][1] += kwh * km_por_kwh / kml

    # Ajuste al odómetro: todo lo estimado se escala en la misma proporción (no se sabe en qué meses faltan km)
    # (El script lo hace solo con la última lectura de la pestaña Odómetro o Config odometro_manual; esto es solo
    #  para mirar el efecto aquí: lo que se sube es la historia SIN ajustar.)
    odo = next((a.split('=', 1)[1] if '=' in a else sys.argv[sys.argv.index(a) + 1] for a in sys.argv if a.startswith('--odometro')), None)
    crudo = {k: list(v) for k, v in dia.items()}
    if odo:
        f_odo, km_odo = odo.split(':'); km_odo = float(km_odo)
        medido = sum(k for (f, fu), (k, l) in dia.items() if f <= f_odo and fu == 'viajes grabados')
        estimado = sum(k for (f, fu), (k, l) in dia.items() if f <= f_odo and fu != 'viajes grabados')
        factor = (km_odo - medido) / estimado
        print(f'odómetro {km_odo:.0f} km al {f_odo}: estimado {estimado + medido:.0f} km → los km estimados × {factor:.3f}')
        for (f, fu), v in dia.items():
            if fu != 'viajes grabados': v[0] *= factor; v[1] *= factor
    print(f'km totales: {sum(v[0] for v in dia.values()):.0f}')
    historia = [[f, round(k, 1), round(l, 2), fu] for (f, fu), (k, l) in sorted(crudo.items())]
    p, region, nacional = precios()
    print(f'cronología {crono_ini}…{crono_fin}: {km_crono:.0f} km, {km_crono / l_crono:.1f} km/l · {km_por_kwh:.2f} km por kWh cargado')
    print(f'viajes grabados desde {primero} · precio hoy región {region} (nacional {nacional})')
    por = collections.Counter()
    for f, k, l, fu in historia: por[fu] += l
    print('litros por fuente:', {k: round(v) for k, v in por.items()})
    r = web(conf, datos={'clave': conf['clave'], 'precios': p, 'historia': historia})
    print(r)


if __name__ == '__main__':
    main()
