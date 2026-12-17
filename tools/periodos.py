#!/usr/bin/env python3
"""
Resúmenes largos (semana, mes, año) para el copiloto: mismos guiones animados que el del día (Moto, tele y video),
con escenas propias: tendencia frente al periodo anterior, costo frente a bencina, esquinas donde más frenas,
salud de la batería y récords. La IA local escribe una frase por tema (en orden) y las cifras se revisan contra los datos.

  periodos.py semana [2026-W49] | mes [2026-12] | anio [2026]     # sin clave: el último periodo completo
"""
import datetime as dt, json, math, os, re, sys
import copiloto as C

PRIV = os.path.join(C.A, "moto_privado")             # cargas y capacidad (bajadas del Moto con run-as; no van a Drive)
COSTOS = os.path.expanduser("~/.config/thecat/costos.json")
MESES_C = ["ene", "feb", "mar", "abr", "may", "jun", "jul", "ago", "sep", "oct", "nov", "dic"]
DIAS_C = ["lu", "ma", "mi", "ju", "vi", "sá", "do"]
NOMINAL_KWH = 30.2                                    # batería del e-JS1 (aprox.); la estimada se compara con esto


def costos():
    """Tarifa de la luz y bencina de referencia (editables en ~/.config/thecat/costos.json)."""
    c = {"tarifa_kwh": 210, "precio_bencina": 1300, "km_por_litro": 15, "supuesto": True}
    if os.path.exists(COSTOS): c.update(json.load(open(COSTOS))); c["supuesto"] = c.get("supuesto", False)
    return c


def todos():
    """Todos los viajes del Moto analizados (con caché en analisis/)."""
    out = []
    d = os.path.join(C.A, "moto")
    for fn in sorted(os.listdir(d)):
        if not (fn.startswith("viaje_") and fn.endswith(".csv")): continue
        src, cj = os.path.join(d, fn), os.path.join(C.ANALISIS, fn[:-4] + ".json")
        h = json.load(open(cj)) if os.path.exists(cj) and os.path.getmtime(cj) >= os.path.getmtime(src) else None
        if h is None or "regen_kwh" not in h or h.get("cuestas_v") != 3:   # 10-dic: energía recuperada; 17-dic: cuestas con sensor y mapa
            try:
                h = C.analizar(src)
                if h: h["cuestas_v"] = 3
            except Exception as e: C.log(f"analizar {fn}: {e}"); h = None
            json.dump(h, open(cj, "w"), ensure_ascii=False)
        if h: h["_archivo"] = fn[:-4]; out.append(h)
    return out


def rango(tipo, clave):
    """(inicio, fin, título, anterior_inicio, subdivisiones [(etiqueta, ini, fin)])."""
    if tipo == "semana":
        a, w = clave.split("-W"); ini = dt.datetime.fromisocalendar(int(a), int(w), 1).replace(tzinfo=C.TZ)
        fin = ini + dt.timedelta(days=7); f = fin - dt.timedelta(days=1)
        tit = f"Semana del {ini.day} de {C.MESES[ini.month - 1]} al {f.day} de {C.MESES[f.month - 1]}"
        subs = [(DIAS_C[i], ini + dt.timedelta(days=i), ini + dt.timedelta(days=i + 1)) for i in range(7)]
        return ini, fin, tit, ini - dt.timedelta(days=7), subs
    if tipo == "mes":
        a, m = map(int, clave.split("-")); ini = dt.datetime(a, m, 1, tzinfo=C.TZ)
        fin = dt.datetime(a + (m == 12), m % 12 + 1, 1, tzinfo=C.TZ)
        prev = dt.datetime(a - (m == 1), (m - 2) % 12 + 1, 1, tzinfo=C.TZ)
        dias = (fin - ini).days
        subs = [(str(i + 1) if i % 5 == 0 else "", ini + dt.timedelta(days=i), ini + dt.timedelta(days=i + 1)) for i in range(dias)]
        return ini, fin, f"{C.MESES[m - 1].capitalize()} {a}", prev, subs
    a = int(clave); ini = dt.datetime(a, 1, 1, tzinfo=C.TZ); fin = dt.datetime(a + 1, 1, 1, tzinfo=C.TZ)
    subs = [(MESES_C[i], dt.datetime(a, i + 1, 1, tzinfo=C.TZ), dt.datetime(a + (i == 11), (i + 1) % 12 + 1, 1, tzinfo=C.TZ)) for i in range(12)]
    return ini, fin, f"Tu año {a} en The Cat", dt.datetime(a - 1, 1, 1, tzinfo=C.TZ), subs


