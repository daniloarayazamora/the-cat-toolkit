#!/usr/bin/env python3
"""
Resumen de un viaje grabado con The Cat CAN (19-dic, pedido del usuario: que el análisis no dependa de Claude).

Lee los can_*.csv.gz de una carpeta, alinea la hora (reloj de la sonda + desfase del teléfono), decodifica las señales
ya descifradas del JAC e-JS1 y escribe un resumen corto por tramo (grabación continua) más un CSV de 1 Hz para graficar.

Señales (ver memoria del proyecto / manual):
  SOC % = 0x44A b0 / 2 · velocidad = 0x212 b5-6 BE × 0,00289 · voltaje = 0x013 b4-5 BE / 10
  batería (0x236): voltaje = b4-5 BE / 10 · corriente = (b6-7 BE − 3000) / 10 A, positiva = descarga
  cargador a bordo (0x013): voltaje b4-5 / 10 · corriente de carga b6-7 × 0,01 A
  tiempo para llenar ≈ 0x235 b3 × 5 min

Uso: tools/can_analizar.py <carpeta> [--eventos]   (--eventos: bytes que cambian pocas veces, para la prueba de controles)
"""
import collections, datetime as dt, glob, math, os, sys, zlib


MARCAS = []   # (hora, etiqueta) de la prueba de controles (The Cat CAN 1.7+)


