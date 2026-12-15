#!/usr/bin/env python3
"""
Forma de los resaltos desde la señal cruda del Moto (15-dic). Lee ~/thecat-analisis/moto_privado/resaltos_senal/*.csv.gz
(las baja el copiloto) y escribe ~/thecat-analisis/moto_privado/resaltos_forma.csv.

Pasada LENTA (< 9 km/h): a paso de hombre la suspensión casi no trabaja y el auto se inclina siguiendo el resalto.
  cabeceo θ(t) ≈ (z_delantera(t) − z_trasera(t)) / distancia entre ejes
  Sube la rueda delantera → joroba de un signo; después la trasera → joroba del signo contrario, con la misma forma.
  El tiempo entre las dos = distancia entre ejes / velocidad (velocidad exacta, sin GPS). Con eso:
  alto(x) = θ · distancia entre ejes, x = velocidad · t → alto máximo, largo y tipo (redondeado, meseta, goma).
  El eje de cabeceo sale de la orientación del teléfono en el auto (arriba × adelante) o, si no está, del eje en que
  más gira el giroscopio durante la pasada.
Pasada NORMAL: por ahora solo resume (golpe, duración del empujón); el ajuste del modelo de suspensión (cuarto de auto)
  se agrega cuando haya pasadas suficientes.

Uso: resaltos_perfil.py            (todas)      resaltos_perfil.py --prueba   (pasada sintética para validar)
"""
import csv, glob, gzip, math, os, sys

WB = 2.39            # distancia entre ejes del e-JS1 (m)
A = os.path.expanduser("~/thecat-analisis/moto_privado")


def leer(f):
    op = gzip.open if f.endswith(".gz") else open
    with op(f, "rt") as fh:
        head = fh.readline()[2:].split()
        meta = dict(x.split("=", 1) for x in head if "=" in x)
        next(fh)
        acc, gyr = [], []
        for t, k, x, y, z in csv.reader(fh):
            (gyr if k == "g" else acc).append((int(t), float(x), float(y), float(z)))
    return meta, acc, gyr


def vec(s):
    return tuple(float(v) for v in s.split(";")) if s else None


def cruz(a, b): return (a[1]*b[2]-a[2]*b[1], a[2]*b[0]-a[0]*b[2], a[0]*b[1]-a[1]*b[0])
def punto(a, b): return sum(x*y for x, y in zip(a, b))
def unit(a):
    n = math.sqrt(punto(a, a)); return tuple(x/n for x in a)


def eje_cabeceo(meta, gyr):
    up, fw = vec(meta.get("up", "")), vec(meta.get("adelante", ""))
    if up and fw: return unit(cruz(up, fw)), "orientación calibrada"
    # Eje principal del giro (potencia del giroscopio): el cabeceo domina al pasar lento por un resalto
    m = [[sum(g[i+1]*g[j+1] for g in gyr) for j in range(3)] for i in range(3)]
    v = (1.0, 0.3, 0.1)
    for _ in range(50): v = unit(tuple(sum(m[i][j]*v[j] for j in range(3)) for i in range(3)))
    return v, "eje principal del giro"