def metricas(hs):
    km = sum(h["km"] for h in hs)
    fr = sum(h["n_frenadas"] for h in hs)
    rk = [(h["regen_kwh"], h["km"]) for h in hs if h.get("regen_kwh") is not None]; kmr = sum(k for _, k in rk)
    usado = [(h["bateria_pct"][0] - h["bateria_pct"][1], h["km"]) for h in hs if h.get("bateria_pct") and h["bateria_pct"][0] >= h["bateria_pct"][1]]
    kmu = sum(k for _, k in usado)
    return dict(km=round(km, 1), viajes=len(hs), minutos=sum(h["minutos"] for h in hs),
                frenadas=fr, frenadas100=round(100 * fr / km, 1) if km >= 20 else None,
                regen_kwh100=round(sum(r for r, _ in rk) / kmr * 100, 1) if kmr >= 20 else None,   # kWh recuperados cada 100 km
                kwh100=round(sum(p for p, _ in usado) / 100 * NOMINAL_KWH / kmu * 100, 1) if kmu >= 20 else None)


def esquinas(hs, n=3):
    """Lugares (celdas de ~200 m) donde más se repiten las frenadas bruscas."""
    celdas = {}
    for h in hs:
        for e in h["frenadas_bruscas"]:
            if e.get("_lat") is None: continue
            k = (round(e["_lat"] / 0.002), round(e["_lon"] / 0.002))
            celdas.setdefault(k, []).append(e)
    top = sorted((v for v in celdas.values() if len(v) >= 2), key=len, reverse=True)[:n]
    return [dict(lat=round(sum(e["_lat"] for e in v) / len(v), 5), lon=round(sum(e["_lon"] for e in v) / len(v), 5), n=len(v),
                 lugar=v[0]["lugar"]) for v in top]


def cargas(ini, fin):
    out = []
    d = os.path.join(PRIV, "cargas")
    if not os.path.isdir(d): return out
    for f in os.listdir(d):
        try: j = json.load(open(os.path.join(d, f)))
        except Exception: continue
        if ini.timestamp() * 1000 <= j.get("inicio", 0) < fin.timestamp() * 1000 and j.get("kwh"): out.append(j)
    return out


def salud():
    f = os.path.join(PRIV, "capacidad.json")
    if not os.path.exists(f): return []
    return [[e["t"], round(e["kwh"] * 0.9 / ((e["hasta"] - e["desde"]) / 100), 1)] for e in json.load(open(f)) if e["hasta"] - e["desde"] >= 25]


def ruta_liviana(hs, paso):
    out = []
    for h in hs:
        r, ult = [], None
        for q in h["_ruta"]:
            if ult is None or abs(q[0] - ult[0]) + abs(q[1] - ult[1]) > paso: r.append(q); ult = q
        out.append(r)
    return out


SISTEMA_P = ("Eres el copiloto de un auto eléctrico y narras el resumen de un periodo (semana, mes o año) para el conductor. "
             "Tono: un amigo que sabe de autos, cálido y con humor suave; tuteando. " + C.REGISTRO +
             "Escribe EXACTAMENTE una frase por tema, corta (entre 15 y 25 palabras: el resumen completo se escucha en menos de un minuto), en el orden pedido, cada una en su línea empezando con su número (1., 2., …). "
             "Habla de lo que hizo el conductor (tú); casi nunca en primera persona (a lo más un 'hicimos'). "
             "Usa solo los datos entregados, con sus números tal cual; no inventes ni exageres; no hay datos de lo esperado. "
             "Nada de comparaciones con distancias o lugares que no estén en los datos, ni apodos como 'campeón'. "
             "Los gastos, cargas y kilómetros son del conductor: 'pagaste', 'recorriste', nunca 'pagamos' ni 'nos'. "
             "Varía el comienzo de cada frase y usa imágenes con gracia, sin repetir el mismo chiste.")


SISTEMA_P_CLAUDE = (SISTEMA_P.replace("Tono: un amigo que sabe de autos, cálido y con humor suave;",
                                      "Tono: un amigo que sabe de autos, cálido, con humor suave y una imagen ingeniosa, experto en mecánica y autos eléctricos;")
                    + " Es un resumen, no una lista de viajes: cuenta lo que marcó el periodo. En el tema de hechos destacados, elige uno o dos de la lista (nunca más de dos)"
                      " (los más llamativos) y cuéntalos con gracia y con sus números. El auto es eléctrico: no tiene marchas ni motor a bencina.")
assert "imagen ingeniosa" in SISTEMA_P_CLAUDE

OTROS = {"semana": r"\best[ea] (mes|año)\b", "mes": r"\best[ea] (semana|año)\b", "anio": r"\best[ea] (semana|mes)\b"}