def leer(f):
    raw = open(f, "rb").read()
    try: txt = zlib.decompressobj(16 + zlib.MAX_WBITS).decompress(raw).decode(errors="replace")
    except Exception: return [], []
    C, G = [], []
    for l in txt.splitlines():
        p = l.split(",")
        if p[0] == "C" and len(p) >= 6 and len(p[5]) == 16:
            try: C.append((int(p[1]), int(p[2]), p[3], bytes.fromhex(p[5])))
            except ValueError: pass
        elif p[0] == "M" and len(p) >= 3:
            try: MARCAS.append((int(p[1]) / 1000, p[2]))
            except ValueError: pass
        elif p[0] == "G" and len(p) >= 7:
            try: G.append((int(p[1]) / 1000, float(p[2]), float(p[3]), float(p[4]), float(p[5])))
            except ValueError: pass
    if not C: return [], G
    offs = sorted(a - b for a, b, _, _ in C)
    base = offs[len(offs) // 100]          # el menor retraso ≈ hora real
    # Si la sonda se reinició dentro del archivo, el desfase no sirve para esas tramas: se usa la hora del teléfono
    return [((b + base if abs(a - b - base) < 600_000 else a) / 1000, i, d) for a, b, i, d in C], G


def hav(a, b):
    R = 6371000; la1, lo1, la2, lo2 = map(math.radians, (a[0], a[1], b[0], b[1]))
    h = math.sin((la2 - la1) / 2) ** 2 + math.cos(la1) * math.cos(la2) * math.sin((lo2 - lo1) / 2) ** 2
    return 2 * R * math.asin(math.sqrt(h))


def main():
    carpeta = sys.argv[1]
    tramas, gps = [], []
    for f in sorted(glob.glob(os.path.join(carpeta, "can_*.csv.gz"))):
        c, g = leer(f); tramas += c; gps += g
    tramas.sort(); gps.sort()
    if not tramas: sys.exit("sin tramas")
    if "--eventos" in sys.argv: return eventos(tramas)

    # Serie de 1 Hz con lo último de cada señal
    seg = collections.OrderedDict()
    for t, i, d in tramas:
        s = seg.setdefault(int(t), {})
        if i == "44A": s["soc"] = d[0] / 2
        elif i == "212": s["v"] = (d[5] * 256 + d[6]) * 0.00289
        # 0x236 = batería (BMS): b4-5 voltaje /10, b6-7 corriente (x − 3000) /10 A, + descarga (19-dic: 0x013 era el cargador a bordo)
        elif i == "236": s["V"] = (d[4] * 256 + d[5]) / 10; s["I2"] = (d[6] * 256 + d[7] - 3000) / 10
        elif i == "235": s["tlleno"] = d[3] * 5
    filas, ult = [], {}
    for k in sorted(seg):
        ult.update(seg[k]); filas.append((k, dict(ult)))
    # corriente con signo: probar complemento a 2 (16 bits) — si al acelerar sale negativa, la descarga es negativa
    # tramos: cortes de más de 3 min sin tramas
    tramos, ini = [], 0
    for n in range(1, len(filas)):
        if filas[n][0] - filas[n - 1][0] > 180: tramos.append(filas[ini:n]); ini = n
    tramos.append(filas[ini:])

    out = open(os.path.join(carpeta, "resumen_1hz.csv"), "w")
    out.write("hora,soc,kmh_can,voltaje,corriente_a,potencia_kw,t_lleno_min\n")
    print(f"Grabación: {dt.datetime.fromtimestamp(filas[0][0]):%d-%m %H:%M} → {dt.datetime.fromtimestamp(filas[-1][0]):%H:%M}, "
          f"{len(tramas):,} tramas, {len(gps):,} puntos GPS")
    for tr in tramos:
        if len(tr) < 30: continue
        t0, t1 = tr[0][0], tr[-1][0]
        soc = [r["soc"] for _, r in tr if "soc" in r]
        v = [r["v"] for _, r in tr if "v" in r]
        kwh_out = kwh_in = 0.0; pmax = pmin = 0.0; km_can = 0.0
        for n in range(1, len(tr)):
            dtt = tr[n][0] - tr[n - 1][0]
            if dtt > 5: continue
            r = tr[n][1]
            if "V" in r and "I2" in r:
                p = r["V"] * r["I2"] / 1000
                pmax, pmin = max(pmax, p), min(pmin, p)
                if p > 0: kwh_out += p * dtt / 3600
                else: kwh_in += -p * dtt / 3600
            if "v" in r: km_can += r["v"] * dtt / 3600
        g = [x for x in gps if t0 <= x[0] <= t1]
        km_gps = sum(hav(g[n - 1][1:3], g[n][1:3]) for n in range(1, len(g)) if g[n][0] - g[n - 1][0] < 10) / 1000
        print(f"\nTramo {dt.datetime.fromtimestamp(t0):%H:%M}–{dt.datetime.fromtimestamp(t1):%H:%M} ({(t1 - t0) / 60:.0f} min)")
        if soc: print(f"  SOC {soc[0]:.1f} → {soc[-1]:.1f} %  (−{soc[0] - soc[-1]:.1f})")
        print(f"  distancia: CAN {km_can:.1f} km · GPS {km_gps:.1f} km · vel. máx CAN {max(v) if v else 0:.0f} km/h")
        print(f"  energía (V×I, batería 0x236, + descarga): + {kwh_out:.2f} kWh / − {kwh_in:.2f} kWh · potencia {pmin:.1f} … {pmax:.1f} kW")
        if km_can > 1: print(f"  consumo: {(kwh_out - kwh_in) / km_can * 100:.1f} kWh/100 km"
                             "")
        if soc and km_can > 1 and soc[0] > soc[-1]: print(f"  km por % de SOC: {km_can / (soc[0] - soc[-1]):.2f}")
        for k, r in tr:
            if "V" in r:
                p = r["V"] * r.get("I2", 0) / 1000
                out.write(f"{dt.datetime.fromtimestamp(k):%H:%M:%S},{r.get('soc','')},{r.get('v',0):.1f},{r['V']:.1f},"
                          f"{r.get('I2',0):.2f},{p:.2f},{r.get('tlleno','')}\n")
    out.close()
    print(f"\nSerie de 1 Hz: {os.path.join(carpeta, 'resumen_1hz.csv')}")


def eventos(tramas):
    """Bytes que cambian pocas veces (≤ 12) en la grabación: candidatos a freno, luces, marcha, puertas."""
    por = collections.defaultdict(list)
    for t, i, d in tramas: por[i].append((t, d))
    res = []
    for i, L in por.items():
        for b in range(8):
            cambios, prev = [], None
            for t, d in L:
                if prev is not None and d[b] != prev: cambios.append((t, prev, d[b]))
                prev = d[b]
            if 1 <= len(cambios) <= 12:
                res.append((cambios[0][0], i, b, cambios))
    for t, m in sorted(MARCAS): print(f"MARCA {dt.datetime.fromtimestamp(t):%H:%M:%S} {m}")
    for _, i, b, c in sorted(res):
        print(f"0x{i} b{b}: " + "  ".join(f"{dt.datetime.fromtimestamp(t):%H:%M:%S} {a:02X}→{z:02X}" for t, a, z in c))


if __name__ == "__main__":
    main()