def lenta(meta, gyr):
    """Perfil desde el cabeceo. Devuelve dict con v, alto, largo, tipo y el perfil (x, h)."""
    ax, como = eje_cabeceo(meta, gyr)
    t = [g[0]/1000.0 for g in gyr]
    w = [punto(g[1:], ax) for g in gyr]
    # Sesgo del giroscopio: mediana de la rapidez de giro en los momentos quietos (los extremos de la ventana)
    q = sorted(w[:len(w)//6] + w[-len(w)//6:]); w = [x - q[len(q)//2] for x in w]
    th = [0.0]
    for i in range(1, len(t)): th.append(th[-1] + 0.5*(w[i]+w[i-1])*(t[i]-t[i-1]))
    # Deriva lineal: el cabeceo vuelve a cero al terminar
    n = len(th); th = [th[i] - th[-1]*i/(n-1) for i in range(n)]
    imax = max(range(n), key=lambda i: th[i]); imin = min(range(n), key=lambda i: th[i])
    if imin < imax: th = [-x for x in th]; imax, imin = imin, imax       # la delantera va primero
    if not (imax < imin): return None
    dt = t[imin] - t[imax]
    if dt <= 0.2: return None
    v = WB / dt
    pico = th[imax]
    # Joroba delantera: desde que el cabeceo supera el 5 % del pico hasta que vuelve a cruzar 0 hacia la trasera
    a = imax
    while a > 0 and th[a] > 0.05*pico: a -= 1
    b = imax
    while b < n-1 and th[b] > 0.05*pico and t[b] < t[imax] + dt: b += 1
    perfil = [(v*(t[i]-t[a]), th[i]*WB) for i in range(a, b+1)]
    largo = v*(t[b]-t[a]); alto = pico*WB
    # Tipo: meseta si el tramo sobre el 85 % del alto es largo; goma si es corto
    sobre = sum(1 for i in range(a, b+1) if th[i] > 0.85*pico) / max(1, b-a+1)
    tipo = "goma" if largo < 0.8 else ("meseta" if sobre > 0.45 else "redondeado")
    return dict(v_kmh=v*3.6, alto_cm=alto*100, largo_m=largo, tipo=tipo, eje=como, perfil=perfil)


def normal(meta, acc):
    up = vec(meta.get("up", ""))
    g = up and unit(up)
    vals = []
    for t, x, y, z in acc:
        a = (x, y, z)
        vert = punto(a, g) - 9.81 if g else math.sqrt(punto(a, a)) - 9.81
        vals.append((t, vert))
    pk = max(vals, key=lambda p: abs(p[1]))
    return dict(golpe=abs(pk[1]), t_golpe_ms=pk[0])


def todas():
    fs = sorted(glob.glob(os.path.join(A, "resaltos_senal", "*.csv.gz")))
    out = os.path.join(A, "resaltos_forma.csv")
    with open(out, "w", newline="") as fh:
        w = csv.writer(fh); w.writerow(["archivo", "id", "osm", "lat", "lon", "v_gps_kmh", "tipo_pasada", "v_kmh", "alto_cm", "largo_m", "forma", "golpe"])
        for f in fs:
            meta, acc, gyr = leer(f); vg = float(meta.get("v_gps", "0"))
            base = [os.path.basename(f), meta.get("id"), meta.get("osm"), meta.get("lat"), meta.get("lon"), f"{vg*3.6:.1f}"]
            if vg < 2.5 and gyr:
                r = lenta(meta, gyr)
                if r:
                    w.writerow(base + ["lenta", f"{r['v_kmh']:.1f}", f"{r['alto_cm']:.1f}", f"{r['largo_m']:.2f}", r["tipo"], ""])
                    print(f"{meta.get('id')}: {r['tipo']}, {r['alto_cm']:.0f} cm × {r['largo_m']:.1f} m (a {r['v_kmh']:.1f} km/h)")
                    continue
            n = normal(meta, acc)
            w.writerow(base + ["normal", "", "", "", "", f"{n['golpe']:.2f}"])
    print(f"{len(fs)} pasadas → {out}")


def prueba():
    """Pasada sintética: lomo redondeado de 9 cm × 2,0 m a 4 km/h, con ruido y sesgo de giroscopio, en ejes girados."""
    import random
    random.seed(1)
    h, L, v = 0.09, 2.0, 4/3.6
    def z(x): return h*math.sin(math.pi*x/L)**2 if 0 <= x <= L else 0.0
    eje = unit((0.2, 0.95, 0.25))             # eje de cabeceo en ejes del teléfono (desconocido para el análisis)
    gyr, dt = [], 0.01; prev = 0.0
    for i in range(int(16/dt)):
        t = i*dt; x = v*(t-4.0)
        th = (z(x) - z(x - WB))/WB
        wv = (th - prev)/dt if i else 0.0; prev = th
        wv += 0.002 + random.gauss(0, 0.004)
        gyr.append((int((t-6)*1000), wv*eje[0], wv*eje[1], wv*eje[2]))
    r = lenta({}, gyr)
    print(f"real: redondeado 9,0 cm × 2,00 m a 4,0 km/h\nmedido: {r['tipo']} {r['alto_cm']:.1f} cm × {r['largo_m']:.2f} m a {r['v_kmh']:.2f} km/h ({r['eje']})")


if __name__ == "__main__":
    prueba() if "--prueba" in sys.argv else todas()
