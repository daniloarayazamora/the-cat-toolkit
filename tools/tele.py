#!/usr/bin/env python3
"""
La tele LG (webOS) por la red local: enlazarse una vez (la tele pregunta), y después mostrar un aviso o abrir una
página en su navegador (el resumen del día animado que sirve el PC). Protocolo "SSAP" de LG por websocket, puerto 3000.

  TELE_IP=… tele.py enlazar  # la tele muestra "¿Permitir?": acéptalo con el control
  tele.py aviso "texto"      # globito en la esquina de la tele
  tele.py abrir URL          # abre URL en el navegador de la tele
  tele.py apagar / prender   # prender = Wake-on-LAN (MAC en tele.json; la tele con "Encender mediante Wi-Fi")

La IP y la llave del enlace quedan en ~/.config/thecat/tele.json (fuera del repo).
Requiere websocket-client (en ~/.local/share/thecat-venv).
"""
import json, os, sys

CONF = os.path.expanduser("~/.config/thecat/tele.json")

PERMISOS = ["LAUNCH", "LAUNCH_WEBAPP", "APP_TO_APP", "CLOSE", "TEST_OPEN", "TEST_PROTECTED", "CONTROL_AUDIO",
            "CONTROL_DISPLAY", "CONTROL_INPUT_TEXT", "CONTROL_POWER", "READ_INSTALLED_APPS", "READ_CURRENT_CHANNEL",
            "READ_RUNNING_APPS", "READ_TV_CURRENT_TIME", "READ_POWER_STATE", "WRITE_NOTIFICATION_TOAST", "READ_NETWORK_STATE",
            "READ_APP_STATUS", "READ_INPUT_DEVICE_LIST", "CONTROL_MOUSE_AND_KEYBOARD", "CONTROL_TV_SCREEN"]


def conf():
    return json.load(open(CONF)) if os.path.exists(CONF) else {}


def conectar(espera_enlace=60):
    import websocket  # aquí: "prender" (WOL) no lo necesita y corre también en el teléfono de la casa
    c = conf()
    ip = c.get("ip") or os.environ.get("TELE_IP") or sys.exit("Falta la IP de la tele: TELE_IP=… tele.py enlazar")
    import ssl
    try: ws = websocket.create_connection(f"wss://{ip}:3001", timeout=espera_enlace, sslopt={"cert_reqs": ssl.CERT_NONE, "check_hostname": False}, suppress_origin=True)
    except Exception: ws = websocket.create_connection(f"ws://{ip}:3000", timeout=espera_enlace, suppress_origin=True)
    reg = {"type": "register", "id": "reg0", "payload": {
        "forcePairing": False, "pairingType": "PROMPT",
        "manifest": {"manifestVersion": 1, "appVersion": "1.0", "permissions": PERMISOS,
                     "signed": {"appId": "cl.faith.thecat", "vendorId": "thecat", "created": "20261208",
                                "localizedAppNames": {"": "The Cat"}, "localizedVendorNames": {"": "The Cat"},
                                "permissions": PERMISOS, "serial": "thecat-1"}, "signatures": [{"signatureVersion": 1, "signature": "-"}]}}}
    if c.get("llave"): reg["payload"]["client-key"] = c["llave"]
    ws.send(json.dumps(reg))
    while True:
        r = json.loads(ws.recv())
        if r.get("type") == "registered":
            llave = r["payload"]["client-key"]
            if llave != c.get("llave"):
                c.update(ip=ip, llave=llave)
                os.makedirs(os.path.dirname(CONF), exist_ok=True)
                json.dump(c, open(CONF, "w")); os.chmod(CONF, 0o600)
            return ws
        if r.get("type") == "error": raise RuntimeError(r.get("error"))
        # "response" con pairingType PROMPT: la tele está preguntando; se sigue esperando


def pedir(ws, uri, payload=None):
    ws.send(json.dumps({"type": "request", "id": "q1", "uri": uri, "payload": payload or {}}))
    while True:
        r = json.loads(ws.recv())
        if r.get("id") == "q1": return r


def prender():
    """Wake-on-LAN (la tele debe tener "Encender mediante Wi-Fi"): paquete mágico a la MAC guardada en tele.json."""
    import socket
    mac = json.load(open(CONF)).get("mac") or sys.exit("Falta la MAC de la tele en tele.json")
    pkt = b"\xff" * 6 + bytes.fromhex(mac.replace(":", "")) * 16
    ip = conf().get("ip")
    # Broadcast general y de la subred, y directo a la IP de la tele; puertos 9 y 7 (en reposo profundo una sola
    # ráfaga a veces no la despierta)
    destinos = ["255.255.255.255"] + ([ip.rsplit(".", 1)[0] + ".255", ip] if ip else [])
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    for _ in range(3):
        for d in destinos:
            for puerto in (9, 7):
                try: s.sendto(pkt, (d, puerto))
                except OSError: pass
    s.close()


if __name__ == "__main__":
    accion = sys.argv[1] if len(sys.argv) > 1 else "enlazar"
    if accion == "prender": prender(); print("paquete enviado"); sys.exit()
    ws = conectar()
    if accion == "apagar": print(pedir(ws, "ssap://system/turnOff"))
    elif accion == "aviso": print(pedir(ws, "ssap://system.notifications/createToast", {"message": sys.argv[2]}))
    elif accion == "abrir": print(pedir(ws, "ssap://system.launcher/open", {"target": sys.argv[2]}))
    else: print("enlazada")
    ws.close()