def frases_ok(t, temas, datos, tipo, buenas):
    frases = {int(m[1]): m[2].strip() for m in re.finditer(r"^\s*(\d+)[.)]\s*(.+)$", t, re.M)}
    for i, f in enumerate([frases.get(i + 1) for i in range(len(temas))]):   # se guarda cada frase que pasa sola
        if f and i not in buenas and len(f.split()) <= 45 and C.estilo_ok(f) and C.cifras_ok(f, datos) \
                and not re.search(r"\b(logré|noté|yo|hola)\b", f, re.I) \
                and not (tipo and re.search(OTROS[tipo], f, re.I)) and C.lugares_ok(f, datos): buenas[i] = f
    return len(buenas) == len(temas)

def redactar(temas, datos, tipo=None):
    pedido = "Temas, en orden:\n" + "\n".join(f"{i + 1}. {t}" for i, t in enumerate(temas)) + "\n\nDatos:\n" + datos
    # 9-dic: primero Claude (Haiku 5.5, tono juguetón de las notas); si la API falla o no logra el formato, Gemma
    # Presupuesto: ~100 palabras para los temas (+ entrada y cierre ≈ el relato de un viaje promedio, ~120)
    try:
        buenas, mejor = {}, None
        for intento in range(4):
            r = C.pedir_nota_claude(pedido, SISTEMA_P_CLAUDE, ejemplos=False)
            if frases_ok(r, temas, datos, tipo, buenas):
                lista = [buenas[i] for i in range(len(temas))]; total = sum(len(f.split()) for f in lista)
                if total <= 100: return lista
                C.log(f"resumen largo (Claude): {total} palabras, se pasa del presupuesto; otra vez")
                if not mejor or total < mejor[0]: mejor = (total, lista)
                buenas = {}; continue
            C.log(f"resumen largo (Claude): faltan {len(temas) - len(buenas)} frases tras el intento {intento + 1}")
        if mejor: return mejor[1]                       # un poco largo, pero mejor que Gemma
    except Exception as e:
        C.log(f"Claude no disponible para el resumen largo ({type(e).__name__}): lo escribe Gemma")
    viva = C.ia_viva(); pr = None
    if not viva:
        pr = C.subprocess.Popen([C.IA_INICIO], stdout=C.subprocess.DEVNULL, stderr=C.subprocess.DEVNULL)
        for _ in range(90):
            if C.ia_viva(): break
            C.time.sleep(2)
    try:
        buenas = {}
        for intento in range(5):
            r = json.loads(C.urllib.request.urlopen(C.urllib.request.Request(C.IA_URL + "/v1/chat/completions",
                json.dumps({"model": "gemma3-4b", "messages": [{"role": "system", "content": SISTEMA_P}, {"role": "user", "content": pedido}],
                            "max_tokens": 120 * len(temas), "temperature": 0.6}).encode(), {"Content-Type": "application/json"}), timeout=1800).read())
            t = r["choices"][0]["message"]["content"]
            if frases_ok(t, temas, datos, tipo, buenas): return [buenas[i] for i in range(len(temas))]
            C.log(f"resumen largo: faltan {len(temas) - len(buenas)} frases tras el intento {intento + 1}")
        return None
    finally:
        if pr: pr.terminate()


