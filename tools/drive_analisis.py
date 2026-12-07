#!/usr/bin/env python3
"""Ordena y sube datos de análisis a Drive por el web app (~/.config/thecat/webapp.json): listar, carpeta, subir, mover.

Uso como módulo: from drive_analisis import listar, carpeta, subir, mover
"""
import base64, json, os, urllib.request
_conf = json.load(open(os.path.expanduser("~/.config/thecat/webapp.json")))

def _post(d, timeout=600):
    d = dict(d, clave=_conf["clave"])
    r = json.loads(urllib.request.urlopen(urllib.request.Request(_conf["url"], json.dumps(d).encode(),
                   {"Content-Type": "application/json"}), timeout=timeout).read())
    if "error" in r: raise RuntimeError(r["error"])
    return r

def listar(carpeta_id): return _post({"listar": {"carpetaId": carpeta_id}})["archivos"]
def carpeta(nombre, padre_id): return _post({"carpetaNueva": {"nombre": nombre, "padreId": padre_id}})["id"]
def mover(fid, carpeta_id, nombre=None):
    return _post({"mover": dict({"id": fid, "carpetaId": carpeta_id}, **({"nombre": nombre} if nombre else {}))})
def subir(ruta, carpeta_id, nombre=None, tipo="application/octet-stream"):
    """Hasta ~36 MB por archivo (límite del web app)."""
    data = open(ruta, "rb").read(); nombre = nombre or os.path.basename(ruta)
    r = _post({"archivo": {"nombre": nombre, "carpetaId": carpeta_id, "tipo": tipo, "base64": base64.b64encode(data).decode()}})
    if r.get("bytes") != len(data): raise RuntimeError(f"{nombre}: subió {r.get('bytes')} de {len(data)}")
    return r["id"]
def papelera(fid): return _post({"papelera": {"id": fid}})
