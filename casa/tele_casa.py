#!/usr/bin/env python3
"""
The Cat Casa: videos del Moto a la tele (16-dic, pedido del usuario). Servidor web en el teléfono de la casa, que
siempre está prendido, puerto 8093:

  POST /video   (cuerpo = el video; X-Ts, X-Firma)   → lo guarda, prende la tele si hace falta y lo abre en ella
  POST /enlace  (cuerpo = URL;      X-Ts, X-Firma)   → YouTube en su app de la tele; otro enlace, en su navegador
  POST /teleon, /teleoff                            → prender (Wake-on-LAN) o apagar la tele (Domótica, 25-dic)
  GET  /t/<token>/video.html, /t/<token>/v          → la página y el video para la tele (con rangos, para adelantar)

Firma: HMAC-SHA256 con minicat.shareKey de "tele.<ts>" (12 bytes en hex), como las órdenes del Toolkit; ts en ms y
de hace menos de 5 min. El token de la tele cambia en cada arranque. Solo se guarda el último video.
La tele: tools/tele.py (IP, llave del enlace y MAC en ~/.config/thecat/tele.json).
"""
import base64, hashlib, hmac, http.server, json, os, re, secrets, socket, sys, threading, time

HOME = os.path.expanduser("~")
sys.path.insert(0, os.path.join(HOME, "autoinfo/tools"))
import tele

PUERTO = 8093
DIR = os.path.join(HOME, "casa/tele")
VIDEO = os.path.join(DIR, "video")
LOG = os.path.join(HOME, "casa/tele.log")
TOKEN = secrets.token_hex(8)
estado = {"tipo": "video/mp4"}

PAGINA = """<!DOCTYPE html><html><head><meta charset="utf-8"><title>The Cat</title>
<style>html,body{margin:0;height:100%;background:#000;overflow:hidden}video{width:100%;height:100%;object-fit:contain}
#m{position:fixed;bottom:4%;width:100%;text-align:center;color:#fff;font:32px sans-serif;text-shadow:0 0 8px #000}</style></head>
<body><video id="v" src="v?__V__" autoplay playsinline></video><div id="m"></div><script>
var v=document.getElementById("v"),m=document.getElementById("m");
function msg(t){m.textContent=t;}
var p=v.play(); if(p&&p.catch)p.catch(function(){v.muted=true;v.play();msg("Sin sonido: presiona OK en el control");});
document.addEventListener("keydown",function(e){ if(e.keyCode==13){ if(v.muted){v.muted=false;msg("");} else if(v.paused)v.play(); else v.pause(); }
 else if(e.keyCode==37)v.currentTime-=10; else if(e.keyCode==39)v.currentTime+=10; });
v.addEventListener("ended",function(){msg("Fin");}); v.addEventListener("error",function(){msg("La tele no puede reproducir este video");});
</script></body></html>"""


def log(m):
    with open(LOG, "a") as f: f.write(time.strftime("%Y-%m-%d %H:%M:%S ") + m + "\n")


def props():
    p = {}
    for l in open(os.path.join(HOME, "autoinfo/local.properties")):
        if "=" in l: k, v = l.split("=", 1); p[k.strip()] = v.strip()
    return p
CLAVE = base64.b64decode(props()["minicat.shareKey"])


usadas = {}   # firmas ya aceptadas (ts → hora): cada orden vale una sola vez, así no sirve repetir una copiada de la red

def firma_ok(ts, s):
    try: viejo = abs(time.time() * 1000 - int(ts)) > 5 * 60_000
    except Exception: return False
    if viejo or ts in usadas or not hmac.compare_digest(hmac.new(CLAVE, f"tele.{ts}".encode(), hashlib.sha256).digest()[:12].hex(), s or ""):
        return False
    ahora = time.time()
    for k in [k for k, t in usadas.items() if ahora - t > 600]: del usadas[k]
    usadas[ts] = ahora
    return True


def mi_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try: s.connect(("10.255.255.255", 1)); return s.getsockname()[0]
    finally: s.close()


