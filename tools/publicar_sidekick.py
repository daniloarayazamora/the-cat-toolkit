#!/usr/bin/env python3
"""
Publica una versión del Sidekick (G100) para que se actualice solo desde Drive (3-dic).

Sube la APK en partes de 6 MB (sidekick-apk.parte0, …) a "The Cat instaladores" por el web app (~/.config/thecat/webapp.json)
y al final sidekick-version.json; el Sidekick lo revisa cada 3 h (o con "⬇ Buscar versión nueva" en el Moto), lo baja,
revisa el sha256 y pide confirmar en su pantalla.

Uso: tools/publicar_sidekick.py [apk] ["novedades"]
"""
import base64, hashlib, json, os, re, subprocess, sys, urllib.request, glob

PARTE = 6_000_000
CARPETA = "The Cat instaladores"
apk = sys.argv[1] if len(sys.argv) > 1 else "ayudante/build/outputs/apk/debug/ayudante-debug.apk"
novedades = sys.argv[2] if len(sys.argv) > 2 else ""
conf = json.load(open(os.path.expanduser("~/.config/thecat/webapp.json")))

aapt = sorted(glob.glob(os.path.expanduser("~/Android/Sdk/build-tools/*/aapt2")))[-1]
badging = subprocess.run([aapt, "dump", "badging", apk], capture_output=True, text=True).stdout
m = re.search(r"versionCode='(\d+)' versionName='([^']*)'", badging)
code, name = int(m.group(1)), m.group(2)
data = open(apk, "rb").read()
partes = [data[i:i + PARTE] for i in range(0, len(data), PARTE)]

def subir(nombre, tipo, contenido):
    body = json.dumps({"clave": conf["clave"], "archivo": {"nombre": nombre, "carpeta": CARPETA, "tipo": tipo,
                       "base64": base64.b64encode(contenido).decode()}}).encode()
    req = urllib.request.Request(conf["url"], body, {"Content-Type": "application/json"})
    r = json.loads(urllib.request.urlopen(req, timeout=300).read())
    if "error" in r or "bytes" not in r: sys.exit(f"{nombre}: {r.get('error', 'respuesta rara')}")
    if r["bytes"] != len(contenido): sys.exit(f"{nombre}: subió {r['bytes']} de {len(contenido)} bytes")
    print(f"  {nombre}: {len(contenido):,} bytes")

print(f"Sidekick {name} (versionCode {code}), {len(data):,} bytes en {len(partes)} partes")
for i, p in enumerate(partes): subir(f"sidekick-apk.parte{i}", "application/octet-stream", p)
# El índice va al final: así el Sidekick nunca ve una versión a medio subir
subir("sidekick-version.json", "application/json", json.dumps({"versionCode": code, "versionName": name, "bytes": len(data),
      "sha256": hashlib.sha256(data).hexdigest(), "partes": len(partes), "novedades": novedades}, ensure_ascii=False).encode())
print("Listo: el Sidekick la ofrece en su próxima revisión (≤ 3 h) o con ⬇ en el Moto.")
