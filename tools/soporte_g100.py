"""Soporte imprimible en 3D para usar un Moto G100 como cámara del tablero, colgado del techo del auto.

Dos piezas:
  - funda: el teléfono en horizontal, tomado SOLO por las 4 esquinas (no aprieta botones; la cámara, el USB-C y el
    parlante quedan libres), con dos orejas de bisagra en el borde de arriba.
  - base: va contra el tapiz del techo; agujeros para alfileres (o tachuelas de tapicero) y ranuras para velcro o
    amarras; dos pares de orejas de bisagra.
  Bisagras: 2 pernos M4 × 30 con golilla y tuerca mariposa: se suelta, se inclina el teléfono hacia el tablero y se aprieta.

Imprimir en PETG o ASA (el PLA se ablanda en un auto al sol, sobre ~55 °C). 0,2 mm, 4 perímetros, 25 % relleno.
Funda: con la espalda sobre la cama (los labios del frente son voladizos cortos, no necesitan soporte).
Base: con la cara del techo sobre la cama.

Uso: python tools/soporte_g100.py carpeta_salida   (necesita cadquery: pip install cadquery)
"""
import sys
from pathlib import Path

import cadquery as cq

out = Path(sys.argv[1] if len(sys.argv) > 1 else "soporte_g100")
out.mkdir(parents=True, exist_ok=True)

# ---------------- Medidas (mm) ----------------
PL, PW, PT = 168.4, 74.0, 9.7      # Moto G100: largo, ancho, grosor (sin carcasa)
CASE = 0.0                         # si va con carcasa, su grosor por lado
CL = 0.35                          # holgura por lado
L, W, T = PL + 2 * (CASE + CL), PW + 2 * (CASE + CL), PT + 2 * CASE + 0.5

WALL = 2.4                         # paredes de las esquinas
BACK = 3.0                         # espalda (rieles)
LIP = 3.0                          # cuánto pisa el labio sobre el borde de la pantalla
LIPT = 1.6                         # grosor del labio
CORNER = 22.0                      # largo de cada esquina a lo largo de cada borde
RAIL = 9.0                         # ancho de los rieles de la espalda (pisan 6,6 mm del teléfono; la cámara empieza a ~8 mm del borde)
SNAP_LIP = 1.4                     # labio de las esquinas de abajo (más corto: el teléfono entra a presión)
SNAP_WALL = 1.7                    # pared de las esquinas de abajo (más delgada: se abre un poco al meterlo)
BAR = 14.0                         # travesaño central de la espalda

OL, OW, OT = L + 2 * WALL, W + 2 * WALL, BACK + T + LIPT   # exterior de la funda

BOLT = 4.4                         # agujero para M4
LUG_T = 8.0                        # grosor de cada oreja de la funda (a lo largo del eje)
LUG_X = 48.0                       # posición de las orejas desde el centro
LUG_R = 7.0                        # radio de la oreja


