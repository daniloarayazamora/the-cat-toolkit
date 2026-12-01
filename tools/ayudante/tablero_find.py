"""Misma lógica que Tablero.find (ayudante), para validar con fotos del auto: lista las pantallas encendidas.
Uso: ~/.local/opt/ayvenv/bin/python -I tools/ayudante/tablero_find.py foto.jpg [...]"""
import sys
from collections import deque

import numpy as np
from PIL import Image

for f in sys.argv[1:]:
    im = Image.open(f).convert('RGB')
    im = im.resize((im.width // 8, im.height // 8))
    a = np.asarray(im, dtype=np.int32)
    lum = (a[..., 0] * 3 + a[..., 1] * 6 + a[..., 2]) // 10
    h, w = lum.shape
    thr = max(45, int(np.sort(lum.ravel())[int(lum.size * 0.995)]) // 2)
    seen = np.zeros_like(lum, bool)
    out = []
    for y0s in range(h):
        for x0s in range(w):
            if seen[y0s, x0s] or lum[y0s, x0s] < thr:
                continue
            q = deque([(y0s, x0s)]); seen[y0s, x0s] = True
            x0 = x1 = x0s; y0 = y1 = y0s
            while q:
                cy, cx = q.popleft()
                x0, x1, y0, y1 = min(x0, cx), max(x1, cx), min(y0, cy), max(y1, cy)
                for dy in range(-2, 3):
                    for dx in range(-2, 3):
                        ny, nx = cy + dy, cx + dx
                        if 0 <= ny < h and 0 <= nx < w and not seen[ny, nx] and lum[ny, nx] >= thr:
                            seen[ny, nx] = True; q.append((ny, nx))
            bw, bh = x1 - x0 + 1, y1 - y0 + 1
            if bw * bh / (w * h) < 0.002 or bw < bh:
                continue
            d = ((x0 + bw / 2) / w - .5) ** 2 + ((y0 + bh / 2) / h - .5) ** 2
            out.append((round(d, 3), [round(v * 1000) for v in (x0 / w, y0 / h, bw / w, bh / h)]))
    print(f, 'umbral', thr, sorted(out)[:3])
