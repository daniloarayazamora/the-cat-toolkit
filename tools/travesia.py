#!/usr/bin/env python3
"""
Resumen de un viaje de varios días (8-dic, "mi viaje a Punta de Choros"): junta los tramos guardados en la app
(también los de la Cronología de Google, que solo traen inicio, fin, horas y km) y arma un guion por reglas, sin IA:
la ida, la estadía y la vuelta, con el clima de esos días. Sale como guion de viaje con la clave del primer tramo,
así aparece en esa tarjeta de la lista de viajes.

Uso: travesia.py CARPETA_VIAJES DESDE HASTA "Nombre del destino"
     (CARPETA_VIAJES = files/viajes de la app, copiada con run-as; DESDE/HASTA = AAAA-MM-DD)
"""
import datetime as dt, glob, json, math, os, random, sys, time, urllib.parse, urllib.request
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import copiloto as C


def tramos(carpeta, desde, hasta):
    a = dt.datetime.fromisoformat(desde).replace(tzinfo=C.TZ); b = dt.datetime.fromisoformat(hasta).replace(tzinfo=C.TZ) + dt.timedelta(days=1)
    out = []
    for f in glob.glob(os.path.join(carpeta, "*.json")):
        t = json.load(open(f))
        ini = dt.datetime.fromtimestamp(t["inicio"] / 1000, C.TZ)
        if a <= ini < b and t.get("km", 0) >= 3 and t.get("ini_lat") and t.get("fin_lat"): out.append(t)
    return sorted(out, key=lambda t: t["inicio"])


def clima_dia(lat, lon, dia):
    """Máxima y mínima del día (archivo histórico de Open-Meteo; solo la zona redondeada a ~10 km)."""
    q = urllib.parse.urlencode(dict(latitude=round(lat, 1), longitude=round(lon, 1), start_date=dia, end_date=dia,
                                    daily="temperature_2m_max,temperature_2m_min,weather_code", timezone="America/Santiago"))
    r = json.loads(urllib.request.urlopen(urllib.request.Request("https://archive-api.open-meteo.com/v1/archive?" + q,
                                                                 headers={"User-Agent": "thecat-copiloto/1.0"}), timeout=30).read())
    d = r["daily"]
    return d["temperature_2m_max"][0], d["temperature_2m_min"][0], d["weather_code"][0]


def corto(lugar): return lugar.split(",")[0]
def _dur(m): return C._horas(round(m))
def _veces(n): return {1: "una vez", 2: "dos veces", 3: "tres veces", 4: "cuatro veces"}.get(n, f"{n} veces")
def _y(xs): return xs[0] if len(xs) == 1 else ", ".join(xs[:-1]) + " y " + xs[-1]
def kms(x): return f"{round(x):,}".replace(",", ".")
def hora(ms): return dt.datetime.fromtimestamp(ms / 1000, C.TZ).strftime("%H:%M")
def fecha(ms):
    d = dt.datetime.fromtimestamp(ms / 1000, C.TZ); return f"{C.DIAS[d.weekday()]} {d.day} de {C.MESES[d.month - 1]}"


def armar(carpeta, desde, hasta, destino=None):
    ts = tramos(carpeta, desde, hasta)
    if not ts: sys.exit("sin tramos en esas fechas")
    return armar_tramos(ts, destino)


def ciudad(lugar):
    """De "barrio, ciudad" queda la ciudad (en un viaje largo importa más que la población)."""
    return lugar.split(", ")[-1]


