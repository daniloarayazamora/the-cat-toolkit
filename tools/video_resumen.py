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
from PIL import Image, ImageDraw, ImageFilter, ImageFont
import tele_resumen as T

PORTADA_S = 2.5   # segundos de portada al inicio (tapa la carga de la página, que se graba en negro)


def gato(img, cx, cy, tam):
    """El gato de la tele (index.html, personaje "visor"), quieto y con el visor encendido. Coordenadas de 24×24."""
    k = 4; S = tam / 24 * k                                         # se dibuja 4× más grande y se reduce (bordes suaves)
    capa = Image.new("RGBA", (round(24 * S), round(24 * S)), (0, 0, 0, 0)); x = ImageDraw.Draw(capa)
    P = lambda *v: [c * S for c in v]
    ov = lambda cx_, cy_, rx, ry, col: x.ellipse(P(cx_ - rx, cy_ - ry, cx_ + rx, cy_ + ry), fill=col)
    ov(12, 12, 10, 10, "#E8710A")
    x.polygon(P(6.2, 11.5, 6.6, 5.2, 10.6, 8.4), fill="#222"); x.polygon(P(17.8, 11.5, 17.4, 5.2, 13.4, 8.4), fill="#222")
    ov(12, 13.6, 6.2, 5.6, "#222")
    x.polygon(P(7.3, 9.6, 7.5, 6.8, 9.3, 8.3), fill="#F4A259"); x.polygon(P(16.7, 9.6, 16.5, 6.8, 14.7, 8.3), fill="#F4A259")
    x.polygon(P(11.3, 15.2, 12.7, 15.2, 12, 16), fill="#F48FB1")
    for l in ((8.2, 15.6, 4.6, 15), (8.2, 16.4, 4.8, 16.9), (15.8, 15.6, 19.4, 15), (15.8, 16.4, 19.2, 16.9)):
        x.line(P(*l), fill="white", width=max(1, round(0.3 * S)))
    # Visor: barra negra con 8 luces, la del medio encendida y las vecinas apagándose
    bx, by, bw, bh = 12 - 4.6, 12.9 - 1.25, 9.2, 2.5
    x.rounded_rectangle(P(bx, by, bx + bw, by + bh), radius=bh / 3 * S, fill="#0c0c0e")
    n, gap = 8, bw * 0.012; w = (bw - gap * (n + 1)) / n
    for j in range(n):
        kk = max(0.0, 1 - abs(j - 4.5) / 2.2) * 0.9 + 0.1
        col = (round(40 + 215 * kk), round(8 + 30 * kk * kk), round(6 + 20 * kk * kk))
        a = bx + gap + j * (w + gap)
        x.rounded_rectangle(P(a, by + bh * 0.22, a + w, by + bh * 0.78), radius=w / 4 * S, fill=col)
    capa = capa.resize((round(24 * S / k), round(24 * S / k)), Image.LANCZOS)
    img.paste(capa, (round(cx - capa.width / 2), round(cy - capa.height / 2)), capa)


def portada(d, g, out):
    """Portada del video (10-dic, pedido del usuario: "ahora el mp4 antes de darle play se ve negro"): el mapa del
    resumen oscurecido y desenfocado con el recorrido, el título y los datos principales. 1920×1080 JPG."""
    W, H = 1920, 1080
    fo = next(iter(g.get("fondos", {}).values()), None)
    if fo and os.path.exists(os.path.join(d, fo["archivo"])):
        m = Image.open(os.path.join(d, fo["archivo"])).convert("RGB")
        k = max(W / m.width, H / m.height); m = m.resize((round(m.width * k), round(m.height * k)))
        ox, oy = (m.width - W) // 2, (m.height - H) // 2
        img = m.crop((ox, oy, ox + W, oy + H)).filter(ImageFilter.GaussianBlur(3))
        img = Image.blend(img, Image.new("RGB", (W, H), (12, 16, 28)), 0.55)
        # El recorrido sobre el mapa (caja = [lat_min, lon_min, lat_max, lon_max] de la imagen original)
        caja = fo.get("caja")
        if caja and g.get("rutas"):
            dr = ImageDraw.Draw(img)
            def xy(la, lo):
                x = (lo - caja[1]) / (caja[3] - caja[1]) * m.width - ox
                y = (caja[2] - la) / (caja[2] - caja[0]) * m.height - oy
                return x, y
            for r in g["rutas"]:
                pts = [xy(la, lo) for la, lo in r]
                if len(pts) > 1:
                    dr.line(pts, fill=(255, 255, 255), width=14, joint="curve")
                    dr.line(pts, fill=(255, 140, 0), width=8, joint="curve")
    else:
        img = Image.new("RGB", (W, H), (12, 16, 28))
    dr = ImageDraw.Draw(img)
    B = "/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"; N = "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"
    f = lambda t, s: ImageFont.truetype(t, s)
    img.paste(Image.blend(img.crop((0, H - 330, W, H)), Image.new("RGB", (W, 330), (0, 0, 0)), 0.75), (0, H - 330))
    gato(img, W - 300, 330, 440)
    dr.text((80, 70), "The Cat", font=f(B, 64), fill=(255, 140, 0))
    dr.text((80, H - 300), g.get("titulo", ""), font=f(B, 62), fill="white")
    datos = [g.get("resumen", "")]
    b = g.get("bateria") or {}
    if b.get("desde") is not None and b.get("hasta") is not None: datos.append(f"Batería {b['desde']:.0f} → {b['hasta']:.0f} %")
    if g.get("regen_kwh"): datos.append(f"Recuperado {str(round(g['regen_kwh'], 1)).replace('.', ',')} kWh")
    dr.text((80, H - 200), "   ·   ".join(x for x in datos if x), font=f(N, 46), fill=(220, 220, 220))
    lug = " → ".join(dict.fromkeys(l[0] for l in g.get("lugares", []) if l))
    if lug: dr.text((80, H - 120), lug, font=f(N, 40), fill=(170, 170, 170))
    img.save(out, quality=92)
    return out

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
        tapa = portada(d, json.load(open(os.path.join(d, "guion.json"))), os.path.join(tmp, "portada.jpg"))
        args, filt = [imageio_ffmpeg.get_ffmpeg_exe(), "-y", "-i", video, "-loop", "1", "-t", str(PORTADA_S), "-i", tapa], []
        for i, (src, t) in enumerate(ini):
            ms = max(0, round(t - t0))
            args += ["-i", os.path.join(d, os.path.basename(src))]
            filt.append(f"[{i + 2}:a]adelay={ms}|{ms}[a{i}]")
        filt.append("".join(f"[a{i}]" for i in range(len(ini))) + f"amix=inputs={len(ini)}:normalize=0[voz]")
        # La portada tapa los primeros segundos (carga en negro) y además va como miniatura del archivo (attached_pic)
        filt.append(f"[1:v]scale=1920:1080,format=yuv420p[tp];[0:v][tp]overlay=0:0:enable='lt(t,{PORTADA_S})'[v]")
        args += ["-i", tapa, "-filter_complex", ";".join(filt), "-map", "[v]", "-map", "[voz]", "-map", f"{len(ini) + 2}:v",
                 "-c:v:0", "libx264", "-pix_fmt:v:0", "yuv420p", "-crf", "22", "-c:v:1", "mjpeg", "-disposition:v:1", "attached_pic",
                 "-c:a", "aac", "-b:a", "160k", "-movflags", "+faststart", out]
        subprocess.run(args, check=True, capture_output=True)
    srv.shutdown()
    return out


if __name__ == "__main__":
    print(grabar(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else "visor"))
