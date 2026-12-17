#!/usr/bin/env python3
"""
El PC escucha al Moto por el Wi-Fi de la casa (puerto 8344, HTTPS con certificado propio fijado en el Moto; solo con la
llave que el copiloto deja en el Moto):

  POST /tele      {"clave": "viaje_…|dia_…|semana_…", "personaje": "visor"}  → abre ese resumen en la tele
  POST /pregunta  {"texto": "...", "soc": 80, "lat": .., "lon": ..}          → respuesta (y a veces un plan de carga)
  POST /video     {"clave": "...", "personaje": "visor"}                     → graba el MP4 y lo deja en Películas/The Cat del Moto

Preguntas que entiende por reglas (sin IA, para que no invente): "¿me alcanza para ir a X (y volver)?" y
"mañana salgo a las 9 a X" (propone meta de carga y a qué hora empezar; el Moto lo aplica solo si tocas "Aplicar").
Lo demás va a la IA local con un resumen de tus datos de contexto (~50 s); si la pregunta empieza con "#", a Claude Haiku
por la API (~2 s), con la IA local de respaldo.
"""
import datetime as dt, http.server, json, math, os, re, secrets, subprocess, sys, threading, time, urllib.parse, urllib.request
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import copiloto as C
import periodos as P

PUERTO = 8344
CONF = os.path.expanduser("~/.config/thecat/escucha.json")
PY = os.path.expanduser("~/.local/share/thecat-venv/bin/python")
AQUI = os.path.dirname(os.path.abspath(__file__))
UA = {"User-Agent": "thecat-copiloto/1.0"}


def llave():
    if not os.path.exists(CONF):
        json.dump({"llave": secrets.token_urlsafe(24)}, open(CONF, "w")); os.chmod(CONF, 0o600)
    return json.load(open(CONF))["llave"]


def lugar_buscar(q, cerca=None):
    """Destino por nombre (OpenStreetMap, solo Chile)."""
    p = {"q": q, "format": "json", "limit": 1, "countrycodes": "cl", "accept-language": "es"}
    if cerca: p.update(viewbox=f"{cerca[1] - 1.5},{cerca[0] + 1.5},{cerca[1] + 1.5},{cerca[0] - 1.5}", bounded=0)
    r = json.loads(urllib.request.urlopen(urllib.request.Request("https://nominatim.openstreetmap.org/search?" + urllib.parse.urlencode(p), headers=UA), timeout=20).read())
    return (float(r[0]["lat"]), float(r[0]["lon"]), r[0]["display_name"].split(",")[0]) if r else None


def ruta(a, b):
    """Distancia (km) y duración (min) por calles (OSRM). El origen va redondeado a ~1 km: no se manda la ubicación exacta."""
    u = f"https://router.project-osrm.org/route/v1/driving/{round(a[1], 2)},{round(a[0], 2)};{b[1]},{b[0]}?overview=false"
    r = json.loads(urllib.request.urlopen(urllib.request.Request(u, headers=UA), timeout=20).read())
    return r["routes"][0]["distance"] / 1000, r["routes"][0]["duration"] / 60


def consumo(vel_media):
    """kWh cada 100 km según tus viajes de los últimos 60 días (los de velocidad parecida, si hay)."""
    corte = time.time() - 60 * 86400
    hs = [h for h in P.todos() if h["_t0"] >= corte]
    parecidos = [h for h in hs if abs(h["vel_media_andando"] - vel_media) < 20]
    m = P.metricas(parecidos) if sum(h["km"] for h in parecidos) >= 40 else P.metricas(hs)
    return m["kwh100"] or 15.0


def casa():
    """Ubicación de la casa: donde más se carga (de las cargas del Moto, que quedan solo en este PC)."""
    d = os.path.join(P.PRIV, "cargas")
    pts = [json.load(open(os.path.join(d, f))) for f in os.listdir(d)] if os.path.isdir(d) else []
    pts = [p for p in pts if p.get("lugar") == "casa" and p.get("lat")]
    return (pts[0]["lat"], pts[0]["lon"]) if pts else None


