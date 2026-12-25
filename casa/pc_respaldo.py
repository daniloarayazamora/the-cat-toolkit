#!/usr/bin/env python3
"""
El teléfono de la casa reemplaza al PC cuando está apagado (25-dic, pedido del usuario).

Cada minuto mira si el PC contesta (su escucha, puerto 8344; la IP la deja tools/casa_respaldo.py en ~/casa/pc.json).
Si lleva 10 min sin contestar:
  - levanta aquí la misma escucha (tools/escucha.py, mismo certificado y llave: el Moto le habla igual, ver Pc.kt) para
    las preguntas y los resúmenes en la tele;
  - corre el copiloto cada 5 min (THECAT_CASA=1): baja los viajes del Sidekick y del Moto (por adb o por Drive) y escribe
    las notas con Claude, si hay llave; si no, quedan para el PC;
  - cada 30 min, las cartolas de los bancos (tools/cartolas_bancos.py, como thecat-espejo.timer del PC).
Cuando el PC vuelve, apaga su escucha y el PC recoge lo hecho (casa_respaldo.py traer).
Deja el estado en ~/casa/pc_estado.json (lo informa enchufes_casa.py a Domótica). Lo corre servicio_pc.sh.
"""
import json, os, signal, socket, subprocess, sys, time

HOME = os.path.expanduser("~")
TOOLS = os.path.join(HOME, "autoinfo/tools")
ESTADO = os.path.join(HOME, "casa/pc_estado.json")
LOG = os.path.join(HOME, "casa/pc_respaldo.log")
AUSENTE_S, COPILOTO_S, CARTOLAS_S = 600, 300, 1800


def log(m):
    with open(LOG, "a") as f: f.write(time.strftime("%d/%m %H:%M:%S ") + m + "\n")


def pc_vivo():
    try: c = json.load(open(os.path.join(HOME, "casa/pc.json")))
    except Exception: return False
    try:
        with socket.create_connection((c["ip"], c.get("puerto", 8344)), timeout=4): return True
    except OSError: return False


def guardar(e):
    json.dump(e, open(ESTADO + ".tmp", "w")); os.replace(ESTADO + ".tmp", ESTADO)


def main():
    visto = time.time(); escucha = copiloto = cartolas = None; ultimo_cop = ultimo_car = 0; activo = False
    env = dict(os.environ, THECAT_CASA="1")
    subprocess.run(["pkill", "-f", "autoinfo/tools/escucha.py"])    # la de una vuelta anterior (tendría el puerto tomado)
    log("inicio")
    while True:
        ahora = time.time()
        if pc_vivo(): visto = ahora
        falta = ahora - visto >= AUSENTE_S
        if falta and not activo:
            activo = True; log("el PC no contesta hace 10 min: la casa toma la escucha y el copiloto")
        if not falta and activo:
            activo = False; log("volvió el PC: la casa le devuelve la escucha y el copiloto")
            if escucha and escucha.poll() is None: escucha.terminate()
            escucha = None
        if activo:
            if escucha is None or escucha.poll() is not None:
                escucha = subprocess.Popen([sys.executable, os.path.join(TOOLS, "escucha.py")], cwd=TOOLS, env=env,
                                           stdout=open(os.path.join(HOME, "casa/escucha.out"), "a"), stderr=subprocess.STDOUT)
            if (copiloto is None or copiloto.poll() is not None) and ahora - ultimo_cop >= COPILOTO_S:
                ultimo_cop = ahora
                copiloto = subprocess.Popen(["nice", sys.executable, os.path.join(TOOLS, "copiloto.py")], cwd=TOOLS, env=env,
                                            stdout=open(os.path.join(HOME, "casa/copiloto.out"), "a"), stderr=subprocess.STDOUT)
            if (cartolas is None or cartolas.poll() is not None) and ahora - ultimo_car >= CARTOLAS_S:
                ultimo_car = ahora
                cartolas = subprocess.Popen(["nice", sys.executable, os.path.join(TOOLS, "cartolas_bancos.py")], cwd=TOOLS, env=env,
                                            stdout=open(os.path.join(HOME, "casa/cartolas.out"), "a"), stderr=subprocess.STDOUT)
        guardar({"pc": "apagado" if activo else "ok", "visto": int(visto), "t": int(ahora)})
        time.sleep(60)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, lambda *a: sys.exit(0))
    main()
