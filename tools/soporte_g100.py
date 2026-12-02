"""Soporte imprimible en 3D para usar un Moto G100 como cámara del tablero, colgado del techo del auto.

Dos piezas:
  - funda: el teléfono en horizontal, tomado SOLO por las 4 esquinas (no aprieta botones; la cámara, el USB-C y el
    parlante quedan libres), con dos orejas de bisagra en el borde de arriba.
  - base: va contra el tapiz del techo; agujeros para alfileres (o tachuelas de tapicero) y ranuras para velcro o
    amarras; dos pares de orejas de bisagra.
  Bisagras: las caras que se tocan tienen dientes finos (40, cada 9°), así el ángulo no se corre con los saltos del auto.
  Se aprietan con 2 perillas impresas (tornillo de 10 mm con paso de 2,5 mm y tuerca con perilla, sin piezas de ferretería)
  o, con PERNO = "m4", con pernos M4 × 30 y tuerca mariposa. Se suelta, se inclina el teléfono y se aprieta a mano.

Imprimir en PETG o ASA (el PLA se ablanda en un auto al sol, sobre ~55 °C). 0,2 mm, 4 perímetros, 25 % relleno.
Funda: con la espalda sobre la cama (los labios del frente son voladizos cortos, no necesitan soporte).
Base: con la cara del techo sobre la cama.
Perillas y tuercas: de pie, con la cabeza sobre la cama (así la rosca sale bien), 100 % relleno o 6 perímetros.

Uso: python tools/soporte_g100.py carpeta_salida [rapido]   (necesita cadquery: pip install cadquery)
  rapido: versión para imprimir en ~2–2,5 h (con capa 0,28): pernos M4 de ferretería, sin dientes, paredes de 2 mm,
  base de 2,4 mm con ventanas y 6 agujeros para alfileres.
"""
import math
import sys
from pathlib import Path

import cadquery as cq

out = Path(sys.argv[1] if len(sys.argv) > 1 else "soporte_g100")
RAPIDO = "rapido" in sys.argv[2:]
out.mkdir(parents=True, exist_ok=True)

# ---------------- Medidas (mm) ----------------
PL, PW, PT = 168.4, 74.0, 9.7      # Moto G100: largo, ancho, grosor (sin carcasa)
CASE = 0.0                         # si va con carcasa, su grosor por lado
CL = 0.35                          # holgura por lado
L, W, T = PL + 2 * (CASE + CL), PW + 2 * (CASE + CL), PT + 2 * CASE + 0.5

WALL = 2.0 if RAPIDO else 2.4      # paredes de las esquinas
BACK = 3.0                         # espalda (rieles)
LIP = 3.0                          # cuánto pisa el labio sobre el borde de la pantalla
LIPT = 1.6                         # grosor del labio
CORNER = 22.0                      # largo de cada esquina a lo largo de cada borde
RAIL = 9.0                         # ancho de los rieles de la espalda (pisan 6,6 mm del teléfono; la cámara empieza a ~8 mm del borde)
SNAP_LIP = 1.4                     # labio de las esquinas de abajo (más corto: el teléfono entra a presión)
SNAP_WALL = 1.7                    # pared de las esquinas de abajo (más delgada: se abre un poco al meterlo)
BAR = 14.0                         # travesaño central de la espalda

OL, OW, OT = L + 2 * WALL, W + 2 * WALL, BACK + T + LIPT   # exterior de la funda

PERNO = "m4" if RAPIDO else "impreso"   # "impreso" (perillas impresas) o "m4" (pernos de ferretería)
ROSCA_D, ROSCA_P = 10.0, 2.5       # rosca impresa: diámetro y paso (grueso, para que salga bien en la impresora)
BOLT = ROSCA_D + 0.8 if PERNO == "impreso" else 4.4   # agujero de las bisagras
LUG_T = 8.0                        # grosor de cada oreja de la funda (a lo largo del eje)
LUG_X = 48.0                       # posición de las orejas desde el centro
LUG_R = 7.0 if RAPIDO else 10.0                     # radio de las orejas (funda y base)
AXIS_Z = LUG_R                     # altura del eje sobre la espalda de la funda (nada queda bajo la cama)
# Eje de la bisagra, desde el centro de la funda: con orejas chicas (M4) se aleja 3 mm más para que el borde de la
# funda no roce las orejas de la base al girar
AY = OW / 2 + LUG_R - 2 + (3 if RAPIDO else 0)
DH, DN = (0.0, 0) if RAPIDO else (0.4, 40)   # dientes de las bisagras: alto y cantidad (40 → pasos de 9°); sin dientes en la rápida
D_IN, D_OUT = BOLT / 2 + 0.8, LUG_R - 0.4


