import json, sys, statistics as st
REF = {'v1': (0, 12), 'v2': (210, 262)}   # tramos con el auto detenido (anillo delgado)
def levels(video, sharp_min=280, thr=1.3):
    res = json.load(open(f'analisis/serie_{video}.json'))
    a, b = REF[video]; ref = [r for r in res if a <= r['t'] <= b and r['sharp'] >= sharp_min]
    n = len(res[0]['up'])
    bu = [st.median(r['up'][k][1] for r in ref) for k in range(n)]
    bd = [st.median(r['dn'][k][1] for r in ref) for k in range(n)]
    out = []
    for r in res:
        ru = [w / b if b else 1 for (_, w), b in zip(r['up'], bu)]
        rd = [w / b if b else 1 for (_, w), b in zip(r['dn'], bd)]
        vals = [x for x in ru + rd if x > 0]; norm = st.median(vals) if vals else 1     # corrige desenfoque general
        def lvl(rr):
            run = miss = 0
            for k in range(1, n):
                if rr[k] / norm > thr: run = k; miss = 0
                else:
                    miss += 1
                    if miss > 1: break
            return round(100 * run / (n - 1))
        ok = r['sharp'] >= sharp_min
        out.append(dict(t=r['t'], sharp=round(r['sharp']), ok=ok, power=lvl(ru), charge=lvl(rd), file=r['file']))
    return out
if __name__ == '__main__':
    out = levels(sys.argv[1])
    for o in out:
        if o['t'] % 1 == 0: print(f"{o['t']:6.1f}s {'  ' if o['ok'] else '??'} P={o['power']:3d}%  C={o['charge']:3d}%")