def armar_tramos(ts, destino=None, sufijo=""):
    """Contado día por día (8-dic): dónde partiste, por dónde pasaste, dónde cargaste y dónde terminó el día;
    los días sin viajes, juntos ("el auto descansó en…")."""
    def dia(ms): return dt.datetime.fromtimestamp(ms / 1000, C.TZ).date()
    ts = [t for t in ts if t.get("km", 0) >= 3]                # tramos de menos de 3 km no son viajes
    # Las vueltas cortas antes de partir (salir y volver al mismo punto) no son parte del viaje
    origen = (ts[0]["ini_lat"], ts[0]["ini_lon"])
    ultimo_en_origen = max(i for i, t in enumerate(ts) if math.dist((t["ini_lat"], t["ini_lon"]), origen) < 0.05 and i < len(ts) - 1)
    if any(math.dist((t["fin_lat"], t["fin_lon"]), origen) < 0.05 for t in ts[:ultimo_en_origen]): ts = ts[ultimo_en_origen:]
    lug = {}
    def L(t, c):
        p = (round(t[c + "_lat"], 2), round(t[c + "_lon"], 2))
        if p not in lug: lug[p] = ciudad(C.lugar(*p))
        return lug[p]
    casa = L(ts[0], "ini")
    # Dónde más tiempo quedó el auto (sin contar la casa) y el punto más lejano
    estadia = {}
    for a_, b_ in zip(ts, ts[1:]): estadia[L(a_, "fin")] = estadia.get(L(a_, "fin"), 0) + (b_["inicio"] - a_["fin"])
    estadia.pop(casa, None)
    lejos = max(ts, key=lambda t: km_entre((t["fin_lat"], t["fin_lon"]), origen))
    principal = max(estadia, key=estadia.get) if estadia else L(lejos, "fin")
    pp = next((t for t in ts if L(t, "fin") == principal), lejos); ppos = (pp["fin_lat"], pp["fin_lon"])
    if not destino:
        lejos_aparte = L(lejos, "fin") not in (principal, casa) and km_entre((lejos["fin_lat"], lejos["fin_lon"]), ppos) > 100
        destino = f"{principal} y {L(lejos, 'fin')}" if lejos_aparte else principal
    # Paradas para cargar: entre dos tramos, de 15 min a 10 h, junto a un cargador público (o una hora o más en ruta)
    carga = {}
    for a_, b_ in zip(ts, ts[1:]):
        espera = (b_["inicio"] - a_["fin"]) / 60000
        if not 15 <= espera <= 600 or L(a_, "fin") == casa: continue
        cs = C.cargadores_cerca(a_["fin_lat"], a_["fin_lon"], radio=600)
        en_ruta = km_entre((a_["fin_lat"], a_["fin_lon"]), ppos) > 30 and km_entre((a_["fin_lat"], a_["fin_lon"]), origen) > 30 \
                  and math.dist((b_["fin_lat"], b_["fin_lon"]), (a_["ini_lat"], a_["ini_lon"])) > 0.05      # no es un paseo de ida y vuelta
        if not cs and espera >= 60 and en_ruta: cs = [dict(nombre="un cargador")]      # el mapa de cargadores no está completo
        if cs:
            n = cs[0]["nombre"]; n = n[:1].upper() + n[1:]
            carga[a_["inicio"]] = f"{L(a_, 'fin')} ({_dur(espera)}" + ("" if n.lower() == "un cargador" else f", en {n}") + ")"
    km_total = sum(t["km"] for t in ts)
    min_manejo = sum(t.get("minutos", 0) for t in ts)
    d_ini, d_fin = dia(ts[0]["inicio"]), dia(ts[-1]["fin"])
    dias = (d_fin - d_ini).days + 1

    escenas = [dict(texto=random.choice([f"Viaje a {destino}: {kms(km_total)} kilómetros en {dias} días.",
                                         f"Hoy toca recordar el viaje a {destino}: {kms(km_total)} kilómetros en {dias} días."]), visual="intro")]
    por_dia = {}
    for t in ts: por_dia.setdefault(dia(t["inicio"]), []).append(t)
    d = d_ini; donde = casa; quietos = []
    def cerrar_quietos():
        if not quietos: return
        a, b = quietos[0], quietos[-1]
        cuando = f"el {C.DIAS[a.weekday()]} {a.day}" if a == b else f"del {C.DIAS[a.weekday()]} {a.day} al {C.DIAS[b.weekday()]} {b.day}"
        escenas.append(dict(texto=f"{cuando[0].upper() + cuando[1:]} el auto descansó en {donde}.", visual="mapa")); quietos.clear()
    primero = True
    while d <= d_fin:
        tt = por_dia.get(d)
        if not tt:
            if d != d_ini: quietos.append(d)
            d += dt.timedelta(days=1); continue
        cerrar_quietos()
        km_d = sum(t["km"] for t in tt)
        ini, fin = L(tt[0], "ini"), L(tt[-1], "fin")
        cuando = f"El {C.DIAS[d.weekday()]} {d.day}" + (f" de {C.MESES[d.month - 1]}" if primero or d.day == 1 else "")
        paso = [L(t, "fin") for t in tt[:-1] if t["inicio"] not in carga and L(t, "fin") not in (ini, fin)]
        cargas_d = [carga[t["inicio"]] for t in tt[:-1] if t["inicio"] in carga]
        if ini == fin and km_d < 120:
            destinos = list(dict.fromkeys(L(t, "fin") for t in tt if L(t, "fin") != ini))
            f = f"{cuando}, una salida de {round(km_d)} kilómetros" + (f" a {_y(destinos)}" if destinos else f" por {ini}") + " y de vuelta"
        else:
            f = f"{cuando} saliste de {ini} a las {hora(tt[0]['inicio'])}" if primero else f"{cuando} seguiste desde {ini} a las {hora(tt[0]['inicio'])}"
            if paso: f += ", pasando por " + _y(list(dict.fromkeys(paso)))
            otro = dia(tt[-1]["fin"]) != d
            f += f", y llegaste a {fin}" + (f" el {C.DIAS[dia(tt[-1]['fin']).weekday()]}" if otro else "") + f" a las {hora(tt[-1]['fin'])}"
            f += f": {kms(km_d)} kilómetros"
        if cargas_d: f += f". Cargaste en " + _y(cargas_d)
        escenas.append(dict(texto=f + ".", visual="mapa"))
        donde = fin; primero = False
        d += dt.timedelta(days=1)
    # Clima donde más te quedaste
    try:
        cl = [clima_dia(ppos[0], ppos[1], (d_ini + dt.timedelta(days=i)).isoformat()) for i in range(min(dias, 10))]
        mx = max(c[0] for c in cl if c[0] is not None); mn = min(c[1] for c in cl if c[1] is not None)
        cod = [c[2] for c in cl if c[2] is not None]
        nubes = sum(1 for c in cod if c >= 3); sol = sum(1 for c in cod if c <= 1)
        cielo = "con cielos despejados casi todos los días" if sol >= len(cod) / 2 else "con días nublados" if nubes >= len(cod) / 2 else "con sol y algunas nubes"
        escenas.append(dict(texto=f"En {principal} hubo entre {round(mn)} y {round(mx)} grados, {cielo}.", visual="mapa"))
    except Exception as e: C.log(f"travesía, clima: {e}")
    # Energía estimada (la Cronología no trae batería: consumo aprendido de la app)
    wh = [t["km"] * t["wh_km"] for t in ts if t.get("wh_km")]
    if len(wh) >= len(ts) * 0.7:
        kwh = sum(wh) / 1000
        escenas.append(dict(texto=f"Con el consumo aprendido, el viaje completo se llevó unos {round(kwh)} kWh, "
                                  f"como {str(round(kwh / 30.2, 1)).replace('.', ',')} baterías llenas.", visual="mapa"))
    if len(escenas) > 9:                                # muchos días: se juntan de a dos para que no sea eterno
        medio = escenas[1:-2]
        escenas = escenas[:1] + [dict(texto=a["texto"] + " " + (b["texto"] if b else ""), visual="mapa") for a, b in zip(medio[::2], medio[1::2] + [None])] + escenas[-2:]
    escenas.append(dict(texto=random.choice([f"{kms(km_total)} kilómetros de ruta. Hasta el próximo viaje largo.",
                                             f"Eso fue {destino}. Que se repita pronto."]), visual="cierre"))

    clave = "viaje_" + dt.datetime.fromtimestamp(ts[0]["inicio"] / 1000, C.TZ).strftime("%Y%m%d_%H%M") + sufijo
    rutas = [[[round(t["ini_lat"], 4), round(t["ini_lon"], 4)], [round(t["fin_lat"], 4), round(t["fin_lon"], 4)]] for t in ts]
    d0 = dt.datetime.fromtimestamp(ts[0]["inicio"] / 1000, C.TZ); d1 = dt.datetime.fromtimestamp(ts[-1]["fin"] / 1000, C.TZ)
    titulo = f"Viaje a {destino}, {d0.day}" + (f" de {C.MESES[d0.month - 1]}" if d0.month != d1.month else "") + f" al {d1.day} de {C.MESES[d1.month - 1]}"
    guion = dict(tipo="viaje", breve=True, travesia=True, clave=clave, inicio_ms=int(ts[0]["inicio"]), fecha=d0.strftime("%Y-%m-%d"),
                 titulo=titulo, version=int(time.time()), resumen=f"{len(ts)} tramos · {kms(km_total)} km · {dias} días",
                 rutas=rutas, lugares=[list(C.lugares((t["ini_lat"], t["ini_lon"]), (t["fin_lat"], t["fin_lon"]))) for t in ts],
                 bateria=dict(desde=None, hasta=None, gasto=None, regen=None), cuestas=dict(perfil=None, subida=None, bajada=None),
                 foco=dict(tipo="ninguno"), escenas=escenas, eventos_n=0, regen=None, km=round(km_total), minutos=min_manejo, eventos=[])
    caja = C.fondo_mapa([p for r in rutas for p in r], 1080, 870, os.path.join(C.RESUMENES, f"{clave}_mapa.png"), zmax=11)
    guion["fondos"] = {"mapa": dict(archivo=f"{clave}_mapa.png", caja=caja)} if caja else {}
    json.dump(guion, open(os.path.join(C.RESUMENES, f"{clave}.json"), "w"), ensure_ascii=False)
    C.log(f"travesía {titulo} lista ({len(escenas)} escenas)")
    return clave, guion


