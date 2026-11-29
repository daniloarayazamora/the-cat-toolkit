"""
Lectura y control LOCAL del cargador Tuya "EV Charger" GD4301 (sin la nube).

Uso:
  ./venv/bin/python cargador.py estado            muestra el estado actual
  ./venv/bin/python cargador.py monitor [seg]     registra en monitor.csv cada N s (por defecto 30) hasta Ctrl+C
  ./venv/bin/python cargador.py voltaje [V]       voltaje/corriente/potencia en vivo (mientras carga), guarda voltaje.csv y
                                                  DETIENE la carga si el voltaje baja V volts de golpe (por defecto 4) o queda bajo 190 V
  ./venv/bin/python cargador.py corriente 8       fija la corriente de carga: 6, 8, 10, 13 o 16 A
  ./venv/bin/python cargador.py iniciar | detener inicia o detiene la carga
"""
import csv
import json
import sys
import time
from datetime import datetime
from pathlib import Path

import tinytuya

HERE = Path(__file__).parent
DEV = json.loads((HERE / "devices.json").read_text())[0]

# Datos (DPs) del cargador: número → (nombre, divisor, unidad)
DPS = {
    "1": ("energia_total_kwh", 100, "kWh"),
    "3": ("estado", None, ""),
    "4": ("corriente_fijada_a", 1, "A"),
    "5": ("potencia_fase_kw", 1, "kW"),   # este equipo la entrega en kW enteros (la ficha dice milésimas)
    "9": ("potencia_total_kw", 1, "kW"),
    "10": ("dp10_sin_documentar", None, ""),
    "14": ("modo", None, ""),
    "18": ("encendido", None, ""),
    "23": ("version_firmware", None, ""),
    "24": ("temperatura_c", 1, "°C"),
    "25": ("energia_sesion_kwh", 100, "kWh"),
    "27": ("conexion", None, ""),
}
ESTADOS = {
    "charger_free": "libre (sin auto)", "charger_insert": "auto conectado", "charger_free_fault": "libre con falla",
    "charger_wait": "esperando", "charger_charging": "CARGANDO", "charger_pause": "en pausa",
    "charger_end": "carga terminada", "charger_fault": "FALLA",
}


def device():
    d = tinytuya.Device(DEV["id"], DEV["ip"], DEV["key"], version=float(DEV["version"]))
    d.set_socketTimeout(5)
    return d


def read():
    st = device().status()
    if "dps" not in st:
        raise RuntimeError(f"el cargador no respondió: {st}")
    out = {}
    for dp, v in st["dps"].items():
        name, div, _ = DPS.get(dp, (f"dp{dp}", None, ""))
        out[name] = round(v / div, 3) if div and isinstance(v, (int, float)) else v
    return out


def show():
    for k, v in read().items():
        extra = f"  ({ESTADOS.get(v, '')})" if k == "estado" else ""
        print(f"  {k:22} {v}{extra}")


def monitor(every: int):
    path = HERE / "monitor.csv"
    new = not path.exists()
    with path.open("a", newline="") as f:
        w = None
        print(f"Registrando en {path} cada {every} s (Ctrl+C para terminar)")
        while True:
            try:
                row = {"hora": datetime.now().isoformat(timespec="seconds"), **read()}
                if w is None:
                    w = csv.DictWriter(f, fieldnames=list(row.keys()), extrasaction="ignore")
                    if new:
                        w.writeheader()
                w.writerow(row)
                f.flush()
                print(row["hora"], row.get("estado"), row.get("potencia_total_kw"), "kW", row.get("energia_sesion_kwh"), "kWh")
            except Exception as e:  # el Wi-Fi puede fallar a ratos: se sigue intentando
                print("error:", e)
            time.sleep(every)


def phase_a(b64):
    """DP 6: 2 bytes V×10, 3 bytes mA, 3 bytes W."""
    import base64
    b = base64.b64decode(b64)
    if len(b) < 8:
        return None
    return int.from_bytes(b[0:2], "big") / 10, int.from_bytes(b[2:5], "big") / 1000, int.from_bytes(b[5:8], "big")


