"""Modelo de consumo de bencina de un Kia Morning 1.0 mecánico, segundo a segundo, para comparar con el auto eléctrico.

Física: potencia en las ruedas = inercia + pendiente + rodadura + aire. El motor a bencina:
  - detenido: consume en ralentí (IDLE g/s), y en ciudad pasa mucho tiempo así;
  - frenando o bajando (potencia negativa): corta inyección sobre 15 km/h y no recupera nada (no regenera);
  - avanzando: IDLE + potencia positiva × B (g por kJ en las ruedas).
IDLE y B se calibran para dar exactamente las cifras oficiales (ficha Kia Chile, ciclo NEDC: urbano 15,2 km/l,
extraurbano 24,4 km/l; el mixto, 20,0, sale solo: 19,9). Las cifras oficiales son de laboratorio y en la calle se
gasta algo más, así que el ahorro que resulta es un piso, no una cifra inflada.
La app usa el mismo modelo (viajes/…/Gasoline.kt); aquí se prueba y se estima la historia.
"""

MASA = 1040.0          # kg: Morning 1.0 MT (~940 kg) + conductor y algo de carga
CRR = 0.010            # rodadura
CDA = 0.68             # Cd 0,33 × 2,05 m²
RHO = 1.20             # aire, kg/m³
G = 9.81
DENSIDAD = 0.745       # kg/l de bencina
OFICIAL = {'urbano': 15.2, 'extraurbano': 24.4}   # km/l


def nedc():
    """Ciclo NEDC: 4 × ECE-15 (urbano) + EUDC (extraurbano), velocidad en km/h por segundo."""
    def perfil(puntos):
        v = []
        for (t0, v0), (t1, v1) in zip(puntos, puntos[1:]):
            v += [v0 + (v1 - v0) * (t - t0) / (t1 - t0) for t in range(t0, t1)]
        return v
    ece = perfil([(0, 0), (11, 0), (15, 15), (23, 15), (28, 0), (49, 0), (61, 32), (85, 32), (96, 0), (117, 0),
                  (143, 50), (155, 50), (163, 35), (176, 35), (188, 0), (195, 0)])
    eudc = perfil([(0, 0), (20, 0), (61, 70), (111, 70), (119, 50), (188, 50), (201, 70), (251, 70), (286, 100),
                   (316, 100), (336, 120), (346, 120), (380, 0), (400, 0)]) + [0]
    return ece * 4 + [0], eudc


def gramos(vel_kmh, pendiente=None, idle=None, b=None):
    """Gramos de bencina para velocidades (km/h, una por segundo) y pendiente (fracción por segundo, opcional)."""
    idle = IDLE if idle is None else idle
    b = B if b is None else b
    total = 0.0
    for i in range(1, len(vel_kmh)):
        v0, v1 = vel_kmh[i - 1] / 3.6, vel_kmh[i] / 3.6
        v = (v0 + v1) / 2
        if v < 0.3:
            total += idle                                   # detenido, en ralentí
            continue
        sen = pendiente[i] if pendiente else 0.0
        p = (MASA * (v1 - v0) + MASA * G * sen + CRR * MASA * G + 0.5 * RHO * CDA * v * v) * v / 1000   # kW
        if p <= 0:
            total += 0 if v * 3.6 > 15 else idle            # corte de inyección al frenar o bajar
        else:
            total += idle + b * p
    return total


def km(vel_kmh):
    return sum((vel_kmh[i - 1] + vel_kmh[i]) / 2 / 3.6 for i in range(1, len(vel_kmh))) / 1000


def litros(vel_kmh, pendiente=None):
    return gramos(vel_kmh, pendiente) / DENSIDAD / 1000


def calibrar():
    """IDLE y B que reproducen las cifras oficiales (dos ecuaciones lineales, dos incógnitas)."""
    ece, eudc = nedc()
    (a1, b1, c1), (a2, b2, c2) = [
        (gramos(v, idle=1, b=0), gramos(v, idle=0, b=1), km(v) / kml * DENSIDAD * 1000)
        for v, kml in ((ece, OFICIAL['urbano']), (eudc, OFICIAL['extraurbano']))]
    det = a1 * b2 - a2 * b1
    return (c1 * b2 - c2 * b1) / det, (a1 * c2 - a2 * c1) / det