# ------------------------------------------------------------------ viajes largos a criterio (8-dic)
def km_entre(a, b):
    return 6371 * math.dist((math.radians(a[0]), math.radians(a[1]) * math.cos(math.radians(a[0]))),
                            (math.radians(b[0]), math.radians(b[1]) * math.cos(math.radians(b[0]))))


def detectar(viajes, lejos_km=150, max_dias=40):
    """Viajes largos: sales de la casa, duermes al menos una noche a más de [lejos_km] de ella y vuelves.
    La casa = el punto donde más terminan los viajes (se calcula aquí, no se guarda)."""
    ts = sorted([t for t in viajes if t.get("ini_lat") and t.get("fin_lat") and t.get("km", 0) >= 1], key=lambda t: t["inicio"])
    if not ts: return []
    from collections import Counter
    casa = Counter((round(t["fin_lat"], 2), round(t["fin_lon"], 2)) for t in ts).most_common(1)[0][0]
    en_casa = lambda p: km_entre(p, casa) < 15
    out, i = [], 0
    while i < len(ts):
        if not en_casa((ts[i]["ini_lat"], ts[i]["ini_lon"])) or en_casa((ts[i]["fin_lat"], ts[i]["fin_lon"])): i += 1; continue
        j = i
        while j < len(ts) and not en_casa((ts[j]["fin_lat"], ts[j]["fin_lon"])): j += 1
        if j >= len(ts): break                          # todavía no vuelve
        seg = ts[i:j + 1]
        lejos = max(km_entre((t["fin_lat"], t["fin_lon"]), casa) for t in seg)
        noches = any(dt.datetime.fromtimestamp(b["inicio"] / 1000, C.TZ).date() > dt.datetime.fromtimestamp(a["fin"] / 1000, C.TZ).date()
                     and km_entre((a["fin_lat"], a["fin_lon"]), casa) >= lejos_km for a, b in zip(seg, seg[1:]))
        dias = (seg[-1]["fin"] - seg[0]["inicio"]) / 86400000
        # un solo tramo de la Cronología que se tragó la noche también cuenta si llegó lejos y tardó más de 8 h
        noches = noches or any(t.get("minutos", 0) > 8 * 60 and km_entre((t["fin_lat"], t["fin_lon"]), casa) >= lejos_km for t in seg)
        if lejos >= lejos_km and noches and dias <= max_dias and len(seg) >= 2: out.append(seg)
        i = j + 1
    return out


