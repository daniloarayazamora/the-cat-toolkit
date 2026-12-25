#!/usr/bin/env python3
"""
El resumen del día en la tele LG: arma una carpeta con la página animada (tele_resumen.html), el guion, los mapas y la
voz de cada frase (Piper, voz neural local en español), la sirve desde el PC por la red de la casa (20 min) y le dice
a la tele que la abra en su navegador.

  tele_resumen.py [clave] [personaje]     # clave: dia_AAAAMMDD, viaje_AAAAMMDD_HHMM, semana_2026-W49, mes_2026-12, anio_2026
                                          # (o solo AAAAMMDD = ese día; sin clave, el día más nuevo); personaje: visor | gato | luces

Usa el venv ~/.local/share/thecat-venv (piper-tts, websocket-client) y la voz en ~/ia/voces.
"""
import functools, http.server, json, os, re, shutil, socket, subprocess, sys, time

A = os.path.expanduser("~/thecat-analisis")
RESUMENES, SALIDA = os.path.join(A, "resumenes"), os.path.join(A, "tele")
VOZ = os.path.expanduser("~/ia/voces/es_MX-claude-high.onnx")
PY = os.path.expanduser("~/.local/share/thecat-venv/bin/python")
if not os.path.exists(PY): PY = sys.executable   # teléfono de la casa
AQUI = os.path.dirname(os.path.abspath(__file__))
PUERTO = 8342


FEMENINOS = {"carga", "frenada", "vez", "hora", "noche", "subida", "bajada", "semana", "aceleración", "parada", "vuelta", "cuesta", "curva", "persona"}
DECENAS = {2: "veinti", 3: "treinta y ", 4: "cuarenta y ", 5: "cincuenta y ", 6: "sesenta y ", 7: "setenta y ", 8: "ochenta y ", 9: "noventa y "}

def _uno(m):
    """1, 21, 31… delante de una palabra: "un viaje", "una hora", "veintiún kilómetros" (la voz decía "uno viaje")."""
    n, w = int(m[1]), m[2]
    if n % 10 != 1 or n == 11: return m[0]
    fem = w in FEMENINOS or (w.endswith("s") and w[:-1] in FEMENINOS) or (w.endswith("es") and w[:-2] in FEMENINOS)
    if n == 1: return ("una " if fem else "un ") + w
    return DECENAS[n // 10] + ("una" if fem else ("ún" if n == 21 else "un")) + " " + w


def para_voz(t):
    """Lo que la voz lee mejor escrito: unidades y horas."""
    t = re.sub(r"\$\s?(\d{1,3}(?:[.\s]\d{3})+|\d+)", lambda m: re.sub(r"[.\s]", "", m[1]) + " pesos", t)   # "$28.875" se leía en dólares
    t = re.sub(r"(\d{1,2}):(\d{2})", lambda m: f"{int(m[1])} {m[2]}" if m[2] != "00" else f"{int(m[1])} en punto", t)
    t = re.sub(r"(?<![\d.,])(\d{1,2}) ([a-záéíóúñ]+)", _uno, t)          # 9-dic: "1 viaje" se leía "uno viaje"
    t = t.replace("km/h", "kilómetros por hora").replace(" km", " kilómetros").replace("%", " por ciento").replace("°", " grados")
    return t


def armar(dia):
    g = json.load(open(os.path.join(RESUMENES, f"{dia}.json")))
    d = os.path.join(SALIDA, dia)
    os.makedirs(d, exist_ok=True)
    shutil.copy(os.path.join(AQUI, "..", "viajes", "src", "main", "assets", "tele", "index.html"), os.path.join(d, "index.html"))   # la misma página que sirve el Moto
    json.dump(g, open(os.path.join(d, "guion.json"), "w"), ensure_ascii=False)
    for fo in g.get("fondos", {}).values():
        shutil.copy(os.path.join(RESUMENES, fo["archivo"]), d)
    for i, e in enumerate(g["escenas"]):
        wav = os.path.join(d, f"voz_{i}.wav")
        marca = wav + ".txt"
        if os.path.exists(wav) and os.path.exists(marca) and open(marca).read() == e["texto"]: continue
        if not os.path.exists(VOZ): continue          # teléfono de la casa: sin Piper, la página va sin voz
        subprocess.run([PY, "-m", "piper", "-m", VOZ, "-f", wav, "--length-scale", "1.05"], input=para_voz(e["texto"]).encode(),
                       check=True, capture_output=True)
        open(marca, "w").write(e["texto"])
    return d


def ip_local():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.connect(("192.0.2.1", 9)); ip = s.getsockname()[0]; s.close()   # no envía nada: solo elige la interfaz de la red de la casa
    return ip


def servir(d, minutos=20):
    srv = http.server.ThreadingHTTPServer(("0.0.0.0", PUERTO), functools.partial(http.server.SimpleHTTPRequestHandler, directory=d))
    srv.timeout = 1
    fin = time.time() + minutos * 60
    while time.time() < fin: srv.handle_request()


if __name__ == "__main__":
    if len(sys.argv) > 2 and sys.argv[1] == "--servir": servir(sys.argv[2]); sys.exit()
    dias = sorted(f[:-5] for f in os.listdir(RESUMENES) if re.fullmatch(r"dia_\d{8}\.json", f))
    dia = next((a for a in sys.argv[1:] if a not in ("visor", "gato", "luces")), dias[-1] if dias else None)
    if dia and re.fullmatch(r"\d{8}", dia): dia = "dia_" + dia
    if not dia or not os.path.exists(os.path.join(RESUMENES, dia + ".json")): sys.exit("No hay ese resumen")
    personaje = next((a for a in sys.argv[1:] if a in ("visor", "gato", "luces")), "visor")
    d = armar(dia)
    pidf = os.path.join(SALIDA, "servidor.pid")                       # un solo servidor a la vez
    try: os.kill(int(open(pidf).read()), 15); time.sleep(0.5)
    except Exception: pass
    pr = subprocess.Popen([sys.executable, os.path.abspath(__file__), "--servir", d], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                          start_new_session=True)
    open(pidf, "w").write(str(pr.pid))
    time.sleep(1)
    url = f"http://{ip_local()}:{PUERTO}/index.html?v={int(time.time())}#{personaje}"
    subprocess.run([PY, os.path.join(AQUI, "tele.py"), "abrir", url], check=True)
    print("en la tele:", url)
