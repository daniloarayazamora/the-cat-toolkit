#!/usr/bin/env python3
"""Espejo de Drive en el PC: copia a ~/Drive lo que The Cat guarda en Drive (la carpeta de la planilla —Boletas, Banco/
Cartolas…— y "The Cat análisis"). Solo baja lo nuevo o cambiado; no borra nada del PC. Va por el web app de la
planilla (~/.config/thecat/webapp.json), que solo entrega archivos de esas carpetas. Las planillas de Google se bajan
como .xlsx. Archivos de más de 30 MB se saltan (límite del web app).

Uso: python3 tools/drive_espejo.py [--solo Banco] [-v]
Corre solo cada 30 min con el temporizador de systemd del usuario (thecat-espejo.timer).
"""
import base64, concurrent.futures as cf, json, os, sys, time
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from drive_analisis import _post as _post1, listar as _listar1


def _reintentos(f, *a, **k):
    for i in range(4):                                    # Google a veces responde 500 un rato
        try:
            return f(*a, **k)
        except Exception:
            if i == 3:
                raise
            time.sleep(15 * (i + 1))


def _post(*a, **k): return _reintentos(_post1, *a, **k)
def listar(*a, **k): return _reintentos(_listar1, *a, **k)

DESTINO = os.path.expanduser('~/Drive')
ESTADO = os.path.expanduser('~/.cache/thecat/espejo.json')
MAX = 30 * 1024 * 1024
GOOGLE = {'application/vnd.google-apps.spreadsheet': '.xlsx', 'application/vnd.google-apps.document': '.pdf'}


def recorrer(cid, ruta, out, solo=None):
    for a in listar(cid):
        if a.get('carpeta'):
            if solo and ruta == '' and a['nombre'] != solo:
                continue
            recorrer(a['id'], os.path.join(ruta, a['nombre']), out)
        elif not (solo and ruta == ''):
            out.append(dict(a, ruta=ruta))


def bajar(a, destino):
    r = _post({'bajar': {'id': a['id']}}, timeout=900)
    os.makedirs(os.path.dirname(destino), exist_ok=True)
    tmp = destino + '.parte'
    with open(tmp, 'wb') as f:
        f.write(base64.b64decode(r['base64']))
    os.replace(tmp, destino)
    if a.get('mod'):
        os.utime(destino, (a['mod'] / 1000, a['mod'] / 1000))


def main():
    solo = sys.argv[sys.argv.index('--solo') + 1] if '--solo' in sys.argv else None
    raiz = _post({'raiz': True})
    estado = json.load(open(ESTADO)) if os.path.exists(ESTADO) else {}
    archivos = []
    recorrer(raiz['planilla'], '', archivos, solo)
    base = {id(a): 'The Cat Toolkit' for a in archivos}
    if raiz.get('analisis') and not solo:
        n = len(archivos)
        recorrer(raiz['analisis'], '', archivos)
        base.update({id(a): 'The Cat análisis' for a in archivos[n:]})
    tareas, grandes, vistos = [], [], set()
    for a in archivos:
        nombre = a['nombre'] + GOOGLE.get(a.get('tipo'), '')
        destino = os.path.join(DESTINO, base[id(a)], a['ruta'], nombre)
        if destino in vistos:                                  # mismo nombre dos veces en la carpeta
            destino = os.path.splitext(destino)[0] + f" ({a['id'][:6]})" + os.path.splitext(destino)[1]
        vistos.add(destino)
        firma = f"{a.get('bytes')}|{a.get('mod')}"
        if estado.get(a['id']) == firma and os.path.exists(destino):
            continue
        if (a.get('bytes') or 0) > MAX:
            grandes.append(destino); continue
        tareas.append((a, destino, firma))
    hechos, errores = 0, []
    with cf.ThreadPoolExecutor(4) as ex:
        fut = {ex.submit(bajar, a, d): (a, d, f) for a, d, f in tareas}
        for x in cf.as_completed(fut):
            a, d, f = fut[x]
            try:
                x.result(); estado[a['id']] = f; hechos += 1
                if '-v' in sys.argv: print('↓', os.path.relpath(d, DESTINO))
            except Exception as e:
                errores.append(f'{os.path.relpath(d, DESTINO)}: {e}')
    os.makedirs(os.path.dirname(ESTADO), exist_ok=True)
    json.dump(estado, open(ESTADO, 'w'))
    print(time.strftime('%d/%m %H:%M'), f'espejo: {len(archivos)} archivos en Drive, {hechos} bajados, {len(grandes)} grandes saltados, {len(errores)} errores')
    for e in errores[:10]:
        print('  ', e)


if __name__ == '__main__':
    main()