def funda():
    # Caja exterior: x = largo, y = ancho, z = grosor (z=0 espalda, sobre la cama)
    body = cq.Workplane("XY").box(OL, OW, OT, centered=(True, True, False))
    # Hueco del teléfono
    body = body.cut(cq.Workplane("XY").box(L, W, T, centered=(True, True, False)).translate((0, 0, BACK)))
    # Abertura del frente (pantalla), dejando el labio
    body = body.cut(cq.Workplane("XY").box(L - 2 * LIP, W - 2 * LIP, LIPT + 1, centered=(True, True, False))
                    .translate((0, 0, BACK + T - 0.5)))
    # Paredes y labios solo en las esquinas: se quitan los tramos centrales de los 4 bordes
    mid_long = L - 2 * CORNER
    mid_short = W - 2 * CORNER
    for sy in (1, -1):   # bordes largos (arriba y abajo con el teléfono horizontal): botones y tecla de Google
        body = body.cut(cq.Workplane("XY").box(mid_long, WALL + LIP + 2, T + LIPT + 1, centered=(True, True, False))
                        .translate((0, sy * (OW / 2 - (WALL + LIP + 2) / 2 + 1), BACK)))
    for sx in (1, -1):   # bordes cortos: USB-C, parlante, micrófono
        body = body.cut(cq.Workplane("XY").box(WALL + LIP + 2, mid_short, T + LIPT + 1, centered=(True, True, False))
                        .translate((sx * (OL / 2 - (WALL + LIP + 2) / 2 + 1), 0, BACK)))
    # Espalda: solo rieles bajo los bordes largos, un travesaño al centro y las esquinas (la cámara queda libre)
    win_w = W - 2 * (RAIL - WALL)
    for sx in (1, -1):
        x0 = BAR / 2; x1 = L / 2 - CORNER + 4
        body = body.cut(cq.Workplane("XY").box(x1 - x0, win_w, BACK + 1, centered=(False, True, False))
                        .translate((x0 if sx > 0 else -x1, 0, -0.5)))
    # Extremos: espalda abierta salvo un borde de 3 mm bajo el teléfono (la cámara del G100 va en una esquina)
    for sx in (1, -1):
        x0 = L / 2 - CORNER + 2; x1 = L / 2 - 3
        body = body.cut(cq.Workplane("XY").box(x1 - x0, win_w, BACK + 1, centered=(False, True, False))
                        .translate((x0 if sx > 0 else -x1, 0, -0.5)))
    # Esquinas de abajo (-y): labio corto y pared delgada para que el teléfono entre a presión
    for sx in (1, -1):
        xc = sx * (OL / 2 - CORNER / 2 - 1)
        body = body.cut(cq.Workplane("XY").box(CORNER + 4, LIP - SNAP_LIP, LIPT + 1, centered=(True, False, False))
                        .translate((xc, -W / 2 + SNAP_LIP, BACK + T - 0.5)))
        body = body.cut(cq.Workplane("XY").box(CORNER + 4, WALL - SNAP_WALL, OT - BACK + 1, centered=(True, False, False))
                        .translate((xc, -OW / 2 - 0.01, BACK + 0.8)))
    # Orejas de bisagra en el borde de arriba (+y), con el eje paralelo al largo del teléfono
    for sx in (1, -1):
        lug = (cq.Workplane("YZ").center(OW / 2 + LUG_R - 2, OT / 2).circle(LUG_R)
               .extrude(LUG_T / 2, both=True)
               .union(cq.Workplane("XY").box(LUG_T, LUG_R + 2, OT, centered=(True, False, False)).translate((0, OW / 2 - 2, 0)))
               .cut(cq.Workplane("YZ").center(OW / 2 + LUG_R - 2, OT / 2).circle(BOLT / 2).extrude(LUG_T, both=True)))
        body = body.union(lug.translate((sx * LUG_X, 0, 0)))
    return body.edges("|Z").fillet(0.8) if False else body


# Base del techo
BL, BW, BT = 150.0, 60.0, 3.0
EAR_T = 5.0                        # grosor de cada oreja de la base
EAR_GAP = LUG_T + 0.6              # espacio para la oreja de la funda
EAR_H = 16.0                       # alto de la oreja (desde la base hasta el eje)


def base():
    b = cq.Workplane("XY").box(BL, BW, BT, centered=(True, True, False)).edges("|Z").fillet(6)
    # Agujeros para alfileres: grilla de 1,6 mm (alfiler o tachuela de tapicero)
    pins = [(x, y) for x in (-62, -42, 42, 62) for y in (-20, 0, 20)] + [(x, y) for x in (-20, 20) for y in (-22, 22)]
    b = b.cut(cq.Workplane("XY").pushPoints(pins).circle(0.8).extrude(BT + 1).translate((0, 0, -0.5)))
    # Ranuras para velcro o amarras (26 × 3 mm)
    for x in (-30, 30):
        b = b.cut(cq.Workplane("XY").box(3, 26, BT + 1, centered=(True, True, False)).translate((x, 0, -0.5)))
    # Orejas: dos pares, el eje a EAR_H de la base, en el borde delantero (-y)
    for sx in (1, -1):
        for side in (1, -1):
            xc = sx * LUG_X + side * (EAR_GAP / 2 + EAR_T / 2)
            ear = (cq.Workplane("YZ").center(-BW / 2 + 10, EAR_H).circle(7).extrude(EAR_T / 2, both=True)
                   .union(cq.Workplane("XY").box(EAR_T, 14, EAR_H, centered=(True, True, False)).translate((0, -BW / 2 + 10, 0)))
                   .cut(cq.Workplane("YZ").center(-BW / 2 + 10, EAR_H).circle(BOLT / 2).extrude(EAR_T, both=True)))
            b = b.union(ear.translate((xc, 0, 0)))
    return b


f = funda()
b = base()
cq.exporters.export(f, str(out / "g100_funda.stl"), tolerance=0.05, angularTolerance=0.1)
cq.exporters.export(b, str(out / "g100_base.stl"), tolerance=0.05, angularTolerance=0.1)
cq.exporters.export(f, str(out / "g100_funda.step"))
cq.exporters.export(b, str(out / "g100_base.step"))
for n, s in (("funda", f), ("base", b)):
    bb = s.val().BoundingBox()
    print(f"{n}: {bb.xlen:.1f} × {bb.ylen:.1f} × {bb.zlen:.1f} mm, volumen {s.val().Volume() / 1000:.1f} cm³")
