#!/usr/bin/env python3
"""
Manda una orden firmada al Sidekick por Firebase, desde el PC (4-dic: para cuando el Moto no está a mano).
Es lo mismo que hace el Moto cuando no ve al Sidekick por Bluetooth: Fcm.pack (HMAC con la clave compartida)
y publicación en el tema de órdenes con la cuenta de servicio. Lee las claves de local.properties (no las muestra).

Uso: tools/orden_sidekick.py <orden> [arg]
  ej.: tools/orden_sidekick.py video 30        (fotos seguidas del tablero por 30 s, a Drive)
       tools/orden_sidekick.py zona l,t,r,b   (fija la zona del tablero, fracciones del sensor; "zona no" la suelta)
       tools/orden_sidekick.py camactualizar   (busca versión nueva en Drive)
       tools/orden_sidekick.py estado
La respuesta del Sidekick llega al Moto como aviso. Para comandos con respuesta: tools/consola_g100.py.
"""
import base64, hashlib, hmac, json, sys, time, urllib.parse, urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def _props():
    p = {}
    for line in (ROOT / "local.properties").read_text().splitlines():
        if "=" in line and not line.lstrip().startswith("#"):
            k, v = line.split("=", 1); p[k.strip()] = v.strip()
    return p


PROPS = _props()
SHARE = PROPS["minicat.shareKey"]


def pack(cmd, fields=None):
    """Como Fcm.pack: {"m": json, "s": HMAC-SHA256 (12 bytes en hex)}."""
    m = json.dumps({**(fields or {}), "t": cmd, "ts": int(time.time() * 1000)}, separators=(",", ":"), ensure_ascii=False)
    return m, hmac.new(base64.b64decode(SHARE), m.encode(), hashlib.sha256).digest()[:12].hex()


def topic(kind):
    """"ordenes" (lo escucha el Sidekick) o "avisos" (lo escucha el Moto)."""
    return "auto_" + hashlib.sha256((SHARE + "|fcm|" + kind).encode()).digest()[:10].hex()


_tok = None
_tok_hasta = 0


def _token():
    # 16-dic: el token dura 1 h; guardado para siempre, un proceso largo (casa/vigilancia.py) quedaba con 401 desde la 2.ª hora
    global _tok, _tok_hasta
    if _tok and time.time() < _tok_hasta: return _tok
    _tok_hasta = time.time() + 50 * 60
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import padding
    sa = json.loads(Path(PROPS["firebase.serviceAccount"]).expanduser().read_text())
    b64 = lambda b: base64.urlsafe_b64encode(b).rstrip(b"=").decode()
    now = int(time.time())
    head = b64(b'{"alg":"RS256","typ":"JWT"}')
    claims = b64(json.dumps({"iss": sa["client_email"], "scope": "https://www.googleapis.com/auth/firebase.messaging",
                             "aud": "https://oauth2.googleapis.com/token", "iat": now, "exp": now + 3600}).encode())
    key = serialization.load_pem_private_key(sa["private_key"].encode(), password=None)
    sig = key.sign(f"{head}.{claims}".encode(), padding.PKCS1v15(), hashes.SHA256())
    _tok = json.load(urllib.request.urlopen(urllib.request.Request("https://oauth2.googleapis.com/token",
        data=urllib.parse.urlencode({"grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer",
                                     "assertion": f"{head}.{claims}.{b64(sig)}"}).encode())))["access_token"]
    return _tok


def send(kind, m, s):
    body = {"message": {"topic": topic(kind), "data": {"m": m, "s": s}, "android": {"priority": "HIGH", "ttl": "900s"}}}
    urllib.request.urlopen(urllib.request.Request(
        f"https://fcm.googleapis.com/v1/projects/{PROPS['firebase.projectId']}/messages:send", data=json.dumps(body).encode(),
        headers={"Content-Type": "application/json", "Authorization": f"Bearer {_token()}"})).read()


if __name__ == "__main__":
    if len(sys.argv) < 2: sys.exit(__doc__)
    fields = {"arg": sys.argv[2]} if len(sys.argv) > 2 else {}
    fields.update(a.split("=", 1) for a in sys.argv[3:] if "=" in a)   # p. ej. zona=0.1,0.2,0.5,0.4
    send("ordenes", *pack(sys.argv[1], fields))
    print(f"orden '{sys.argv[1]}' enviada al Sidekick por Firebase" + (f" (arg {fields['arg']})" if fields else ""))
