#!/usr/bin/env python3
"""Movimientos del auto en las cartolas de todos los bancos (las guarda el script de la planilla en Drive, Banco/Cartolas).

1. Trae a ~/Drive/The Cat Toolkit/Banco las cartolas nuevas (drive_espejo.py --solo Banco).
2. Abre cada PDF con su clave (variantes del RUT, que está en ~/.config/thecat/rut; nunca en el código):
   4 últimos dígitos sin verificador (BancoEstado, Internacional, Tapp, Lider Bci), RUT sin verificador (MACH,
   Copec Pay, Cencosud Scotiabank) o RUT con verificador (Falabella). Los PDF quedan cerrados: solo se lee el texto.
3. Busca los movimientos que tienen que ver con el auto y los manda a la planilla:
   - pestaña "Movimientos auto": todo lo encontrado, con la categoría y una nota para revisar;
   - pestaña Estacionamientos: los pagados con tarjeta (los que ya llegaron por correo no se repiten).

Uso: python3 tools/cartolas_bancos.py [--no-subir] [-v]
"""
import glob, json, os, re, subprocess, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from drive_analisis import _post

CARPETA = os.path.expanduser('~/Drive/The Cat Toolkit/Banco/Cartolas')

# (categoría, patrón, nota). Lo que calza con "fuera" no se toma.
CATEGORIAS = [
    ('Estacionamiento', r'PARKING|PARKEN|ESTACIONAM|PARQU[IÍ]METR|PARQUEADERO|\bPARK\b|\bP MARINA', 'en la pestaña Estacionamientos'),
    ('Crédito', r'SANTANDER CONSUMER', 'cuota del crédito del auto (se resta del neto)'),
    ('Revisar', r'PJ ONECLICK', 'no reconocido: revisar (no se cuenta)'),
    ('Carga', r'ENEL ?X|VOLTEX|\bENEX\b|ELECTROLINERA|CARGA VEHIC', 'solo si tiene factura en Boletas (la planilla quita las demás)'),
    ('Accesorios/insumos', r'AUTOPLANET', 'accesorios e insumos del auto'),
    ('Auto (EAuto)', r'EAUTO', 'pago a EAuto SpA por el auto'),
    ('Seguro', r'BCI SEGUROS|CONSORCIO NAC', 'seguro del auto (Bci Seguros; Consorcio desde may-2026) o SOAP'),
    ('Mantención', r'ECO ?RYS', 'mantención en Gildemeister (cobra Eco RYS)'),
    ('Peaje', r'AUTOPISTA|RUTA ?PASS|COSTANERA|VESPUCIO|AUTOPASE|PEAJE|\bTAG\b', 'ya está en Peajes si llegó la boleta'),
]
FUERA = r'PARKING DIGITAL|\bPRONTO\b'          # Parking Digital: ya llega por correo (con la fecha del ticket); Pronto: tienda de Copec, no peaje
# Reglas privadas (personas, montos puntuales): ~/.config/thecat/cartolas_reglas.json, fuera del repo.
# Formato: [{"categoria": "...", "patron": "regex", "nota": "...", "montos": [123]}] ("montos" opcional: solo esos montos)
try:
    CATEGORIAS += [(r['categoria'], r['patron'], r.get('nota', ''), *([set(r['montos'])] if r.get('montos') else []))
                   for r in json.load(open(os.path.expanduser('~/.config/thecat/cartolas_reglas.json')))]
except FileNotFoundError:
    pass

FECHA = re.compile(r'(\d{2})[/-](\d{2})[/-](\d{4})')
MONTO = re.compile(r'^\d{1,3}(?:\.\d{3})*$')


def claves():
    rut = open(os.path.expanduser('~/.config/thecat/rut')).read().strip().replace('.', '')
    num, dv = rut.split('-')
    return [num[-4:], num, num + dv.lower(), '']


def texto(pdf):
    for c in claves():
        r = subprocess.run(['pdftotext', '-layout', '-upw', c, pdf, '-'], capture_output=True, text=True)
        if r.returncode == 0:
            return r.stdout
    return None


def entidad_de(pdf):
    sub = os.path.relpath(os.path.dirname(pdf), CARPETA)
    return 'BancoEstado' if sub == '.' else sub