IDLE, B = calibrar()

if __name__ == '__main__':
    ece, eudc = nedc()
    print(f'IDLE = {IDLE:.4f} g/s ({IDLE * 3600 / DENSIDAD / 1000:.2f} l/h en ralentí) · B = {B:.4f} g/kJ')
    for nombre, v in (('urbano', ece), ('extraurbano', eudc), ('mixto', ece + eudc)):
        print(f'{nombre}: {km(v) / litros(v):.1f} km/l')
    for vc in (30, 50, 80, 100, 120):
        v = [vc] * 600
        print(f'{vc} km/h parejo: {km(v) / litros(v):.1f} km/l')


# ------------------------------------------------------------ viajes grabados por la app (CSV de 1 fila por segundo)

import math, os, zlib
DEM_DIR = os.path.join(os.path.dirname(__file__), '..', 'datos', 'dem')
_dem = {}


def altura(lat, lon):
    """Altura del terreno (Copernicus ~30 m, bloques de tools/dem_bloques.py), o None."""
    f, c = math.floor(lat / 0.25), math.floor(lon / 0.25)
    k = f'{f}_{c}'
    if k not in _dem:
        p = os.path.join(DEM_DIR, k + '.dem')
        _dem[k] = zlib.decompress(open(p, 'rb').read()) if os.path.exists(p) else None
    b = _dem[k]
    if b is None:
        return None
    n = 900
    y = ((f + 1) * 0.25 - lat) / 0.25 * n - 0.5
    x = (lon - c * 0.25) / 0.25 * n - 0.5
    x0, y0 = min(max(int(math.floor(x)), 0), n - 2), min(max(int(math.floor(y)), 0), n - 2)
    fx, fy = min(max(x - x0, 0), 1), min(max(y - y0, 0), 1)
    def v(i, j):
        o = 2 * (j * n + i); r = (b[o] << 8) | b[o + 1]
        return r - 65536 if r > 32767 else r
    return (v(x0, y0) * (1 - fx) * (1 - fy) + v(x0 + 1, y0) * fx * (1 - fy) +
            v(x0, y0 + 1) * (1 - fx) * fy + v(x0 + 1, y0 + 1) * fx * fy)


def suavizar(xs, ventana):
    m = ventana // 2
    return [sum(xs[max(0, i - m):i + m + 1]) / len(xs[max(0, i - m):i + m + 1]) for i in range(len(xs))]


def preparar(filas):
    """De las filas del CSV: velocidad suavizada (km/h, 1 por s, aceleración acotada) y pendiente desde el DEM."""
    vel, lat, lon = [], [], []
    ult = (0.0, None, None)
    for r in filas:
        v = r.get('vel_tablero_kmh') or r.get('vel_gps_kmh')
        la, lo = r.get('lat'), r.get('lon')
        ult = (float(v) if v else ult[0], float(la) if la else ult[1], float(lo) if lo else ult[2])
        vel.append(ult[0]); lat.append(ult[1]); lon.append(ult[2])
    vel = suavizar(vel, 5)
    for i in range(1, len(vel)):                               # un auto normal no pasa de ±3 m/s²
        vel[i] = min(max(vel[i], vel[i - 1] - 10.8), vel[i - 1] + 10.8)
    # Pendiente: altura del terreno a lo largo del camino, cada ~1 s, suavizada en ~150 m
    alt = [altura(a, b) if a is not None else None for a, b in zip(lat, lon)]
    if sum(a is not None for a in alt) < len(alt) * 0.8:
        return vel, None
    ult = next(a for a in alt if a is not None)
    alt = [ult := (a if a is not None else ult) for a in alt]
    dist = [0.0]
    for i in range(1, len(vel)):
        dist.append(dist[-1] + (vel[i] + vel[i - 1]) / 2 / 3.6)
    pend = [0.0] * len(vel)
    j = 0
    for i in range(len(vel)):                                  # pendiente media en ±75 m
        a = i
        while a > 0 and dist[i] - dist[a] < 75: a -= 1
        b = i
        while b < len(vel) - 1 and dist[b] - dist[i] < 75: b += 1
        d = dist[b] - dist[a]
        pend[i] = max(-0.15, min(0.15, (alt[b] - alt[a]) / d)) if d > 50 else 0.0
    return vel, pend
