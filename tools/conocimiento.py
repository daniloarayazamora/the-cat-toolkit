#!/usr/bin/env python3
"""
Lo que el copiloto sabe del auto, para responder preguntas (17-dic, pedido del usuario: "que la IA local tenga acceso a la
mayor cantidad de información, excluyendo lo privado o inconveniente").

Arma "fichas" de texto con todo el historial del auto y, para cada pregunta, elige las más relevantes hasta llenar el
espacio disponible (la IA local tiene poco: ~3500 caracteres; Claude, con "#", bastante más).

Fuentes (en el PC: ~/thecat-analisis, que es también lo que se refleja en Drive "The Cat análisis"):
  - cada viaje: fecha, origen y destino, km, minutos, velocidades, excesos, frenadas, aceleraciones, batería, consumo,
    clima, regeneración, cuestas (periodos.todos())
  - las notas de manejo de cada viaje (notas_de_manejo.txt)
  - los guiones de los resúmenes de día, semana y mes (resumenes/*.json)
  - las cargas (kWh, %, duración, costo estimado) y la capacidad estimada de la batería
Fuera, a propósito: bancos y cartolas, boletas, ganancias de Uber/DiDi y sus recorridos, coordenadas y rutas, direcciones,
fotos (de la casa, del Sidekick), claves y resúmenes cifrados.

  python conocimiento.py "¿cuál fue mi velocidad más alta?"     → muestra lo que se le daría a la IA
"""
import datetime as dt, glob, json, os, re, sys, time, unicodedata
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import copiloto as C
import periodos as P

DIAS = ["lunes", "martes", "miercoles", "jueves", "viernes", "sabado", "domingo"]
MESES = ["enero", "febrero", "marzo", "abril", "mayo", "junio", "julio", "agosto", "septiembre", "octubre", "noviembre", "diciembre"]
VACIAS = set("""a al algo como con cual cuales cuando cuanto cuanta cuantos cuantas de del donde el ella en es esa ese esta este
fue fueron ha han hay la las le lo los me mi mis muy no o para pero por que se si sin sobre su sus te tu tus un una uno y ya
yo cual mas menos hoy""".split())


def _norm(t):
    t = unicodedata.normalize("NFD", t.lower())
    return "".join(c for c in t if unicodedata.category(c) != "Mn")


def _raices(t):
    """Palabras de 3+ letras sin las vacías, recortadas a 5 letras (frenada/frenadas/frenaste → frena)."""
    return {w[:5] for w in re.findall(r"[a-zñ0-9]{3,}", _norm(t)) if w not in VACIAS}


def _f(ms):
    return dt.datetime.fromtimestamp(ms / 1000, C.TZ)


CUESTAS_OK = dt.datetime(2026, 12, 17, tzinfo=C.TZ)   # desde aquí las cuestas salen del terreno (antes, del sensor: infladas)

def _sin_errores(t, cuando=None):
    """Quita de notas y resúmenes las frases con pendientes erradas: todas las de antes del 17-dic (el sensor del Moto
    confundía acelerar y frenar con inclinación: 17-20° en calles planas) y cualquiera de más de 30°."""
    viejo = cuando is None or cuando < CUESTAS_OK
    fr = re.split(r"(?<=[.!?])\s+", t)
    def mala(f):
        gs = [float(g.replace(",", ".")) for g in re.findall(r"(\d+(?:[.,]\d+)?)\s*(?:°|grados)", f)]
        return bool(gs) and (viejo or any(g > 30 for g in gs))
    return " ".join(f for f in fr if not mala(f))


