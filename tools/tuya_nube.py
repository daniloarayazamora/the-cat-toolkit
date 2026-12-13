"""Cliente mínimo de la nube de Tuya (OpenAPI). Credenciales en ~/.config/thecat/tuya_nube.json (no van al repo)."""
import hashlib, hmac, json, os, time, urllib.request

CFG = json.load(open(os.path.expanduser("~/.config/thecat/tuya_nube.json")))
BASE = f"https://openapi.tuya{CFG['region']}.com"
_tok = None

def _raw(method, path, body="", tok=None):
    t = str(int(time.time() * 1000))
    sts = method + "\n" + hashlib.sha256(body.encode()).hexdigest() + "\n\n" + path
    sign = hmac.new(CFG["secret"].encode(), (CFG["key"] + (tok or "") + t + sts).encode(), hashlib.sha256).hexdigest().upper()
    h = {"client_id": CFG["key"], "t": t, "sign_method": "HMAC-SHA256", "sign": sign}
    if tok: h["access_token"] = tok
    if body: h["Content-Type"] = "application/json"
    req = urllib.request.Request(BASE + path, data=body.encode() if body else None, headers=h, method=method)
    with urllib.request.urlopen(req, timeout=15) as r:
        return json.loads(r.read())

def req(method, path, body=None):
    global _tok
    if _tok is None: _tok = _raw("GET", "/v1.0/token?grant_type=1")["result"]["access_token"]
    return _raw(method, path, json.dumps(body, separators=(",", ":")) if body is not None else "", _tok)
