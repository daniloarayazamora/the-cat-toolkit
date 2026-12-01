"""Aclara la foto del Ayudante (suaviza ruido, estira contraste) y la gira a vertical: deja ver.jpg."""
import sys
import numpy as np
from PIL import Image, ImageFilter
src, dst = sys.argv[1], sys.argv[2]
im = Image.open(src).convert('L').filter(ImageFilter.GaussianBlur(2))
a = np.asarray(im, dtype=np.float32)
lo, hi = np.percentile(a, 2), np.percentile(a, 99.5)
o = Image.fromarray(np.clip((a - lo) / max(hi - lo, 1) * 255, 0, 255).astype(np.uint8)).rotate(-90, expand=True)
o.thumbnail((1400, 1900)); o.save(dst, quality=92)
