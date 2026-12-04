#!/usr/bin/env python3
"""
Publica una versión de Mini Cat for Charge (3-dic).

1. Sube la APK cifrada con la clave del % compartido (AES-256-GCM, mismo formato que minicat_estado.json) como
   "minicat-actualizacion.json" en "The Cat instaladores", compartida por enlace (sin la clave no se puede leer). Al
   reemplazarla mantiene el mismo archivo, así que el enlace sirve para todas las versiones.
2. Reemplaza la APK privada de siempre (minicat.apkId: la que se abre en Drive) con la nueva, para quien instala a mano.
3. Escribe minicat/version.json con la versión, las novedades y el id del archivo cifrado (cifrado también: el
   repositorio es público). Mini Cat lo revisa cada 1 h y avisa con "¿Actualizar?" Sí / No.
   Falta después: commit + push de minicat/version.json.

Uso: tools/publicar_minicat.py [apk] ["novedades"]
"""
import base64, glob, json, os, re, subprocess, sys, urllib.request
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

apk = sys.argv[1] if len(sys.argv) > 1 else "minicat/build/outputs/apk/debug/minicat-debug.apk"
novedades = sys.argv[2] if len(sys.argv) > 2 else ""
conf = json.load(open(os.path.expanduser("~/.config/thecat/webapp.json")))
props = dict(l.strip().split("=", 1) for l in open("local.properties") if "=" in l and not l.startswith("#"))
key = base64.b64decode(props["minicat.shareKey"])

aapt = sorted(glob.glob(os.path.expanduser("~/Android/Sdk/build-tools/*/aapt2")))[-1]
badging = subprocess.run([aapt, "dump", "badging", apk], capture_output=True, text=True).stdout
m = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']*)'", badging)
pkg, code, name = m.group(1), int(m.group(2)), m.group(3)
if pkg != "cl.faith.thecat.minicat": sys.exit(f"{apk} no es Mini Cat ({pkg})")
data = open(apk, "rb").read()

def cifrar(b: bytes) -> str:
    iv = os.urandom(12)
    return json.dumps({"v": 2, "iv": base64.b64encode(iv).decode(), "datos": base64.b64encode(AESGCM(key).encrypt(iv, b, None)).decode()})

def subir(archivo: dict, largo: int) -> dict:
    archivo["base64"] = base64.b64encode(archivo.pop("contenido")).decode()
    body = json.dumps({"clave": conf["clave"], "archivo": archivo}).encode()
    r = json.loads(urllib.request.urlopen(urllib.request.Request(conf["url"], body, {"Content-Type": "application/json"}), timeout=300).read())
    if "error" in r or r.get("bytes") != largo: sys.exit(f"subida: {r.get('error', r)}")
    return r

print(f"Mini Cat {name} (versionCode {code}), {len(data):,} bytes")
cif = cifrar(data).encode()
r = subir({"nombre": "minicat-actualizacion.json", "carpeta": "The Cat instaladores", "tipo": "application/json",
           "publico": True, "contenido": cif}, len(cif))
print(f"  cifrada y compartida por enlace: {len(cif):,} bytes")
if props.get("minicat.apkId"):
    subir({"id": props["minicat.apkId"], "tipo": "application/vnd.android.package-archive", "contenido": data}, len(data))
    print("  APK privada de siempre reemplazada")
json.dump({"versionCode": code, "versionName": name, "novedades": novedades, "apk": cifrar(r["id"].encode())},
          open("minicat/version.json", "w"), ensure_ascii=False, indent=2)
open("minicat/version.json", "a").write("\n")
print("minicat/version.json listo: falta commit + push")