def despertar():
    """Si la tele no contesta, Wake-on-LAN y espera a que su protocolo responda (hasta 60 s, repitiendo el paquete cada
    3 s: tras horas apagada la tele a veces no despierta con el primero)."""
    ip = tele.conf().get("ip")
    def viva():
        # El puerto abierto no basta: recién apagada (o en reposo con red) la tele lo deja abierto con la pantalla
        # negra. Viva = se enlaza y dice que la pantalla está activa
        try: socket.create_connection((ip, 3001), timeout=1.5).close()
        except OSError: return False
        try:
            ws = tele.conectar(espera_enlace=4)
            try: estado = tele.pedir(ws, "ssap://com.webos.service.tvpower/power/getPowerState").get("payload", {})
            finally: ws.close()
            return estado.get("state", "Active") == "Active" if estado.get("returnValue", True) else True
        except Exception: return False
    if viva(): return False
    tele.prender(); log("tele apagada: la prendo")
    inicio = time.time(); otro = inicio + 3
    while time.time() < inicio + 60:
        if viva():
            log(f"tele despierta en {time.time() - inicio:.0f} s"); time.sleep(4); return True
        if time.time() >= otro: tele.prender(); otro = time.time() + 3
        time.sleep(1)
    raise RuntimeError("mandé el encendido pero la tele no despertó")


def en_tele(uri, payload):
    despertar()
    ws = tele.conectar(espera_enlace=20)
    try:
        r = tele.pedir(ws, uri, payload)
        if r.get("type") == "error": raise RuntimeError(r.get("error"))
    finally: ws.close()


def abrir_enlace(url):
    yt = re.search(r"(?:youtu\.be/|youtube\.com/(?:watch\?(?:.*&)?v=|shorts/|live/|embed/))([A-Za-z0-9_-]{11})", url)
    if yt: en_tele("ssap://system.launcher/launch", {"id": "youtube.leanback.v4", "contentId": yt[1]}); return "YouTube en la tele."
    en_tele("ssap://system.launcher/open", {"target": url}); return "Abierto en la tele."


# ---------------------------------------------------------------- videollamada (17-dic, pedido del usuario)
# Jitsi Meet (app org.jitsi.meet): sala fija con nombre secreto (derivado de shareKey, igual que en el Toolkit). El teléfono
# entra como "Casa" sin pantalla previa, prende micrófono y cámara de atrás y transmite su pantalla a la tele (Chromecast
# integrado). Los toques los hace por adb a sí mismo (depuración inalámbrica; la app casacam la mantiene prendida).
SALA = "thecat-" + hmac.new(CLAVE, b"sala", hashlib.sha256).hexdigest()[:16]
LLAMADA = os.path.join(HOME, "casa/llamada")          # mientras existe, la vigilancia no usa la cámara
PUERTO_ADB = os.path.join(HOME, "casa/adb_puerto")
MAX_LLAMADA_S = 2 * 3600
llamada = {"hilo": None, "fin": 0}

def _adb(*a, timeout=20):
    import subprocess
    dev = open(PUERTO_ADB).read().strip() if os.path.exists(PUERTO_ADB) else ""
    return subprocess.run(["adb", "-s", dev, *a], capture_output=True, text=True, timeout=timeout).stdout

def _adb_ok(p):
    import subprocess
    try: return subprocess.run(["adb", "-s", f"127.0.0.1:{p}", "shell", "echo", "ok"], capture_output=True, text=True, timeout=8).stdout.strip() == "ok"
    except Exception: return False

def adb_listo():
    """adb a sí mismo: prueba el puerto guardado; si no, busca el de la depuración inalámbrica entre 30000 y 50000."""
    import subprocess
    if os.path.exists(PUERTO_ADB):
        try:
            if _adb("shell", "echo", "ok", timeout=8).strip() == "ok": return True
        except Exception: pass
    for p in range(30000, 50000):
        s = socket.socket(); s.settimeout(0.02)
        abierto = s.connect_ex(("127.0.0.1", p)) == 0; s.close()
        if not abierto: continue
        try: r = subprocess.run(["adb", "connect", f"127.0.0.1:{p}"], capture_output=True, text=True, timeout=6).stdout
        except Exception: continue
        if "connected to" not in r or _adb_ok(p) is False:
            subprocess.run(["adb", "disconnect", f"127.0.0.1:{p}"], capture_output=True, timeout=6); continue
        open(PUERTO_ADB, "w").write(f"127.0.0.1:{p}"); return True
    return False

