import sys, glob, math, json
sys.path.insert(0, 'analisis')
from anillo import *

def global_search(px, size):
    w, h = size; best = (-1, None)
    for s in (0.95, 1.05):
        for cx in range(120, w - 120, 12):
            for cy in range(90, h - 90, 12):
                sc = ring_score(px, size, cx, cy, s, 36)
                if sc > best[0]: best = (sc, (cx, cy))
    return best[1]

def run(video):
    fs = sorted(glob.glob(f'gauge_{video}/g_*.jpg')); res = []; guess = None
    for i, p in enumerate(fs):
        g, px, size = load(p)
        if guess is None or i % 20 == 0:
            guess = global_search(px, size)
        r = measure(p, guess)
        guess = (r['cx'], r['cy'])
        r['t'] = i / 2.0; r['file'] = p
        res.append(r)
    json.dump(res, open(f'analisis/serie_{video}.json', 'w'))
    print(video, len(res))

run(sys.argv[1])
