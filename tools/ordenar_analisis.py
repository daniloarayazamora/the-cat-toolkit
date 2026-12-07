#!/usr/bin/env python3
"""Ordena en Drive ("The Cat análisis") los datos de viajes del Sidekick y del Moto (7-dic, pedido del usuario).

Una subcarpeta por viaje: "AAAA-MM-DD HH.MM Origen → Destino (km)" (origen/destino aproximados, a nivel de barrio,
desde el GPS del Moto). Lo que el Sidekick sube solo a "The Cat Toolkit" (sidekick-<tipo>-<viaje>.csv) se mueve a
la carpeta de su viaje; los de viajes falsos van a la papelera. Datos de trabajo en ~/thecat-analisis.
"""
import json, os, re, sys, zipfile, datetime as dt
sys.path.insert(0, os.path.dirname(__file__))
from drive_analisis import listar, carpeta, subir, mover, papelera

A = os.path.expanduser("~/thecat-analisis")
estado_f = os.path.join(A, "drive_estado.json")
estado = json.load(open(estado_f))
# Ids de las carpetas de Drive (fuera del repo): The Cat análisis, The Cat Toolkit (donde sube el Sidekick), Auto vigilancia
RAIZ, TOOLKIT, VIGILANCIA = estado["raiz"], estado["toolkit"], estado["vigilancia"]
def guardar(): json.dump(estado, open(estado_f, "w"), ensure_ascii=False, indent=1)

def lugar(p):
    barrio, ciudad = p or (None, None)
    if ciudad in ("Santiago",) and barrio: return barrio
    if barrio and ciudad and barrio != ciudad: return f"{barrio}, {ciudad}"
    return ciudad or barrio or "?"
def nombre(t, o, d, km):
    lo, ld = lugar(o), lugar(d)
    k = f"{km:.0f}" if km >= 1 else f"{km:.1f}".replace(".", ",")
    r = f"{lo} → {ld} ({k} km)" if lo != ld else f"{lo} (vuelta {k} km)"
    return f"{t.strftime('%Y-%m-%d %H.%M')} {r}"

def sub(nombre_c, padre=RAIZ):
    k = padre + "/" + nombre_c
    if k not in estado.get("carpetas", {}):
        estado.setdefault("carpetas", {})[k] = carpeta(nombre_c, padre); guardar()
    return estado["carpetas"][k]

def una_vez(clave, f):
    if clave in estado["hecho"]: return
    f(); estado["hecho"].append(clave); guardar(); print("✓", clave)

LIM = 34 * 1024 * 1024
def subir_carpeta(local, destino, clave, prefijo="fotos"):
    """Sube una carpeta local en zips de ≤34 MB (fotos ya comprimidas: sin volver a comprimir)."""
    fs = sorted(os.path.join(r, x) for r, _, xs in os.walk(local) for x in xs)
    grupos, g, tam = [], [], 0
    for f in fs:
        s_ = os.path.getsize(f)
        if g and tam + s_ > LIM: grupos.append(g); g, tam = [], 0
        g.append(f); tam += s_
    if g: grupos.append(g)
    tmp = os.path.join(A, "_zip_tmp"); os.makedirs(tmp, exist_ok=True)
    for i, g in enumerate(grupos, 1):
        n = f"{prefijo}_{i:02d}.zip" if len(grupos) > 1 else f"{prefijo}.zip"
        def up():
            z = os.path.join(tmp, n)
            with zipfile.ZipFile(z, "w", zipfile.ZIP_STORED) as zz:
                for f in g: zz.write(f, os.path.relpath(f, local))
            subir(z, destino, tipo="application/zip"); os.remove(z)
        una_vez(f"{clave} {n}", up)

def sidekick_otros():
    o = f"{A}/sidekick_otros"
    pr = sub("Pruebas del Sidekick (modo prueba)")
    for d in sorted(os.listdir(f"{o}/prueba")):
        # Carpetas con otro nombre (p. ej. "flechas") van tal cual
        try: nom = dt.datetime.strptime(d, "%Y%m%d_%H%M%S").strftime("%Y-%m-%d %H.%M.%S")
        except ValueError: nom = d
        subir_carpeta(f"{o}/prueba/{d}", sub(nom, pr), "prueba " + d)
    vid = sub("Videos del tablero")
    for d in sorted(os.listdir(f"{o}/videos")):
        subir_carpeta(f"{o}/videos/{d}", vid, "video " + d, prefijo="video_" + d)
    pl = sub("Sidekick - plantillas, barrido y foto de referencia")
    for x in ("plantillas", "barrido"): subir_carpeta(f"{o}/{x}", pl, "otros " + x, prefijo=x)
    una_vez("otros foto", lambda: subir(f"{o}/foto.jpg", pl, tipo="image/jpeg"))

if __name__ == "__main__" and "--sidekick-otros" in sys.argv:
    sidekick_otros(); sys.exit()
if __name__ == "__main__":
    viajes = estado["viajes"]                         # viaje del Sidekick → id de su carpeta
    moto_con_sidekick = {m for v in json.load(open(f"{A}/viajes_od.json")).values() for m in v["moto"]}
    # 1) viajes del Moto sin Sidekick
    cortos = sub("Registros cortos del Moto (menos de 0,5 km)")
    for v in json.load(open(f"{A}/moto_od.json")):
        if v["f"] in moto_con_sidekick: continue
        t = dt.datetime.fromisoformat(v["t"])
        destino = cortos if v["km"] < 0.5 else sub(nombre(t, v["o"], v["d"], v["km"]))
        una_vez("moto " + v["f"], lambda: subir(f"{A}/moto/{v['f']}", destino, tipo="text/csv"))
    # 2) lo que el Sidekick subió a The Cat Toolkit
    falsos = []
    for f in listar(TOOLKIT):
        m = re.match(r"sidekick-(.+)-(\d{8}_\d{6})\.csv$", f["nombre"])
        if not m or f.get("carpeta"): continue
        if m.group(2) in viajes: mover(f["id"], viajes[m.group(2)]); print("→", f["nombre"])
        elif not os.path.isdir(f"{A}/{m.group(2)}") and m.group(2) in estado.get("falsos", []): papelera(f["id"]); print("🗑", f["nombre"])
        else: falsos.append(f["nombre"])
    if falsos: print("sin carpeta (revisar):", falsos)
    # 3) videos del tablero que estaban en Auto vigilancia
    vid = sub("Videos del tablero")
    for f in listar(VIGILANCIA):
        if f["nombre"].startswith("video_tablero_"): mover(f["id"], vid); print("→", f["nombre"])
    # 4) carga y cámara del Moto
    mc = sub("Moto - carga, voltaje y cámara")
    for n in ("estados_carga.csv", "voltaje.csv"):
        una_vez("extra " + n, lambda: subir(f"{A}/moto_extra/{n}", mc, tipo="text/csv"))
    def cam():
        z = f"{A}/moto_extra/camara.zip"
        with zipfile.ZipFile(z, "w") as zz:
            for x in sorted(os.listdir(f"{A}/moto_extra/camara")): zz.write(f"{A}/moto_extra/camara/{x}", x)
        subir(z, mc, tipo="application/zip")
    una_vez("extra camara", cam)