def _pantalla():
    """Elementos visibles: [(texto o descripción, (x, y))]."""
    _adb("shell", "uiautomator", "dump", "/sdcard/ui_casa.xml", timeout=30)
    x = _adb("shell", "cat", "/sdcard/ui_casa.xml")
    out = []
    for m in re.finditer(r'<node [^>]*?(?:text="([^"]*)")[^>]*?content-desc="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', x):
        t = m.group(1) or m.group(2)
        if t: out.append((t, ((int(m.group(3)) + int(m.group(5))) // 2, (int(m.group(4)) + int(m.group(6))) // 2)))
    return out

def _tocar(etiqueta, intentos=6, espera=2.0):
    for _ in range(intentos):
        for t, (x, y) in _pantalla():
            if re.search(etiqueta, t, re.I): _adb("shell", "input", "tap", str(x), str(y)); return True
        time.sleep(espera)
    return False

def transmitir_a_tele():
    _adb("shell", "am", "start", "-f", "0x10008000", "-a", "android.settings.CAST_SETTINGS")
    if not _tocar(r"^\[LG\]", intentos=10): raise RuntimeError("el teléfono no encontró la tele para transmitir")
    _tocar(r"^Comenzar ahora$", intentos=5)
    time.sleep(4)
    _adb("shell", "monkey", "-p", "org.jitsi.meet", "-c", "android.intent.category.LAUNCHER", "1")

def llamar():
    if llamada["hilo"] and llamada["hilo"].is_alive(): return "ya hay una llamada"
    def hilo():
        try:
            open(LLAMADA, "w").write(str(time.time()))
            try:
                import cam; cam.orden("armar 0")
            except Exception: pass
            llamada["prendi"] = despertar(); llamada["app"] = None
            if not adb_listo(): raise RuntimeError("sin adb a mí mismo (¿depuración inalámbrica apagada?)")
            _adb("shell", "input", "keyevent", "KEYCODE_WAKEUP"); _adb("shell", "wm", "dismiss-keyguard")
            url = (f"https://meet.jit.si/{SALA}#config.prejoinConfig.enabled=false&config.prejoinPageEnabled=false"
                   "&config.startWithAudioMuted=false&config.startWithVideoMuted=false&userInfo.displayName=%22Casa%22")
            _adb("shell", "am", "start", "-a", "android.intent.action.VIEW", "-d", f"'{url}'", "org.jitsi.meet")
            # espera a estar dentro: la sala de espera dice "Lobby" / "Pidiendo entrar"; dentro ya no (lecturas vacías no cuentan)
            dentro = False
            for _ in range(60):
                time.sleep(5)
                p = [t for t, _ in _pantalla()]
                if any(t == "No volver a mostrar" for t in p): _tocar("^No volver a mostrar$", 1)
                if p and not any(t == "Lobby" or t.startswith("Pidiendo entrar") for t in p): dentro = True; break
            if not dentro: raise RuntimeError("nadie me dejó entrar a la sala en 5 min")
            # La barra de Jitsi no se deja leer: posiciones fijas (pantalla horizontal 2300×1080). Desde la sala de espera
            # se entra con micrófono y cámara apagados: un toque a cada uno, y la cámara de atrás (mira al living)
            time.sleep(3)
            for x, y, pausa in ((1150, 400, 1.5), (490, 1000, 1.5), (678, 1000, 4), (1953, 80, 2)):
                _adb("shell", "input", "tap", str(x), str(y)); time.sleep(pausa)
            _adb("shell", "media", "volume", "--stream", "3", "--set", "15")
            transmitir_a_tele()
            llamada["app"] = app_tele()
            log("videollamada: dentro y en la tele"); avisar_moto("📞 La casa está en la llamada (y en la tele).", etiqueta="llamada")
            fin = time.time() + MAX_LLAMADA_S
            # termina sola cuando Jitsi suelta la cámara (reunión terminada para todos, o sacaron a "Casa") o tras 2 h
            sin_camara = solo = 0
            while os.path.exists(LLAMADA) and time.time() < fin:
                time.sleep(10)
                try:
                    d = _adb("shell", "dumpsys", "media.camera")
                    usa = "org.jitsi.meet" in d.split("Active Camera Clients:", 1)[-1].split("]", 1)[0]
                except Exception: usa = True
                sin_camara = 0 if usa else sin_camara + 1
                if sin_camara >= 2: log("videollamada: Jitsi soltó la cámara, la reunión terminó"); break
                # "Abrir el panel de participantes. N participantes": si "Casa" queda sola 1 min, cuelga
                try: n = next((int(m.group(1)) for t, _ in _pantalla() for m in [re.search(r"(\d+) participantes", t)] if m), None)
                except Exception: n = None
                if n == 1: solo += 1
                elif n: solo = 0
                if n == 1 and solo >= 6: log("videollamada: quedé sola, cuelgo"); break
        except Exception as x:
            log(f"videollamada: {x}"); avisar_moto(f"📞 No pude entrar a la llamada: {x}")
        finally:
            colgar(aviso=True)
    llamada["hilo"] = threading.Thread(target=hilo, daemon=True); llamada["hilo"].start()
    return "llamando"

def app_tele():
    """Aplicación al frente en la tele (p. ej. "netflix"), o None si no contesta."""
    try:
        ws = tele.conectar(espera_enlace=5)
        try: return tele.pedir(ws, "ssap://com.webos.applicationManager/getForegroundAppInfo").get("payload", {}).get("appId") or None
        finally: ws.close()
    except Exception: return None


def colgar(aviso=True):
    try: os.remove(LLAMADA)
    except FileNotFoundError: pass
    try: _adb("shell", "am", "force-stop", "org.jitsi.meet")
    except Exception: pass
    # 17-dic (pedido del usuario: se cambió a Netflix y se la apagaron): la tele se apaga solo si la prendió la llamada
    # y sigue mostrando la llamada; si ya estaba prendida o alguien cambió de aplicación, queda como está
    app = app_tele()
    if llamada.get("prendi") and (llamada.get("app") is None or app == llamada.get("app")):
        try:
            ws = tele.conectar(espera_enlace=10); tele.pedir(ws, "ssap://system/turnOff"); ws.close()
        except Exception: pass
    elif app: log(f"videollamada: la tele queda prendida ({app})")
    llamada["prendi"] = False
    log("videollamada: colgada")
    if aviso: avisar_moto("📞 Colgué en la casa.", etiqueta="llamada")
    return "colgada"


def avisar_moto(texto, **extra):
    try:
        import orden_sidekick as o
        o.send("avisos", *o.pack("casa", {"texto": texto, **extra}))
    except Exception as x: log(f"aviso: {x}")


def desde_drive(d):
    """Baja el video con el permiso del Toolkit (solo ve lo que el Toolkit subió; dura 1 h), lo borra de Drive y lo abre."""
    try:
        if d.get("url"): avisar_moto("📺 " + abrir_enlace(d["url"])); return
        import urllib.request
        h = {"Authorization": "Bearer " + d["token"]}
        os.makedirs(DIR, exist_ok=True)
        t0 = time.time()
        with urllib.request.urlopen(urllib.request.Request(f"https://www.googleapis.com/drive/v3/files/{d['video']}?alt=media", headers=h), timeout=60) as r, \
             open(VIDEO + ".tmp", "wb") as f:
            while True:
                b = r.read(256 * 1024)
                if not b: break
                f.write(b)
        os.replace(VIDEO + ".tmp", VIDEO); estado["tipo"] = d.get("tipo") or "video/mp4"
        log(f"video de Drive: {os.path.getsize(VIDEO) / 1e6:.1f} MB en {time.time() - t0:.0f} s")
        try: urllib.request.urlopen(urllib.request.Request(f"https://www.googleapis.com/drive/v3/files/{d['video']}", headers=h, method="DELETE"), timeout=30)
        except Exception as x: log(f"no pude borrar el video de Drive: {x}")
        en_tele("ssap://system.launcher/open", {"target": f"http://{mi_ip()}:{PUERTO}/t/{TOKEN}/video.html?v={int(time.time())}"})
        avisar_moto("📺 El video ya está en la tele.")
    except Exception as x:
        log(f"drive: {x}"); avisar_moto(f"📺 No pude poner el video en la tele: {x}")


class H(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a): pass

    def responder(self, code, cuerpo, tipo="application/json"):
        b = cuerpo if isinstance(cuerpo, bytes) else cuerpo.encode()
        self.send_response(code); self.send_header("Content-Type", tipo); self.send_header("Content-Length", str(len(b)))
        self.send_header("Cache-Control", "no-store"); self.end_headers(); self.wfile.write(b)

    def do_POST(self):
        if not firma_ok(self.headers.get("X-Ts"), self.headers.get("X-Firma")): return self.responder(403, '{"msg":"firma"}')
        n = int(self.headers.get("Content-Length") or 0)
        try:
            if self.path.startswith("/video"):
                os.makedirs(DIR, exist_ok=True)
                with open(VIDEO + ".tmp", "wb") as f:
                    falta = n
                    while falta > 0:
                        b = self.rfile.read(min(falta, 256 * 1024))
                        if not b: break
                        f.write(b); falta -= len(b)
                if falta: raise RuntimeError("el video llegó cortado")
                os.replace(VIDEO + ".tmp", VIDEO)
                estado["tipo"] = self.headers.get("Content-Type") or "video/mp4"
                log(f"video recibido ({n / 1e6:.1f} MB, {estado['tipo']})")
                en_tele("ssap://system.launcher/open", {"target": f"http://{mi_ip()}:{PUERTO}/t/{TOKEN}/video.html?v={int(time.time())}"})
                msg = "Video en la tele. OK = pausa/sonido, ◀ ▶ = 10 s."
            elif self.path.startswith("/drive"):
                # orden del Toolkit desde cualquier parte (vía casa/vigilancia.py): {"url"} o {"video": id, "tipo", "token"}
                d = json.loads(self.rfile.read(n))
                threading.Thread(target=desde_drive, args=(d,), daemon=True).start()
                msg = "recibido"
            elif self.path.startswith("/llamar"): msg = llamar()
            elif self.path.startswith("/colgar"): msg = colgar()
            # 25-dic (Domótica del Toolkit): prender o apagar la tele
            elif self.path.startswith("/teleon"): msg = "La tele se prendió" if despertar() else "La tele ya estaba prendida"
            elif self.path.startswith("/teleoff"):
                ws = tele.conectar(espera_enlace=10)
                try: tele.pedir(ws, "ssap://system/turnOff")
                finally: ws.close()
                msg = "Tele apagada"; log("tele apagada (orden del Toolkit)")
            elif self.path.startswith("/enlace"):
                url = self.rfile.read(n).decode().strip(); log(f"enlace: {url[:80]}")
                msg = abrir_enlace(url)
            else: return self.responder(404, '{"msg":"no"}')
            self.responder(200, json.dumps({"ok": True, "msg": msg}))
        except Exception as x:
            log(f"error: {x}"); self.responder(500, json.dumps({"ok": False, "msg": f"No se pudo: {x}"}))

    def do_GET(self):
        r = self.path.split("?")[0]
        pre = f"/t/{TOKEN}/"
        if r == pre + "video.html": return self.responder(200, PAGINA.replace("__V__", str(int(time.time()))), "text/html; charset=utf-8")
        if r != pre + "v" or not os.path.exists(VIDEO): return self.responder(404, "no", "text/plain")
        n = os.path.getsize(VIDEO)
        log(f"la tele pide el video ({self.headers.get('Range') or 'entero'})")
        m = re.match(r"bytes=(\d*)-(\d*)", self.headers.get("Range") or "")
        a, b = 0, n - 1
        if m:
            if not m[1] and m[2]: a = max(0, n - int(m[2]))
            else: a = int(m[1] or 0); b = min(int(m[2]), n - 1) if m[2] else n - 1
            if a > b: self.send_response(416); self.send_header("Content-Range", f"bytes */{n}"); self.end_headers(); return
            self.send_response(206); self.send_header("Content-Range", f"bytes {a}-{b}/{n}")
        else: self.send_response(200)
        self.send_header("Content-Type", estado["tipo"]); self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(b - a + 1)); self.end_headers()
        with open(VIDEO, "rb") as f:
            f.seek(a); falta = b - a + 1
            try:
                while falta > 0:
                    d = f.read(min(falta, 256 * 1024))
                    if not d: break
                    self.wfile.write(d); falta -= len(d)
            except (BrokenPipeError, ConnectionResetError): pass


if __name__ == "__main__":
    log("inicio")
    http.server.ThreadingHTTPServer(("0.0.0.0", PUERTO), H).serve_forever()
