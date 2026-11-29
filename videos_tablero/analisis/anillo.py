"""Mide el anillo Power/Charge del tablero JAC e-JS1 en cuadros recortados y girados (864x700).
Para cada cuadro: busca el anillo (elipse de ejes fijos) maximizando el brillo sobre su contorno,
luego mide el grosor de la línea a lo largo del arco superior (Power) e inferior (Charge)."""
import math, sys, glob
from PIL import Image, ImageFilter, ImageStat

A, B = 104.0, 66.0          # semiejes del anillo (px) en el cuadro de referencia
T_END = 30.0                # grados: fin del arco (cerca de las flechas, lado "100%")

def load(path):
    g = Image.open(path).convert('L')
    return g, g.load(), g.size

def ring_score(px, size, cx, cy, s, n=72):
    w, h = size; tot = 0
    for i in range(n):
        t = 2 * math.pi * i / n
        x = int(cx + s * A * math.cos(t)); y = int(cy - s * B * math.sin(t))
        if not (0 <= x < w and 0 <= y < h): return -1
        if abs(math.degrees(t)) < T_END - 5 or abs(math.degrees(t) - 360) < T_END - 5: continue  # hueco derecho
        tot += px[x, y]
    return tot

def find_ring(px, size, guess=(445, 307)):
    best = (-1, None)
    for s in (0.92, 0.96, 1.0, 1.04, 1.08):
        for dx in range(-120, 121, 8):
            for dy in range(-90, 91, 8):
                sc = ring_score(px, size, guess[0] + dx, guess[1] + dy, s, 48)
                if sc > best[0]: best = (sc, (guess[0] + dx, guess[1] + dy, s))
    cx, cy, s = best[1]
    for _ in range(2):  # refinamiento fino
        for dx in range(-6, 7, 2):
            for dy in range(-6, 7, 2):
                for ds in (-0.02, 0, 0.02):
                    sc = ring_score(px, size, cx + dx, cy + dy, s + ds)
                    if sc > best[0]: best = (sc, (cx + dx, cy + dy, s + ds))
        cx, cy, s = best[1]
    return cx, cy, s

def width_at(px, size, cx, cy, s, tdeg):
    """Grosor (px) de la línea en el ángulo t: perfil radial, píxeles sobre (fondo + mitad del contraste)."""
    t = math.radians(tdeg); w, h = size
    prof = []
    for k in range(-30, 31):
        f = 1 + k / 300.0     # ±10 % del radio
        x = int(cx + s * A * f * math.cos(t)); y = int(cy - s * B * f * math.sin(t))
        prof.append(px[x, y] if 0 <= x < w and 0 <= y < h else 0)
    bg = sorted(prof)[len(prof) // 4]; pk = max(prof)
    if pk - bg < 15: return 0.0
    thr = bg + (pk - bg) * 0.5
    # largo (en px de imagen) del tramo continuo sobre el umbral alrededor del máximo
    i = prof.index(pk); a = b = i
    while a > 0 and prof[a - 1] > thr: a -= 1
    while b < len(prof) - 1 and prof[b + 1] > thr: b += 1
    rad = s * math.hypot(A * math.cos(t), B * math.sin(t))
    return (b - a + 1) * rad / 300.0

def sharpness(img):
    return ImageStat.Stat(img.filter(ImageFilter.FIND_EDGES)).var[0]

def measure(path, guess=(445, 307)):
    g, px, size = load(path)
    cx, cy, s = find_ring(px, size, guess)
    up = [(t, width_at(px, size, cx, cy, s, t)) for t in range(180, int(T_END) - 1, -5)]       # Power: 180°→30° por arriba
    dn = [(t, width_at(px, size, cx, cy, s, -t)) for t in range(180, int(T_END) - 1, -5)]      # Charge: 180°→-30° por abajo
    return dict(cx=cx, cy=cy, s=s, sharp=sharpness(g.crop((int(cx - 130), int(cy - 90), int(cx + 130), int(cy + 90)))),
                up=up, dn=dn)

if __name__ == '__main__':
    for p in sys.argv[1:]:
        r = measure(p)
        print(p, 'centro', r['cx'], r['cy'], 's=%.2f' % r['s'], 'nitidez=%.0f' % r['sharp'])
        print('  Power :', ' '.join('%.1f' % w for _, w in r['up']))
        print('  Charge:', ' '.join('%.1f' % w for _, w in r['dn']))
