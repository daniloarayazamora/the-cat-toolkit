#!/usr/bin/env python3
"""
Manda una orden firmada al Sidekick por Firebase, desde el PC (4-dic: para cuando el Moto no está a mano).
Es lo mismo que hace el Moto cuando no ve al Sidekick por Bluetooth: Fcm.pack (HMAC con la clave compartida)
y publicación en el tema de órdenes con la cuenta de servicio. Lee las claves de local.properties (no las muestra).

Uso: tools/orden_sidekick.py <orden> [arg]
  ej.: tools/orden_sidekick.py video 30        (fotos seguidas del tablero por 30 s, a Drive)
       tools/orden_sidekick.py camactualizar   (busca versión nueva en Drive)
       tools/orden_sidekick.py estado
La respuesta del Sidekick llega al Moto como aviso.
"""
import base64, hashlib, hmac, json, sys, time, urllib.parse, urllib.request
from pathlib import Path

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding

ROOT = Path(__file__).resolve().parent.parent
props = {}
for line in (ROOT / "local.properties").read_text().splitlines():
    if "=" in line and not line.lstrip().startswith("#"):
        k, v = line.split("=", 1); props[k.strip()] = v.strip()

if len(sys.argv) < 2: sys.exit(__doc__)
cmd = sys.argv[1]
fields = {"arg": sys.argv[2]} if len(sys.argv) > 2 else {}

share = props["minicat.shareKey"]
sa = json.loads(Path(props["firebase.serviceAccount"]).expanduser().read_text())
project = props["firebase.projectId"]

# Mensaje firmado como Fcm.pack: {"m": json, "s": HMAC-SHA256 (12 bytes en hex)}
m = json.dumps({**fields, "t": cmd, "ts": int(time.time() * 1000)}, separators=(",", ":"), ensure_ascii=False)
s = hmac.new(base64.b64decode(share), m.encode(), hashlib.sha256).digest()[:12].hex()
topic = "auto_" + hashlib.sha256((share + "|fcm|ordenes").encode()).digest()[:10].hex()

# Token OAuth de la cuenta de servicio (JWT RS256)
def b64(b): return base64.urlsafe_b64encode(b).rstrip(b"=").decode()
now = int(time.time())
head = b64(b'{"alg":"RS256","typ":"JWT"}')
claims = b64(json.dumps({"iss": sa["client_email"], "scope": "https://www.googleapis.com/auth/firebase.messaging",
                         "aud": "https://oauth2.googleapis.com/token", "iat": now, "exp": now + 3600}).encode())
key = serialization.load_pem_private_key(sa["private_key"].encode(), password=None)
sig = key.sign(f"{head}.{claims}".encode(), padding.PKCS1v15(), hashes.SHA256())
jwt = f"{head}.{claims}.{b64(sig)}"
tok = json.load(urllib.request.urlopen(urllib.request.Request("https://oauth2.googleapis.com/token",
    data=urllib.parse.urlencode({"grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer", "assertion": jwt}).encode())))["access_token"]

body = {"message": {"topic": topic, "data": {"m": m, "s": s}, "android": {"priority": "HIGH", "ttl": "900s"}}}
req = urllib.request.Request(f"https://fcm.googleapis.com/v1/projects/{project}/messages:send", data=json.dumps(body).encode(),
                             headers={"Content-Type": "application/json", "Authorization": f"Bearer {tok}"})
urllib.request.urlopen(req).read()
print(f"orden '{cmd}' enviada al Sidekick por Firebase" + (f" (arg {fields['arg']})" if fields else ""))