def corona(face):
    """Anillo de dientes radiales alrededor del eje X, saliendo hacia +X (face=1) o −X (face=-1) desde x=0."""
    st = 2 * math.pi / DN
    teeth = []
    for k in range(DN):
        a0, am, a1 = k * st, k * st + st / 2, (k + 1) * st
        def tri(r):
            return cq.Wire.makePolygon([cq.Vector(-0.05, r * math.cos(a0), r * math.sin(a0)),
                                        cq.Vector(DH, r * math.cos(am), r * math.sin(am)),
                                        cq.Vector(-0.05, r * math.cos(a1), r * math.sin(a1))], close=True)
        teeth.append(cq.Solid.makeLoft([tri(D_IN), tri(D_OUT)], True))
    ring = cq.Workplane(obj=teeth[0].fuse(*teeth[1:]).clean())
    return ring if face > 0 else ring.mirror("YZ")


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
    # Orejas de bisagra en el borde de arriba (+y), con el eje paralelo al largo del teléfono; dientes en ambas caras
    ay = AY
    for sx in (1, -1):
        lug = (cq.Workplane("YZ").center(ay, AXIS_Z).circle(LUG_R).extrude(LUG_T / 2, both=True)
               .union(cq.Workplane("XY").box(LUG_T, AY - OW / 2 + 2, AXIS_Z, centered=(True, False, False)).translate((0, OW / 2 - 2, 0)))
               .cut(cq.Workplane("YZ").center(ay, AXIS_Z).circle(BOLT / 2).extrude(LUG_T, both=True)))
        if DN:
            lug = (lug.union(corona(1).translate((LUG_T / 2, ay, AXIS_Z))).union(corona(-1).translate((-LUG_T / 2, ay, AXIS_Z)))
                   .cut(cq.Workplane("YZ").center(ay, AXIS_Z).circle(BOLT / 2).extrude(LUG_T, both=True)))
        body = body.union(lug.translate((sx * LUG_X, 0, 0)))
    return body.edges("|Z").fillet(0.8) if False else body


# Base del techo
BL, BW, BT = 150.0, 60.0, (2.4 if RAPIDO else 3.0)
EAR_T = 5.0                        # grosor de cada oreja de la base
EAR_GAP = LUG_T + 4 * DH + 0.4     # espacio para la oreja de la funda: suelta gira libre; al apretar, las orejas de la
                                   # base se juntan 0,6 mm por lado y los dientes calzan
EAR_H = 16.0                       # alto de la oreja (desde la base hasta el eje)


def base():
    b = cq.Workplane("XY").box(BL, BW, BT, centered=(True, True, False)).edges("|Z").fillet(6)
    # Agujeros para alfileres: grilla de 1,6 mm (alfiler o tachuela de tapicero)
    pins = ([(x, y) for x in (-66, 66) for y in (-20, 20)] + [(0, -24), (-30, 24), (30, 24)]) if RAPIDO else \
        [(x, y) for x in (-62, -42, 42, 62) for y in (-20, 0, 20)] + [(x, y) for x in (-20, 20) for y in (-22, 22)]
    b = b.cut(cq.Workplane("XY").pushPoints(pins).circle(0.8).extrude(BT + 1).translate((0, 0, -0.5)))
    # Ranuras para velcro o amarras (26 × 3 mm)
    for x in (-30, 30):
        b = b.cut(cq.Workplane("XY").box(3, 26, BT + 1, centered=(True, True, False)).translate((x, 0, -0.5)))
    if RAPIDO:   # ventanas para aliviar (menos plástico y tiempo); quedan marcos de ~8 mm
        for x0, x1 in ((-58, -38), (-22, 22), (38, 58)):
            b = b.cut(cq.Workplane("XY").box(x1 - x0, 26, BT + 1, centered=(False, False, False)).translate((x0, -4, -0.5))
                      .edges("|Z").fillet(3))
    # Orejas: dos pares, el eje a EAR_H de la base, en el borde delantero (-y); dientes en la cara de adentro
    ey = -BW / 2 + LUG_R
    for sx in (1, -1):
        for side in (1, -1):
            xc = sx * LUG_X + side * (EAR_GAP / 2 + EAR_T / 2)
            ear = (cq.Workplane("YZ").center(ey, EAR_H).circle(LUG_R).extrude(EAR_T / 2, both=True)
                   .union(cq.Workplane("XY").box(EAR_T, 2 * LUG_R, EAR_H, centered=(True, True, False)).translate((0, ey, 0)))
                   .cut(cq.Workplane("YZ").center(ey, EAR_H).circle(BOLT / 2).extrude(EAR_T, both=True)))
            if DN:
                ear = (ear.union(corona(-side).translate((-side * EAR_T / 2, ey, EAR_H)))
                       .cut(cq.Workplane("YZ").center(ey, EAR_H).circle(BOLT / 2).extrude(EAR_T, both=True)))
            b = b.union(ear.translate((xc, 0, 0)))
    return b