def _median(v):
    return sorted(v)[len(v) // 2] if v else None


def voltage(drop_volts: float, min_volts: float = 190.0):
    """
    Muestra el voltaje en vivo y DETIENE LA CARGA si el voltaje baja de golpe [drop_volts] respecto
    al nivel de los 8–90 s anteriores, o queda bajo [min_volts]. No la reanuda sola: usa 'iniciar'.
    """
    d = device()
    d.set_socketPersistent(True)
    path = HERE / "voltaje.csv"
    new = not path.exists()
    samples = []          # (tiempo, voltios)
    stopped = False
    last_p = None         # el equipo solo envía el voltaje cuando cambia: entre envíos vale el último
    with path.open("a") as f:
        if new:
            f.write("hora,voltios,amperes,watts,estado,accion\n")
        print(f"Escuchando (Ctrl+C para terminar). Se detiene la carga si el voltaje baja {drop_volts:g} V de golpe "
              f"o queda bajo {min_volts:g} V.\nEl voltaje solo llega mientras carga; la protección empieza tras ~10 s de lecturas.")
        last_req, state = 0, "?"
        try:                      # el estado (DP3) solo llega cuando cambia: se pide al partir
            st = d.status()
            state = (st.get("dps") or {}).get("3", "?")
            print("Estado inicial:", state, "" if state != "?" else f"(respuesta: {st})")
        except Exception as e:
            print("No se pudo leer el estado inicial:", e)
        last_seen, last_note = time.time(), time.time()
        while True:
            if time.time() - last_note > 30:    # señal de vida si no llegan datos
                quiet = int(time.time() - last_seen)
                print(f"{datetime.now():%H:%M:%S}  … sin mensajes del cargador hace {quiet} s" if quiet > 30
                      else f"{datetime.now():%H:%M:%S}  … conectado, sin voltaje nuevo (estado {state}, último {last_p[0] if last_p else '—'} V)")
                last_note = time.time()
            if time.time() - last_req > 3:
                d.updatedps([3, 6]); last_req = time.time()
            msg = d.receive()
            dps = (msg or {}).get("dps") or {}
            if msg and "Error" not in msg:
                last_seen = time.time()
            elif msg:
                print("Respuesta con error:", msg)
            state = dps.get("3", state)
            if dps.get("10"):
                print("FALLA (bits):", bin(dps["10"]))
            pushed = "6" in dps and (p := phase_a(dps["6"])) and p[0] > 100
            if pushed:
                last_p = p
            elif last_p is not None and (state == "charger_charging" or last_p[1] >= 1.0):
                p = last_p          # sin cambios: se repite el último valor para que la ventana de tiempo avance
            else:
                p = None
            if p:
                now = time.time()
                samples.append((now, p[0]))
                samples[:] = [s for s in samples if now - s[0] <= 90]
                recent = _median([v for t, v in samples if now - t <= 4])
                base = _median([v for t, v in samples if 8 <= now - t <= 90])
                action = ""
                charging = state == "charger_charging" or p[1] >= 1.0   # si pasa corriente, está cargando
                if not stopped and charging and recent is not None:
                    reason = None
                    if recent < min_volts:
                        reason = f"voltaje bajo ({recent:.1f} V)"
                    elif base is not None and base - recent >= drop_volts:
                        reason = f"bajón {base:.1f} → {recent:.1f} V"
                    if reason:
                        d.set_value(18, False)
                        stopped = True
                        action = "CARGA DETENIDA: " + reason
                hora = datetime.now().strftime("%H:%M:%S")
                ref = f"  (nivel previo {base:.1f} V)" if base else ""
                if pushed or action:
                    print(f"{hora}  {p[0]:6.1f} V  {p[1]:6.2f} A  {p[2]:5d} W  {state}{ref}  {action}")
                if action:
                    print("\n*** " + action + " ***  Para reanudar: ./venv/bin/python cargador.py iniciar\n")
                if pushed or action:
                    f.write(f"{datetime.now().isoformat(timespec='seconds')},{p[0]},{p[1]},{p[2]},{state},{action}\n"); f.flush()
            if msg is None:
                d.heartbeat()


if __name__ == "__main__":
    cmd = sys.argv[1] if len(sys.argv) > 1 else "estado"
    if cmd == "estado":
        show()
    elif cmd == "monitor":
        monitor(int(sys.argv[2]) if len(sys.argv) > 2 else 30)
    elif cmd == "voltaje":
        voltage(float(sys.argv[2]) if len(sys.argv) > 2 else 4.0)
    elif cmd == "corriente":
        a = int(sys.argv[2])
        if a not in (6, 8, 10, 13, 16):   # probado: el equipo solo acepta esos valores (los intermedios los baja al escalón anterior)
            sys.exit("Valores permitidos: 6, 8, 10, 13 o 16 A")
        print(device().set_value(4, a))
    elif cmd in ("iniciar", "detener"):
        print(device().set_value(18, cmd == "iniciar"))
    else:
        print(__doc__)