def automatico(carpeta):
    """Lo llama el copiloto una vez al día: arma los viajes largos que falten (sin pisar el resumen de un viaje que ya lo tenga)."""
    viajes = []
    for f in glob.glob(os.path.join(carpeta, "*.json")):
        try: viajes.append(json.load(open(f)))
        except Exception: pass
    hechos = C.estado.setdefault("travesias", {})
    nuevos = 0
    for seg in detectar(viajes):
        clave = "viaje_" + dt.datetime.fromtimestamp(seg[0]["inicio"] / 1000, C.TZ).strftime("%Y%m%d_%H%M")
        firma = f"{len(seg)}:{seg[-1]['fin']}"
        if hechos.get(clave) == firma: continue
        g = os.path.join(C.RESUMENES, clave + ".json")
        sufijo = "_largo" if os.path.exists(g) and not json.load(open(g)).get("travesia") else ""   # el primer tramo ya tiene su resumen
        if C.viaje_de(seg[0]["inicio"]): sufijo = "_largo"                                           # o lo tendrá (registro del Moto)
        try: armar_tramos(seg, sufijo=sufijo); hechos[clave] = firma; nuevos += 1
        except Exception as e: C.log(f"travesía {clave}: {e}")
        C.guardar()
    return nuevos


if __name__ == "__main__":
    if sys.argv[1] == "--detectar":
        vs = [json.load(open(f)) for f in glob.glob(os.path.join(sys.argv[2], "*.json"))]
        for seg in detectar(vs):
            print(dt.datetime.fromtimestamp(seg[0]["inicio"] / 1000, C.TZ).strftime("%Y-%m-%d %H:%M"), "→",
                  dt.datetime.fromtimestamp(seg[-1]["fin"] / 1000, C.TZ).strftime("%Y-%m-%d"), len(seg), "tramos", round(sum(t["km"] for t in seg)), "km")
        sys.exit()
    clave, g = armar(*sys.argv[1:5])
    print(clave)
    for e in g["escenas"]: print(e["visual"], "|", e["texto"])