def rosca(length, extra=0.0):
    """Tornillo (extra=0) o, con holgura (extra>0), el macho para cortar la tuerca. Eje Z, de z=0 a length."""
    depth, wb, wt = 1.1, 1.6, 0.4
    r_maj = ROSCA_D / 2; r_min = r_maj - depth; e = extra * 0.6
    pts = [(r_min - 0.3 + extra, -wb / 2 - e), (r_maj + extra, -wt / 2 - e), (r_maj + extra, wt / 2 + e), (r_min - 0.3 + extra, wb / 2 + e)]
    helix = cq.Wire.makeHelix(ROSCA_P, length + 3 * ROSCA_P, r_min)
    th = cq.Workplane("XZ").polyline(pts).close().sweep(cq.Workplane(obj=helix), isFrenet=True).translate((0, 0, -1.5 * ROSCA_P))
    core = cq.Workplane("XY").circle(r_min + extra).extrude(length)
    return core.union(th.intersect(cq.Workplane("XY").circle(r_maj + extra + 1).extrude(length)))


def perilla(r, h, lobes=8):
    k = cq.Workplane("XY").circle(r).extrude(h).edges().fillet(1.0)
    for i in range(lobes):
        a = 2 * math.pi * i / lobes
        k = k.cut(cq.Workplane("XY").center((r + 1.2) * math.cos(a), (r + 1.2) * math.sin(a)).circle(3).extrude(h))
    return k


SHAFT = 2 * EAR_T + EAR_GAP + 9 + 1   # atraviesa las dos orejas de la base y la tuerca


def tornillo():
    top = 7 + SHAFT   # punta achaflanada para que entre derecho en la tuerca
    keep = cq.Workplane("XY").circle(13).extrude(top - 1.2).union(
        cq.Workplane(obj=cq.Solid.makeCone(ROSCA_D / 2 + 0.1, ROSCA_D / 2 - 1.3, 1.2, cq.Vector(0, 0, top - 1.2))))
    return perilla(12, 7).union(rosca(SHAFT).translate((0, 0, 7))).intersect(keep)


def tuerca():
    return perilla(11, 9).cut(rosca(11, extra=0.3).translate((0, 0, -1)))


if __name__ == "__main__":
    parts = {"funda": funda(), "base": base()}
    if PERNO == "impreso":
        parts["perilla_tornillo"] = tornillo()
        parts["perilla_tuerca"] = tuerca()
    for n, s in parts.items():
        cq.exporters.export(s, str(out / f"g100_{n}.stl"), tolerance=0.05, angularTolerance=0.1)
        cq.exporters.export(s, str(out / f"g100_{n}.step"))
        bb = s.val().BoundingBox()
        print(f"{n}: {bb.xlen:.1f} × {bb.ylen:.1f} × {bb.zlen:.1f} mm, volumen {s.val().Volume() / 1000:.1f} cm³, "
            f"{'ok' if s.val().isValid() else 'GEOMETRÍA INVÁLIDA'}")
    if PERNO == "impreso":
        print("Imprimir 2 perilla_tornillo y 2 perilla_tuerca.")