def fichas():
    out = []   # dict(t=datetime|None, tipo, texto)
    # viajes
    for h in P.todos():
        t = dt.datetime.fromtimestamp(h["_t0"], C.TZ)
        x = f"Viaje {h['fecha']}: de {h['desde']} a {h['hasta']}, {h['km']} km, {h['minutos']} min"
        if h.get("vel_media_andando"): x += f", velocidad media andando {h['vel_media_andando']} km/h"
        if h.get("vel_max"): x += f", máxima {h['vel_max']} km/h"
        if h.get("segundos_sobre_limite_mas_10"):
            ex = h.get("_exceso") or {}
            x += f", {round(h['segundos_sobre_limite_mas_10'] / 60, 1)} min a más de 10 km/h sobre el límite"
            if h.get("peor_exceso"): x += f" (peor: {h['peor_exceso']} km/h sobre el límite" + (f" en {ex['lugar']}, {ex['hora']}" if ex.get("lugar") else "") + ")"
        x += f", {h['n_frenadas']} frenadas bruscas, {h.get('n_aceleraciones', 0)} aceleraciones bruscas"
        b = h.get("bateria_pct") or []
        if len(b) == 2 and None not in b: x += f", batería de {b[0]:g} a {b[1]:g} %"
        if h.get("regen_kwh"): x += f", recuperó {h['regen_kwh']} kWh frenando con el motor"
        for k, nombre in (("subida", "subida"), ("bajada", "bajada")):
            c = h.get(k)
            # más de 30° es error de medición (hubo un 53°)
            if c and c.get("grados") and c["grados"] <= 30: x += f", {nombre} más empinada {c['grados']}° por {c.get('largo_m', '?')} m en {c.get('lugar', '?')} a las {c.get('hora', '?')}"
        x += ". " + " ".join(e for e in (h.get("_extra") or []) if isinstance(e, str))
        out.append(dict(t=t, tipo="viaje", texto=x.strip()))
    # notas de manejo
    try:
        for bloque in open(os.path.join(C.A, "notas_de_manejo.txt"), encoding="utf-8").read().split("=== ")[1:]:
            cab, _, cuerpo = bloque.partition("===")
            m = re.search(r"(\d{2})-(\d{2})-(\d{4}) (\d{2}):(\d{2})", cab)
            t = dt.datetime(int(m[3]), int(m[2]), int(m[1]), int(m[4]), int(m[5]), tzinfo=C.TZ) if m else None
            out.append(dict(t=t, tipo="nota", texto=f"Nota de manejo ({cab.strip()}): {_sin_errores(' '.join(cuerpo.split()), t)}"))
    except OSError: pass
    # guiones de los resúmenes (día, semana, mes; los de viaje repiten la nota)
    for f in sorted(glob.glob(os.path.join(C.A, "resumenes", "*.json"))):
        if os.path.basename(f).startswith("viaje_"): continue
        try: g = json.load(open(f, encoding="utf-8"))
        except Exception: continue
        texto = " ".join(e.get("texto", "") for e in g.get("escenas") or [] if isinstance(e, dict))
        if not texto: continue
        t = _f(g["inicio_ms"]) if g.get("inicio_ms") else None
        out.append(dict(t=t, tipo="resumen", texto=f"Resumen {g.get('titulo') or g.get('clave')} ({g.get('resumen', '')}): {_sin_errores(texto, t)}"))
    # cargas
    co = P.costos()
    for f in glob.glob(os.path.join(P.PRIV, "cargas", "*.json")):
        try: c = json.load(open(f))
        except Exception: continue
        if not c.get("kwh") or c.get("en_curso"): continue
        ini, fin = _f(c["inicio"]), _f(c["fin"]) if c.get("fin") else None
        x = (f"Carga del {DIAS[ini.weekday()]} {ini:%d-%m-%Y %H:%M}" + (f" a {fin:%d-%m %H:%M}" if fin else "") +
             f" en {c.get('lugar') or 'otro lugar'}: {c['kwh']} kWh, de {c.get('pct_inicio', '?')} a {c.get('pct_fin', '?')} %, "
             "unos $" + f"{round(c['kwh'] * co['tarifa_kwh']):,}".replace(",", ".") + " de luz (estimado).")
        out.append(dict(t=ini, tipo="carga", texto=x))
    # capacidad de la batería
    for ms, kwh in P.salud() or []:
        t = _f(ms); out.append(dict(t=t, tipo="bateria", texto=f"Capacidad estimada de la batería el {t:%d-%m-%Y}: {kwh} kWh (de unos {P.NOMINAL_KWH} kWh de fábrica)."))
    for x in out: x["raices"] = _raices(x["texto"])
    return out


def _fechas_pedidas(q, ahora):
    """Días que la pregunta nombra (hoy, ayer, anteayer, un día de la semana, dd-mm, "15 de diciembre")."""
    n = _norm(q); ds = set()
    if "anteayer" in n: ds.add((ahora - dt.timedelta(days=2)).date())
    elif "ayer" in n: ds.add((ahora - dt.timedelta(days=1)).date())
    if re.search(r"\bhoy\b", n): ds.add(ahora.date())
    for i, d in enumerate(DIAS):
        if re.search(rf"\b{d}\b", n): ds.add((ahora - dt.timedelta(days=(ahora.weekday() - i) % 7)).date())
    for d, m in re.findall(r"\b(\d{1,2})[-/](\d{1,2})\b", n):
        try: ds.add(dt.date(ahora.year, int(m), int(d)))
        except ValueError: pass
    for d, m in re.findall(r"\b(\d{1,2}) de (" + "|".join(MESES) + r")\b", n):
        try: ds.add(dt.date(ahora.year, MESES.index(m) + 1, int(d)))
        except ValueError: pass
    return ds


def buscar(q, limite=3500, base=""):
    """Las fichas más útiles para la pregunta, hasta `limite` caracteres en total (contando `base`)."""
    ahora = dt.datetime.now(C.TZ); fs = fichas(); r = _raices(q); n = _norm(q)
    dias = _fechas_pedidas(q, ahora)
    mes = next((i + 1 for i, m in enumerate(MESES) if re.search(rf"\b{m}\b", n)), None)
    recientes = bool(re.search(r"ultim|reciente|esta semana|ultima semana", n))
    quiere = {"carga": r"carg|enchuf|luz|kwh|cost|gast|pag", "nota": r"manej|consej|mejor|nota|como voy|como lo",
              "bateria": r"bateri|capacid|salud|degrad", "resumen": r"resum|semana|mes\b|dia\b"}
    for f in fs:
        s = 2.0 * len(r & f["raices"])
        if f["t"] is not None:
            if f["t"].date() in dias: s += 8
            if mes and f["t"].month == mes: s += 3
            edad = max(0.0, (ahora - f["t"]).total_seconds() / 86400)
            s += (3.0 if recientes else 1.0) / (1 + edad / 7)       # lo reciente pesa un poco más
        for tipo, rx in quiere.items():
            if f["tipo"] == tipo and re.search(rx, n): s += 3
        f["_s"] = s
    elegidas, usado = [], len(base)
    for f in sorted(fs, key=lambda f: -f["_s"]):
        if f["_s"] <= 0.3: break
        if usado + len(f["texto"]) + 3 > limite: continue
        elegidas.append(f); usado += len(f["texto"]) + 3
    elegidas.sort(key=lambda f: f["t"] or ahora)
    return "\n".join("- " + f["texto"] for f in elegidas)


if __name__ == "__main__":
    q = " ".join(sys.argv[1:]) or "¿cómo voy frenando?"
    t = time.time(); x = buscar(q); print(x); print(f"\n[{len(x)} caracteres, {time.time() - t:.1f} s]")
