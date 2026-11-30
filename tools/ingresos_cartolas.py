#!/usr/bin/env python3
"""Ingresos del auto desde las cartolas de BancoEstado (PDF con clave) → pestaña Ingresos de la planilla.

El script de Google (google_apps_script/boletas.gs) guarda cada cartola que llega por correo, sin abrir, en Drive
(Banco/Cartolas). Este programa, en el computador:
  1. baja las cartolas nuevas (por la web app del script) a ~/Documentos/Banco/cifradas/,
  2. las abre con la clave guardada en ~/.config/thecat/cartola.pass (no sale del computador),
  3. guarda una copia sin clave en ~/Documentos/Banco/ y busca los pagos de las apps:
       Uber = "ABONO CONVENIO BANCO DE CHILE", DiDi = "ABONO CONVENIO DLOCAL CHILE DIDI",
  4. sube la lista completa a la pestaña Ingresos (la reemplaza).

Configuración (fuera del repositorio): ~/.config/thecat/webapp.json = {"url": "https://script.google.com/…/exec", "clave": "…"}
Uso: python3 tools/ingresos_cartolas.py        (para que corra solo: crontab -e → 0 7 * * * python3 …)
"""
import base64, json, os, re, subprocess, sys, urllib.parse, urllib.request
from datetime import datetime

CONF = os.path.expanduser('~/.config/thecat')
BANCO = os.path.expanduser('~/Documentos/Banco')
CIFRADAS = os.path.join(BANCO, 'cifradas')
APPS = [('Uber', 'ABONO CONVENIO BANCO DE CHILE'), ('DiDi', 'DIDI')]
LINEA = re.compile(r'\s*(\d{5,})\s+(.+?)\s{2,}(\d{3}|[A-Z][A-Z. ]+?)\s{2,}([\d.]+)\s+([\d.]+)\s+(\d{2}/\d{2}/\d{4})\s+(-?[\d.]+)\s*$')


def llamar(conf, params=None, datos=None):
    url = conf['url'] + ('?' + urllib.parse.urlencode(params) if params else '')
    req = urllib.request.Request(url, data=json.dumps(datos).encode() if datos else None,
                                 headers={'Content-Type': 'application/json'} if datos else {})
    with urllib.request.urlopen(req, timeout=300) as r:
        return json.loads(r.read().decode())


def texto(pdf, clave):
    r = subprocess.run(['pdftotext', '-layout', '-upw', clave, pdf, '-'], capture_output=True, text=True)
    return r.stdout if r.returncode == 0 else None


def main():
    conf = json.load(open(os.path.join(CONF, 'webapp.json')))
    clave = open(os.path.join(CONF, 'cartola.pass')).read().strip()
    os.makedirs(CIFRADAS, exist_ok=True)

    lista = llamar(conf, {'clave': conf['clave'], 'accion': 'cartolas'}).get('cartolas', [])
    nuevas = 0
    for c in lista:
        destino = os.path.join(CIFRADAS, c['nombre'])
        if os.path.exists(destino):
            continue
        r = llamar(conf, {'clave': conf['clave'], 'accion': 'cartola', 'id': c['id']})
        open(destino, 'wb').write(base64.b64decode(r['pdf']))
        nuevas += 1

    pagos = {}
    for nombre in sorted(os.listdir(CIFRADAS)):
        pdf = os.path.join(CIFRADAS, nombre)
        t = texto(pdf, clave)
        if not t:
            print('no se pudo abrir', nombre, file=sys.stderr)
            continue
        # Copia sin clave, con el período en el nombre
        fechas = re.findall(r'\d{2}/\d{2}/\d{4}', (re.search(r'DESDE\s+HASTA.*\n(.*)', t) or [None, ''])[1])
        if len(fechas) >= 2:
            per = '_'.join(datetime.strptime(f, '%d/%m/%Y').strftime('%Y-%m-%d') for f in fechas[-2:])
            abierta = os.path.join(BANCO, f'Cartola CuentaRUT {per}.pdf')
            if not os.path.exists(abierta):
                subprocess.run(['pdftocairo', '-pdf', '-upw', clave, pdf, abierta], capture_output=True)
        for linea in t.splitlines():
            m = LINEA.match(linea)
            if not m:
                continue
            doc, desc, _, cargo, abono, fecha, _ = m.groups()
            monto = int(abono.replace('.', ''))
            app = next((a for a, clave_app in APPS if clave_app in desc), None)
            if app and monto > 0:
                f = datetime.strptime(fecha, '%d/%m/%Y').strftime('%Y-%m-%d 12:00')
                pagos[(doc, f, monto)] = [f, app, monto, desc.strip(), doc]

    filas = sorted(pagos.values())
    r = llamar(conf, datos={'clave': conf['clave'], 'ingresos': filas})
    total = sum(f[2] for f in filas)
    print(f'cartolas: {len(lista)} ({nuevas} nuevas) · pagos de apps: {len(filas)} · total ${total:,}'.replace(',', '.'), '·', r)


if __name__ == '__main__':
    main()