def monto(linea, entidad):
    m = re.search(r'\$\s?-?(\d{1,3}(?:\.\d{3})*)', linea)
    if m:
        return int(m.group(1).replace('.', ''))
    if entidad == 'BancoEstado':                        # "… 001 CARGO ABONO FECHA SALDO"
        m = re.search(r'\s0\d\d\s+([\d.]+)\s+([\d.]+)\s+\d{2}/\d{2}/\d{4}', linea)
        if m:
            c, a = (int(x.replace('.', '')) for x in m.groups())
            return c or a
    f = FECHA.search(linea)                             # Cencosud: "FECHA DESCRIPCIÓN MONTO MONTO 1/1 CUOTA"
    for t in linea[f.end():].split() if f else []:
        if MONTO.match(t):
            return int(t.replace('.', ''))
    return None


def concepto(linea):
    s = FECHA.sub(' ', linea)
    s = re.sub(r'\$\s?-?[\d.]+|\b\d+/\d+\b|(?<!\w)-?\d{1,3}(?:\.\d{3})+(?!\w)|\(T\)|\bCLP\b', ' ', s)
    s = re.sub(r'^\s*\d{5,}\s+', ' ', s)                # número de documento al comienzo (BancoEstado)
    s = re.sub(r'\s0\d\d\s', ' ', s)                    # sucursal 001
    s = re.sub(r'^\s*(FULL PACK PARQU|CASA MATRIZ)\s+0\s+', ' ', s)   # oficina (Falabella)
    s = re.sub(r'\s(\d+\s+)+$', ' ', s + ' ')
    return re.sub(r'\s+', ' ', s).strip()


def buscar(v=False):
    movs, estac, sin_abrir = {}, {}, []
    pdfs = sorted(glob.glob(os.path.join(CARPETA, '**', '*.pdf'), recursive=True))
    for pdf in pdfs:
        t = texto(pdf)
        if t is None:
            sin_abrir.append(os.path.relpath(pdf, CARPETA)); continue
        ent = entidad_de(pdf)
        for linea in t.splitlines():
            linea = re.sub(r'\s+', ' ', linea).strip()
            f = FECHA.search(linea)
            if not f or re.search(FUERA, linea, re.I):
                continue
            for cat, pat, nota, *solo in CATEGORIAS:
                if re.search(pat, linea, re.I):
                    m = monto(linea, ent)
                    if solo and m not in solo[0]:
                        continue
                    if not m:
                        break
                    fecha = f'{f.group(3)}-{f.group(2)}-{f.group(1)}'
                    con = concepto(linea)
                    movs[(ent, fecha, m, con)] = [fecha, ent, con, m, cat, nota, os.path.basename(pdf)]
                    if cat == 'Estacionamiento':
                        estac[(ent, fecha, m, con)] = [fecha, con, m, f'Tarjeta ({ent})', f'cartola:{ent}:{fecha}:{m}']
                    break
    if v:
        for r in sorted(movs.values()):
            print(' ', r[0], r[1], '|', r[2], '|', r[3], '|', r[4])
    return list(movs.values()), list(estac.values()), len(pdfs), sin_abrir


def manuales(movs):
    """Compras del auto que no salen en ninguna cartola (pagadas con otro medio): ~/.config/thecat/cartolas_manuales.json,
    fuera del repo. [[fecha, entidad, concepto, monto, categoría, nota], …]; si después aparece en una cartola (mismo
    monto, ±7 días) no se repite."""
    try:
        filas = json.load(open(os.path.expanduser('~/.config/thecat/cartolas_manuales.json')))
    except FileNotFoundError:
        return movs
    import datetime as dt
    d = lambda f: dt.date.fromisoformat(str(f)[:10])
    for f in filas:
        if not any(m[3] == f[3] and abs((d(m[0]) - d(f[0])).days) <= 7 for m in movs):
            movs.append(list(f[:6]) + ['a mano'])
    return movs


def main():
    subprocess.run([sys.executable, os.path.join(os.path.dirname(os.path.abspath(__file__)), 'drive_espejo.py'), '--solo', 'Banco'], check=False)
    movs, estac, n, sin_abrir = buscar('-v' in sys.argv)
    movs = manuales(movs)
    print(f'cartolas: {n} PDF, {len(sin_abrir)} sin abrir, {len(movs)} movimientos del auto ({len(estac)} estacionamientos)')
    for s in sin_abrir[:10]:
        print('   no abre:', s)
    if '--no-subir' not in sys.argv:
        print(json.dumps(_post({'movimientosAuto': {'movimientos': movs, 'estacionamientos': estac}}), ensure_ascii=False))


if __name__ == '__main__':
    main()
