#!/bin/bash
# Espera el toque, saca 4 fotos más y promedia las 5 (más luz, menos ruido): $AYDIR/suma.jpg
H=$(dirname "$0"); AYDIR=${AYDIR:-/tmp/ayudante}
bash "$H/esperar_toque.sh" >/dev/null
cp "$AYDIR/ayfoto.jpg" "$AYDIR/s0.jpg"
for i in 1 2 3 4; do bash "$H/ay.sh" foto 250 4000 0.12 >/dev/null 2>&1; cp "$AYDIR/ayfoto.jpg" "$AYDIR/s$i.jpg"; done
~/.local/opt/ayvenv/bin/python -I - "$AYDIR" <<'PY'
import sys, numpy as np
from PIL import Image, ImageFilter
d = sys.argv[1]
a = np.mean([np.asarray(Image.open(f'{d}/s{i}.jpg').convert('L'), dtype=np.float32) for i in range(5)], axis=0)
im = Image.fromarray(np.clip(a * 8, 0, 255).astype(np.uint8)).rotate(-90, expand=True)
W, H = im.size
c = im.crop((int(W * .30), int(H * .36), int(W * .76), int(H * .94))).filter(ImageFilter.GaussianBlur(2))
b = np.asarray(c, dtype=np.float32); lo, hi = np.percentile(b, 1), np.percentile(b, 99)
Image.fromarray(np.clip((b - lo) / max(hi - lo, 1) * 255, 0, 255).astype(np.uint8)).save(f'{d}/suma.jpg', quality=92)
print('listo')
PY
