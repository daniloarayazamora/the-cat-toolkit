#!/usr/bin/env python3
"""
Un resumen (viaje, día, semana, mes o año) como archivo de video MP4 1080p con voz, para compartir: graba la misma
página de la tele con Chrome sin pantalla (Playwright) y le pone la voz de cada escena en su momento (ffmpeg).

  video_resumen.py CLAVE [personaje]      # → ~/thecat-analisis/videos/CLAVE.mp4

Usa el venv ~/.local/share/thecat-venv (playwright, imageio-ffmpeg) y Google Chrome instalado.
"""
import functools, http.server, json, os, subprocess, sys, tempfile, threading, time
import imageio_ffmpeg
from playwright.sync_api import sync_playwright
import tele_resumen as T

GANCHO = """window.__ini=[];window.__fin=0;var _p=HTMLMediaElement.prototype.play;
HTMLMediaElement.prototype.play=function(){var a=this;window.__ini.push([a.src,Date.now()]);a.addEventListener('ended',function(){window.__fin++});return _p.apply(this,arguments)};"""


def grabar(clave, personaje="visor"):
    d = T.armar(clave)
    n = len(json.load(open(os.path.join(d, "guion.json")))["escenas"])
    out_dir = os.path.join(T.A, "videos"); os.makedirs(out_dir, exist_ok=True)
    out = os.path.join(out_dir, f"{clave}.mp4")
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), functools.partial(http.server.SimpleHTTPRequestHandler, directory=d))
    srv.RequestHandlerClass.log_message = lambda *a: None
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    with tempfile.TemporaryDirectory() as tmp, sync_playwright() as p:
        b = p.chromium.launch(channel="chrome", args=["--autoplay-policy=no-user-gesture-required"])
        ctx = b.new_context(viewport={"width": 1920, "height": 1080}, record_video_dir=tmp, record_video_size={"width": 1920, "height": 1080})
        ctx.add_init_script(GANCHO)
        t0 = time.time() * 1000
        pg = ctx.new_page(); pg.goto(f"http://127.0.0.1:{srv.server_address[1]}/index.html#{personaje}")
        pg.wait_for_function(f"window.__fin >= {n}", timeout=900000, polling=500)
        time.sleep(4)                                   # la despedida queda unos segundos en pantalla
        ini = pg.evaluate("window.__ini"); video = pg.video.path(); ctx.close(); b.close()
        args, filt = [imageio_ffmpeg.get_ffmpeg_exe(), "-y", "-i", video], []
        for i, (src, t) in enumerate(ini):
            ms = max(0, round(t - t0))
            args += ["-i", os.path.join(d, os.path.basename(src))]
            filt.append(f"[{i + 1}:a]adelay={ms}|{ms}[a{i}]")
        filt.append("".join(f"[a{i}]" for i in range(len(ini))) + f"amix=inputs={len(ini)}:normalize=0[voz]")
        args += ["-filter_complex", ";".join(filt), "-map", "0:v", "-map", "[voz]", "-c:v", "libx264", "-pix_fmt", "yuv420p",
                 "-crf", "22", "-c:a", "aac", "-b:a", "160k", "-movflags", "+faststart", out]
        subprocess.run(args, check=True, capture_output=True)
    srv.shutdown()
    return out


if __name__ == "__main__":
    print(grabar(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else "visor"))
