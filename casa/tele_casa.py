#!/usr/bin/env python3
"""
The Cat Casa: videos del Moto a la tele (16-dic, pedido del usuario). Servidor web en el teléfono de la casa, que
siempre está prendido, puerto 8093:

  POST /video   (cuerpo = el video; X-Ts, X-Firma)   → lo guarda, prende la tele si hace falta y lo abre en ella
  POST /enlace  (cuerpo = URL;      X-Ts, X-Firma)   → YouTube en su app de la tele; otro enlace, en su navegador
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


def firma_ok(ts, s):
    try: viejo = abs(time.time() * 1000 - int(ts)) > 5 * 60_000
    except Exception: return False
    return not viejo and hmac.compare_digest(hmac.new(CLAVE, f"tele.{ts}".encode(), hashlib.sha256).digest()[:12].hex(), s or "")


def mi_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try: s.connect(("10.255.255.255", 1)); return s.getsockname()[0]
    finally: s.close()


def despertar():
    """Si la tele no contesta, Wake-on-LAN y espera a que su protocolo responda (hasta 30 s)."""
    ip = tele.conf().get("ip")
    def viva():
        try: socket.create_connection((ip, 3001), timeout=1.5).close(); return True
        except OSError: return False
    if viva(): return
    tele.prender(); log("tele apagada: la prendo")
    fin = time.time() + 30
    while time.time() < fin:
        if viva(): time.sleep(4); return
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


def avisar_moto(texto):
    try:
        import orden_sidekick as o
        o.send("avisos", *o.pack("casa", {"texto": texto}))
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