def resumen(tipo, clave):
    ini, fin, titulo, prev_ini, subs = rango(tipo, clave)
    hs_all = todos()
    def en(h, a, b): return a.timestamp() <= h["_t0"] < b.timestamp()
    hs = [h for h in hs_all if en(h, ini, fin)]
    prev = [h for h in hs_all if en(h, prev_ini, ini)]
    if not hs: C.log(f"resumen {tipo} {clave}: sin viajes"); return None
    m, mp = metricas(hs), metricas(prev) if prev else None
    nombre = {"semana": "semana", "mes": "mes", "anio": "año"}[tipo]
    # 9-dic (pedido del usuario): el resumen no dura más que el relato de un viaje promedio (~120 palabras): panorama y los
    # 2 temas más notables del periodo, elegidos por puntaje; los demás quedan escritos en pantalla, sin narrar ("detalle").
    cand = []                                          # (puntaje, tema, visual, línea de datos, detalle en pantalla)
    tend = dict(etiquetas=[s[0] for s in subs], km=[round(sum(h["km"] for h in hs if en(h, a, b)), 1) for _, a, b in subs],
                act=m, ant=mp)
    if mp:
        partes, cambio = [], 0.0
        for k, nom, unidad, menos_es_mejor in (("frenadas100", "frenadas bruscas cada 100 km", "", True), ("regen_kwh100", "energía recuperada", " kWh cada 100 km", False),
                                               ("kwh100", "consumo", " kWh cada 100 km", True)):
            if m.get(k) is None or mp.get(k) is None: continue
            rel = abs(m[k] - mp[k]) / max(abs(mp[k]), 0.1)
            mejor = (m[k] < mp[k]) == menos_es_mejor
            marca = " (igual)" if m[k] == mp[k] else (" (mejor)" if mejor else " (peor)")
            partes.append(f"{nom}: {mp[k]}{unidad} {'la' if nombre == 'semana' else 'el'} {nombre} anterior y {m[k]}{unidad} {'esta' if nombre == 'semana' else 'este'}{marca}")
            cambio = max(cambio, rel)
        if partes:
            linea = "Comparado con el " + nombre + " anterior: " + "; ".join(partes) + "."
            cand.append((min(100, cambio * 200) if cambio >= 0.2 else 5, "cómo te fue comparado con el periodo anterior: di si mejoró o empeoró tal como lo indican los datos entre paréntesis, con los números",
                         "tendencia", linea, linea))
    cs = cargas(ini, fin); co = costos(); costo = None
    largo = max(hs, key=lambda h: h["km"])
    if cs:
        kwh = round(sum(c["kwh"] for c in cs), 1); pesos = round(kwh * co["tarifa_kwh"])
        litros = round(m["km"] / co["km_por_litro"], 1); bencina = round(litros * co["precio_bencina"])
        costo = dict(kwh=kwh, pesos=pesos, tarifa=co["tarifa_kwh"], litros=litros, bencina=bencina, ahorro=bencina - pesos, supuesto=co["supuesto"],
                     precio_bencina=co["precio_bencina"], km_por_litro=co["km_por_litro"])
        def clp(v): return f"${v:,}".replace(",", ".")
        linea = f"Cargaste {kwh} kWh: unos {clp(pesos)} de luz; en bencina habrían sido {litros} litros, unos {clp(bencina)}; ahorro de {clp(bencina - pesos)}."
        cand.append(({"semana": 45 if largo["km"] >= 100 else 15, "mes": 70, "anio": 90}[tipo], "el costo en luz comparado con la bencina y el ahorro", "costo", linea, linea))
    es = esquinas(hs)
    if es:
        linea = "Lugares donde más se repiten tus frenadas bruscas: " + "; ".join(f"{e['lugar']} ({e['n']} veces)" for e in es) + "."
        cand.append((25 + 6 * es[0]["n"] if es[0]["n"] >= 3 else 10, "las esquinas donde más frenas brusco y un consejo para ellas", "esquinas", linea, linea))
    sa = salud()
    if sa and tipo != "semana":
        ult = sa[-1][1]; antes = sa[-2][1] if len(sa) > 1 else None
        linea = f"Capacidad estimada de la batería en la última carga completa: {ult} kWh (de unos {NOMINAL_KWH} kWh de fábrica)."
        baja = antes is not None and antes - ult >= 0.5
        cand.append((80 if baja else (60 if tipo == "anio" else 12), "la salud de la batería, con calma y sin alarmar", "salud", linea, linea))
    este = "esta" if nombre == "semana" else "este"
    linea = (f"Viaje más largo de {este} {nombre} (solo de {este} {nombre}, no de la historia del auto): {largo['fecha']}, "
             f"de {largo['desde']} a {largo['hasta']}, {largo['km']} km.")
    cand.append((min(70, largo["km"] / 3), f"el viaje más largo de {este} {nombre} (es el más largo de {este} {nombre}, no un récord del auto)", "record", linea, linea))
    for x in C.destacados(hs, nombre):
        if x.startswith("Viaje más largo"): continue                         # ya es candidato propio (con su escena)
        g = re.search(r"(\d+(?:\.\d+)?)°", x)
        pts = (float(g[1]) * 4 if g else 0) if x.startswith(("Subida", "Bajada")) else \
              (50 if x.startswith("Viaje más parejo") and float(re.search(r"(\d+(?:\.\d+)?) km", x)[1]) >= 50 else 25) if x.startswith("Viaje más parejo") else \
              (40 if float(re.search(r"(\d+(?:[.,]\d+)?) kWh", x)[1].replace(",", ".")) >= 3 else 15) if re.search(r"\d kWh", x) else \
              (40 if int(re.search(r"(\d+) %", x)[1]) >= 70 else 15) if re.search(r"\d+ %", x) else 15   # 16-dic: la regeneración trae kWh, no %
        cand.append((pts, "este hecho destacado, con gracia y con sus números", "mapa", x, x))
    cand.sort(key=lambda c: -c[0])
    elegidos, resto = cand[:2], cand[2:]
    temas = [f"panorama del {nombre} con una imagen creativa (kilómetros y viajes)"] + [c[1] for c in elegidos]
    visuales = ["mapa"] + [c[2] for c in elegidos]
    datos = [f"- {titulo}: {m['viajes']} viajes, {m['km']} km, {m['minutos']} min al volante."] + [f"- {c[3]}" for c in elegidos]
    detalle = [c[4] for c in resto]
    C.log(f"resumen {tipo} {clave}: narra {[c[2] for c in elegidos]} (puntajes {[round(c[0]) for c in cand]})")
    frases = redactar(temas, "\n".join(datos), tipo)
    if not frases: C.log(f"resumen {tipo} {clave}: la IA no logró el formato"); return None
    rutas = ruta_liviana(hs, {"semana": 0.0015, "mes": 0.003, "anio": 0.006}[tipo])
    entrada = C.random.choice([f"Llegó el resumen de tu {nombre}: {round(m['km'])} kilómetros en {m['viajes']} viajes.",
                               f"Repasemos tu {nombre}: {m['viajes']} viajes y {round(m['km'])} kilómetros.",
                               f"{round(m['km'])} kilómetros {'esta' if nombre == 'semana' else 'este'} {nombre}. Ponte cómodo, que aquí va el resumen."])
    salida = C.random.choice([f"Eso fue tu {nombre}. A seguir sumando kilómetros.", "Fin del resumen. Nos vemos en el próximo.",
                              f"Hasta aquí tu {nombre} en The Cat. Buen trabajo."])
    escenas = [dict(texto=entrada, visual="intro")] + [dict(texto=f, visual=v) for f, v in zip(frases, visuales)] + [dict(texto=salida, visual="cierre")]
    guion = dict(tipo=tipo, clave=f"{tipo}_{clave}", fecha=ini.strftime("%Y-%m-%d"), titulo=titulo, version=int(C.time.time()),
                 resumen=f"{m['viajes']} viajes · {m['km']} km · {m['minutos'] // 60} h", km=m["km"], minutos=m["minutos"],
                 eventos_n=m["frenadas"], regen_kwh=None, rutas=rutas, lugares=[[hs[0]["desde"], hs[-1]["hasta"]]],
                 bateria=dict(desde=None, hasta=None, gasto=None), foco=dict(tipo="ninguno"), eventos=[],
                 tendencia=tend, costo=costo, esquinas=es, salud=dict(serie=sa, nominal=NOMINAL_KWH),
                 record=dict(fecha=largo["fecha"], desde=largo["desde"], hasta=largo["hasta"], km=largo["km"], ruta=largo["_ruta"][::3]),
                 escenas=escenas, detalle=detalle)
    base = f"{tipo}_{clave}"
    todos_pts = [q for r in rutas for q in r]
    fondos = {}
    caja = C.fondo_mapa(todos_pts, 1080, 870, os.path.join(C.RESUMENES, f"{base}_mapa.png"))
    if caja: fondos["mapa"] = dict(archivo=f"{base}_mapa.png", caja=caja)
    guion["fondos"] = fondos
    json.dump(guion, open(os.path.join(C.RESUMENES, f"{base}.json"), "w"), ensure_ascii=False)
    C.log(f"resumen {tipo} {clave} listo ({len(escenas)} escenas)")
    return base


def anterior(tipo, hoy=None):
    """Clave del último periodo completo."""
    hoy = hoy or dt.datetime.now(C.TZ)
    if tipo == "semana": a, w, _ = (hoy - dt.timedelta(days=7)).isocalendar(); return f"{a}-W{w:02d}"
    if tipo == "mes": p = hoy.replace(day=1) - dt.timedelta(days=1); return f"{p.year}-{p.month:02d}"
    return str(hoy.year - 1)


def pendientes():
    """Los periodos recién cerrados que faltan (lo llama el copiloto en cada pasada)."""
    for tipo in ("semana", "mes", "anio"):
        k = anterior(tipo)
        if os.path.exists(os.path.join(C.RESUMENES, f"{tipo}_{k}.json")) or C.estado.setdefault("periodos", {}).get(f"{tipo}_{k}"): continue
        r = resumen(tipo, k)
        C.estado["periodos"][f"{tipo}_{k}"] = r or "sin datos"; C.guardar()


if __name__ == "__main__":
    tipo = sys.argv[1] if len(sys.argv) > 1 else "semana"
    print(resumen(tipo, sys.argv[2] if len(sys.argv) > 2 else anterior(tipo)))
