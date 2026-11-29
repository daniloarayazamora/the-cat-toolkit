"""Nivel Power/Charge por 'relleno' de la franja interior del anillo (0 = delgado, ~1 = tramo grueso)."""
import json, math, sys
sys.path.insert(0, 'analisis')
from anillo import A, B
from PIL import Image

SPAN = 150.0   # grados de arco desde el "0" (180°) hasta el "100%" (~30°)

def band(px, size, cx, cy, s, tdeg, f0, f1, n=5):
    t = math.radians(tdeg); v = []
    for i in range(n):
        f = f0 + (f1 - f0) * i / (n - 1)
        x = int(cx + s * A * f * math.cos(t)); y = int(cy - s * B * f * math.sin(t))
        if 0 <= x < size[0] and 0 <= y < size[1]: v.append(px[x, y])
    return sum(v) / len(v) if v else 0

def fill(px, size, cx, cy, s, tdeg):
    ring = band(px, size, cx, cy, s, tdeg, 0.97, 1.03, 3)
    inner = band(px, size, cx, cy, s, tdeg, 0.82, 0.90)
    bg = band(px, size, cx, cy, s, tdeg, 0.66, 0.72, 3)
    return (inner - bg) / max(ring - bg, 1)

def level(px, size, cx, cy, s, sign):
    last = 180; miss = 0
    for td in range(175, 29, -5):
        if sign < 0 and 165 <= td <= 172: continue          # el "0" del tablero tapa esa zona del arco inferior
        if fill(px, size, cx, cy, s, sign * td) > 0.5: last = td; miss = 0
        else:
            miss += 1
            if miss > 1: break
    return round(100 * (180 - last) / SPAN)

def run(video):
    res = json.load(open(f'analisis/serie_{video}.json')); out = []
    for r in res:
        g = Image.open(r['file']).convert('L'); px = g.load()
        p = level(px, g.size, r['cx'], r['cy'], r['s'], 1)
        c = level(px, g.size, r['cx'], r['cy'], r['s'], -1)
        out.append(dict(t=r['t'], power=p, charge=c, sharp=round(r['sharp'])))
    json.dump(out, open(f'analisis/nivel_{video}.json', 'w'))
    return out

if __name__ == '__main__':
    for o in run(sys.argv[1]):
        if o['t'] % 2 == 0: print(f"{o['t']:5.0f}s P={o['power']:3d} C={o['charge']:3d}", end=' |')