def potencia_casa():
    d = os.path.join(P.PRIV, "cargas")
    kws = []
    for f in (os.listdir(d) if os.path.isdir(d) else []):
        j = json.load(open(os.path.join(d, f)))
        if j.get("lugar") == "casa" and j.get("kwh") and j.get("fin") and j["fin"] > j["inicio"]:
            kws.append(j["kwh"] / ((j["fin"] - j["inicio"]) / 3600000))
    return sorted(kws)[len(kws) // 2] if kws else 3.0


def destino_en(texto):
    m = re.search(r"\b(?:a|hasta|hacia|para ir a)\s+([A-ZÁÉÍÓÚÑa-záéíóúñ][\wáéíóúñ .'-]{2,40}?)(?:\s+y\s+volver|\s+ida|\s+mañana|\s+a las|\s+sin|\?|$|,)", texto)
    return m[1].strip() if m else None


def alcanza(texto, soc, desde):
    dest = destino_en(texto)
    if not dest: return None
    d = lugar_buscar(dest, desde)
    if not d: return dict(respuesta=f"No encontré «{dest}» en el mapa. Prueba con el nombre de la ciudad o comuna.")
    km, mins = ruta(desde, d)
    vuelta = bool(re.search(r"volver|vuelta|regres", texto, re.I))
    total = km * (2 if vuelta else 1)
    k = consumo(km / max(mins, 1) * 60)
    pct = total * k / 100 / P.NOMINAL_KWH * 100
    llega = soc - pct
    viaje = f"{'ir y volver a' if vuelta else 'llegar a'} {d[2]} ({round(total)} km)"
    if llega >= 15: r = f"Sí. Para {viaje} se usan cerca de {round(pct)} % de batería y tienes {round(soc)} %: llegarías con unos {round(llega)} %."
    elif llega >= 5: r = f"Justo. Para {viaje} se usan cerca de {round(pct)} % y tienes {round(soc)} %: llegarías con unos {round(llega)} %, poco margen. Mejor cargar un poco antes."
    else: r = f"No alcanza. Para {viaje} se usan cerca de {round(pct)} % y tienes {round(soc)} %. Te faltan unos {round(15 - llega)} % para llegar con margen."
    return dict(respuesta=r + f" (Con tu consumo real de {k} kWh cada 100 km en viajes parecidos.)")


def plan(texto, soc, desde):
    h = re.search(r"\b(?:a las|tipo|como a las)\s+(\d{1,2})(?:[:.](\d{2}))?", texto)
    if not re.search(r"\bmañana\b", texto, re.I) or not h: return None
    dest = destino_en(texto)
    if not dest: return dict(respuesta="¿A dónde vas mañana? Dime por ejemplo: «mañana salgo a las 9 a Santiago».")
    d = lugar_buscar(dest, desde)
    if not d: return dict(respuesta=f"No encontré «{dest}» en el mapa.")
    origen = casa() or desde
    km, mins = ruta(origen, d)
    solo_ida = bool(re.search(r"solo ida|me quedo|cargo all", texto, re.I))
    total = km * (1 if solo_ida else 2)
    k = consumo(km / max(mins, 1) * 60)
    necesita = total * k / 100 / P.NOMINAL_KWH * 100
    meta = int(min(100, max(50, math.ceil((necesita + 20) / 5) * 5)))
    salida = (dt.datetime.now(C.TZ) + dt.timedelta(days=1)).replace(hour=int(h[1]), minute=int(h[2] or 0), second=0, microsecond=0)
    horas = max(0, (meta - soc) / 100 * P.NOMINAL_KWH / 0.9 / potencia_casa())
    inicio = salida - dt.timedelta(hours=horas + 0.5)
    pausa = max(0, round((inicio - dt.datetime.now(C.TZ)).total_seconds() / 60))
    viaje = f"{'ida' if solo_ida else 'ida y vuelta'} a {d[2]}, {round(total)} km"
    if meta <= soc:
        return dict(respuesta=f"Para mañana ({viaje}) se usan cerca de {round(necesita)} %. Ya tienes {round(soc)} %: no hace falta cargar.")
    return dict(respuesta=f"Para mañana ({viaje}) se usan cerca de {round(necesita)} %. Propongo cargar hasta {meta} %, empezando a las "
                          f"{inicio:%H:%M} para que termine cerca de las {salida:%H:%M} (la batería descansa mejor sin quedar llena toda la noche).",
                plan=dict(meta=meta, pausa_min=pausa, inicio=inicio.strftime("%H:%M")))


def libre(texto, claude=False):
    """Pregunta libre: la IA con tus datos de los últimos 30 días."""
    corte = time.time() - 30 * 86400
    hs = [h for h in P.todos() if h["_t0"] >= corte]
    m = P.metricas(hs)
    ult = sorted(hs, key=lambda h: h["_t0"])[-8:]
    datos = [f"- Últimos 30 días: {m['viajes']} viajes, {m['km']} km, {m['minutos']} min; frenadas bruscas: {m['frenadas']}"
             + (f" ({m['frenadas100']} cada 100 km)" if m["frenadas100"] is not None else "")
             + (f"; energía recuperada {m['regen_kwh100']} kWh cada 100 km" if m["regen_kwh100"] is not None else "") + (f"; consumo {m['kwh100']} kWh cada 100 km" if m["kwh100"] else "") + "."]
    def viaje(h):
        t = f"- Viaje {h['fecha']}: de {h['desde']} a {h['hasta']}, {h['km']} km, {h['minutos']} min"
        # velocidad (17-dic: el usuario preguntó por ella y no estaba en los datos)
        if h.get("vel_media_andando"): t += f", velocidad media andando {h['vel_media_andando']} km/h"
        if h.get("vel_max"): t += f", máxima {h['vel_max']} km/h"
        if h.get("segundos_sobre_limite_mas_10"):
            t += f", {round(h['segundos_sobre_limite_mas_10'] / 60, 1)} min a más de 10 km/h sobre el límite"
            ex = h.get("_exceso") or {}
            if h.get("peor_exceso"): t += f" (peor: {h['peor_exceso']} km/h sobre el límite" + (f" en {ex['lugar']}, {ex['hora']}" if ex.get("lugar") else "") + ")"
        t += f", {h['n_frenadas']} frenadas bruscas"
        if h.get("n_aceleraciones"): t += f", {h['n_aceleraciones']} aceleraciones bruscas"
        return t + "."
    datos += [viaje(h) for h in ult]
    sa = P.salud()
    if sa: datos.append(f"- Capacidad estimada de la batería: {sa[-1][1]} kWh (de unos {P.NOMINAL_KWH} kWh de fábrica).")
    ini = dt.datetime.now(C.TZ).replace(day=1, hour=0, minute=0, second=0)
    cs = P.cargas(ini, dt.datetime.now(C.TZ) + dt.timedelta(days=1)); co = P.costos()
    if cs:
        kwh = round(sum(c["kwh"] for c in cs), 1)
        datos.append(f"- Este mes cargaste {kwh} kWh, unos ${round(kwh * co['tarifa_kwh']):,}".replace(",", ".") + " de luz.")
    ctx = "\n".join(datos)
    sistema = ("Eres el copiloto de un auto eléctrico y respondes preguntas del conductor sobre sus datos. Responde en 1 a 3 frases, "
               "tuteando, cálido y directo. " + C.REGISTRO + "Usa solo los datos entregados con sus números tal cual; si no están, "
               "di que no tienes ese dato. Casi nunca en primera persona.")
    # "#" al inicio de la pregunta (17-dic, a elección del usuario): Claude Haiku por la API, ~2 s en vez de ~50 s de la IA
    # local; con el mismo control de cifras, y si falla (sin internet, etc.) sigue con la IA local
    if claude:
        try:
            t = C.chilenizar(C.pedir_nota_claude(f"Datos:\n{ctx}\n\nPregunta: {texto}", sistema=sistema, ejemplos=False))
            if C.cifras_ok(t, ctx + " " + texto): return dict(respuesta=t)
            C.log("pregunta con Claude: cifras que no están en los datos, sigo con la IA local")
        except Exception as e:
            C.log(f"pregunta con Claude: {e}; sigo con la IA local")
    pr = None
    if not C.ia_viva():
        pr = subprocess.Popen([C.IA_INICIO], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        for _ in range(90):
            if C.ia_viva(): break
            time.sleep(2)
    try:
        for _ in range(3):
            r = json.loads(urllib.request.urlopen(urllib.request.Request(C.IA_URL + "/v1/chat/completions", json.dumps({
                "model": "gemma3-4b", "max_tokens": 220, "temperature": 0.5,
                "messages": [{"role": "system", "content": sistema}, {"role": "user", "content": f"Datos:\n{ctx}\n\nPregunta: {texto}"}]}).encode(),
                {"Content-Type": "application/json"}), timeout=600).read())
            t = C.chilenizar(r["choices"][0]["message"]["content"].strip())
            if C.cifras_ok(t, ctx + " " + texto): return dict(respuesta=t)
        return dict(respuesta="No logré una respuesta confiable con tus datos. Prueba preguntarlo de otra forma.")
    finally:
        if pr: pr.terminate()


_videos = threading.Lock()

def video(clave, personaje):
    """Graba el video del resumen (tools/video_resumen.py), lo pasa al Moto y le avisa (lo copia a Películas/The Cat)."""
    with _videos:                                      # de a uno: cada uno usa Chrome y la voz
        C.log(f"video {clave} (pedido desde el Moto)")
        r = subprocess.run([PY, os.path.join(AQUI, "video_resumen.py"), clave, personaje], capture_output=True, text=True, timeout=1800)
        mp4 = os.path.join(C.A, "videos", f"{clave}.mp4")
        if r.returncode != 0 or not os.path.exists(mp4): C.log(f"video {clave}: no salió ({r.stderr[-200:]})"); return
        try: _, moto = C.telefonos()
        except Exception as e: C.log(f"video {clave}: buscando el Moto: {e}"); return
        if not moto: C.log(f"video {clave}: listo en el PC, el Moto no está a mano"); return
        dest = f"/sdcard/Android/data/cl.faith.thecat.toolkit/files/videos/{clave}.mp4"
        if subprocess.run([C.ADB, "-s", moto, "push", mp4, dest], capture_output=True, timeout=300).returncode != 0:
            C.log(f"video {clave}: no pude pasarlo al Moto"); return
        C.adb("shell", f"am broadcast -n cl.faith.thecat.toolkit/.ResumenAviso --es video {clave}", s=moto)
        C.log(f"video {clave} en el Moto")


def responder(j):
    texto = (j.get("texto") or "").strip()
    claude = texto.startswith("#"); texto = texto.lstrip("#").strip()
    soc = float(j.get("soc") or 0); desde = (j["lat"], j["lon"]) if j.get("lat") else casa()
    if not texto: return dict(respuesta="¿Qué quieres saber?")
    C.log(f"pregunta del Moto: {texto[:80]}")
    try:
        return plan(texto, soc, desde) or (alcanza(texto, soc, desde) if re.search(r"alcanza|llego|me da|llegar", texto, re.I) else None) or libre(texto, claude)
    except Exception as e:
        C.log(f"pregunta: {e}"); return dict(respuesta=f"No pude responder: {e}")


class H(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a): pass

    def _json(self, code, d):
        b = json.dumps(d, ensure_ascii=False).encode()
        self.send_response(code); self.send_header("Content-Type", "application/json; charset=utf-8"); self.send_header("Content-Length", str(len(b)))
        self.end_headers(); self.wfile.write(b)

    def do_POST(self):
        try: j = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"{}")
        except Exception: return self._json(400, {"respuesta": "Pedido inválido"})
        if not secrets.compare_digest(str(j.get("llave", "")), llave()): return self._json(403, {"respuesta": "Llave incorrecta"})
        if self.path == "/tele":
            clave = re.sub(r"[^\w-]", "", j.get("clave", ""))
            personaje = j.get("personaje") if j.get("personaje") in ("visor", "gato", "luces") else "visor"
            if not os.path.exists(os.path.join(C.RESUMENES, clave + ".json")): return self._json(404, {"respuesta": "El PC no tiene ese resumen"})
            threading.Thread(target=lambda: subprocess.run([PY, os.path.join(AQUI, "tele_resumen.py"), clave, personaje], capture_output=True), daemon=True).start()
            return self._json(200, {"respuesta": "Preparando la voz y abriendo la tele…"})
        if self.path == "/generar":                     # resumen de un viaje que aún no lo tiene (botón en la lista de viajes)
            ini = int(j.get("inicio_ms") or 0)
            personaje = j.get("personaje") if j.get("personaje") in ("visor", "gato", "luces") else "visor"
            v = j.get("viaje") or {}
            fn = C.viaje_de(ini) if not v else None; arg_datos = []      # con datos de la app: viaje sin registro del Moto
            if fn and time.time() - os.path.getmtime(os.path.join(C.A, "moto", fn)) > 900:
                bb = C.base_csv(os.path.join(C.A, "moto", fn))
                if not bb or bb["km"] < C.KM_BREVE:
                    return self._json(200, {"no_aplica": True, "respuesta": "Ese registro no tiene resumen: el auto casi no se movió."})
            if not fn:
                if ini >= 1795489200000 and not v: pass      # reciente: el registro se baja del Moto en la pasada
                elif v.get("ruta") or v.get("ini_lat"):
                    d = os.path.join(C.A, "moto_privado", "pedidos"); os.makedirs(d, exist_ok=True)   # tiene ubicaciones: solo en este PC
                    f = os.path.join(d, f"{ini}.json"); json.dump(v, open(f, "w")); arg_datos = ["--datos", f]
                else:
                    return self._json(200, {"no_aplica": True, "respuesta": "Ese viaje no tiene resumen: no hay registro del recorrido."})
            arg = [sys.executable, os.path.join(AQUI, "copiloto.py"), "--generar", str(ini)] + arg_datos + (["--tele", personaje] if j.get("tele") else [])
            subprocess.Popen(arg, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True)
            return self._json(200, {"respuesta": "El PC lo está preparando (unos minutos; si está ocupado con otros, espera su turno). Te llega un aviso cuando esté"
                                                 + (" y se abre en la tele." if j.get("tele") else ".")})
        if self.path == "/video":                       # 9-dic: botón 🎬 Video del resumen
            clave = re.sub(r"[^\w-]", "", j.get("clave", ""))
            personaje = j.get("personaje") if j.get("personaje") in ("visor", "gato", "luces") else "visor"
            if not os.path.exists(os.path.join(C.RESUMENES, clave + ".json")): return self._json(404, {"respuesta": "El PC no tiene ese resumen"})
            threading.Thread(target=video, args=(clave, personaje), daemon=True).start()
            return self._json(200, {"respuesta": "El PC está grabando el video (dura lo mismo que el resumen, más un poco). Te llega un aviso cuando esté."})
        if self.path == "/pregunta": return self._json(200, responder(j))
        self._json(404, {"respuesta": "?"})


CRT = os.path.expanduser("~/.config/thecat/escucha.crt")
KEY = os.path.expanduser("~/.config/thecat/escucha.key")

def certificado():
    """TLS con certificado propio (17-dic): Let's Encrypt no sirve en una IP de la red de la casa, pero tampoco hace
    falta: el Moto no confía en autoridades sino en la huella exacta de este certificado (la recibe por adb en pc.json).
    Así nadie en el Wi-Fi ve la llave, las preguntas ni la ubicación, ni puede hacerse pasar por el PC."""
    if not (os.path.exists(CRT) and os.path.exists(KEY)):
        subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes",
                        "-keyout", KEY, "-out", CRT, "-days", "3650", "-subj", "/CN=thecat-pc"], check=True, capture_output=True)
        os.chmod(KEY, 0o600)
    return CRT, KEY

def huella():
    """SHA-256 del certificado (DER), en hex: lo que el Moto fija."""
    import hashlib, ssl
    return hashlib.sha256(ssl.PEM_cert_to_DER_cert(open(certificado()[0]).read())).hexdigest()


if __name__ == "__main__":
    import ssl
    llave()
    srv = http.server.ThreadingHTTPServer(("0.0.0.0", PUERTO), H)
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER); ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(*certificado())
    srv.socket = ctx.wrap_socket(srv.socket, server_side=True)
    srv.serve_forever()
