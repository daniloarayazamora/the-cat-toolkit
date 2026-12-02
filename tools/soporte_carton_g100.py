"""Plantilla de cartón para colgar el Moto G100 del techo del auto (una sola pieza, carta o A4 apaisado, escala 1:1).

Piezas (todas unidas):
  - base en U contra el techo (alfileres a través del tapiz), con dos brazos que pasan junto a la cuna;
  - cuna: marco con ventana grande (la cámara queda libre esté donde esté), pared y pestaña abajo, paredes y pestañas a
    los lados (con escotadura para el USB-C) y dos orejas en las esquinas de abajo;
  - dos correas que nacen al final de los brazos, bajan y se fijan con un alfiler a las orejas. Cada agujero de la
    correa trae el ángulo de la cámara hacia abajo que da (aprox.): elegir el mismo en ambas.
La bisagra es el doblez entre la base y la cuna. Montaje: la base hacia el parabrisas, la cuna cuelga hacia el
conductor; el teléfono va con la pantalla hacia abajo-atrás y la cámara mira adelante-abajo por la ventana.

Uso: python tools/soporte_carton_g100.py salida.pdf [carta|a4]   (matplotlib; por omisión carta)
"""
import math
import sys

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

OUT = sys.argv[1] if len(sys.argv) > 1 else "soporte_carton_g100.pdf"
W, H = (297.0, 210.0) if (sys.argv[2:3] or ["carta"])[0].lower() == "a4" else (279.4, 215.9)   # apaisado

# Teléfono (con holgura)
PL, PW, PT = 168.4 + 3, 74.0 + 2, 9.7 + 1.5
HX = PL / 2                              # medio largo de la cuna (86)
G = 22.0                                 # franja entre la bisagra y el teléfono (si no, choca con el techo al inclinarlo)
D = G + PW + 1                           # fondo de la cuna, de la bisagra al borde de abajo (99)
WALL, LIP = PT, 7.0                      # pared (grosor del teléfono) y pestaña sobre la pantalla
FRAME = 6.0                              # marco alrededor de la ventana (la cámara empieza a ~8 mm del borde)
BASE = 28.0                              # fondo de la base (contra el techo)
ARM = 45.0                               # largo de los brazos (más allá de la bisagra)
COL0, COL1 = HX + WALL + LIP + 15, HX + WALL + LIP + 30   # columna de brazos y correas (~119..134: cabe en carta)
EAR0, EAR1 = HX, HX + WALL + LIP + 12                     # orejas (86..116)
EAR_Y0, EAR_Y1 = D - 14, D                                # orejas: de 63 a 77 bajo la bisagra
SIDE_Y0, SIDE_Y1 = G + 8, D - 17                          # paredes laterales
USB = ((G + D) / 2 - 10, (G + D) / 2 + 10)                # escotadura del USB-C (centro del lado corto)
STRAP_END = ARM + 112
PIN_EAR = ((EAR0 + EAR1) / 2, D - 7)                      # agujero de la oreja

# Ángulos de la correa: la cuna cuelga θ grados bajo el techo; la cámara mira (90 − θ) hacia abajo
def strap_len(cam_deg):
    th = math.radians(90 - cam_deg)
    s = PIN_EAR[1]; a = ARM; dx = (COL0 + COL1) / 2 - PIN_EAR[0]
    return math.sqrt(dx * dx + a * a - 2 * a * s * math.cos(th) + s * s)

# Coordenadas: x a lo largo del teléfono (centro 0), y hacia abajo desde la bisagra (y=0); la base en y<0
ox, oy = W / 2, 10 + BASE                 # origen en la hoja (mm desde la izquierda y desde arriba)
fig = plt.figure(figsize=(W / 25.4, H / 25.4))
ax = fig.add_axes([0, 0, 1, 1]); ax.set_xlim(0, W); ax.set_ylim(H, 0); ax.axis("off")

def P(x, y): return ox + x, oy + y
def line(pts, style="-", lw=0.6, color="k"):
    xs, ys = zip(*[P(*p) for p in pts]); ax.plot(xs, ys, linestyle=style, lw=lw, color=color, solid_capstyle="butt")
CUT, VALLEY, MOUNT = "-", (0, (4, 2)), (0, (6, 2, 1, 2))
def cut(pts): line(pts, CUT, 0.7)
def valley(pts): line(pts, VALLEY, 0.6, "#1060c0")
def mount(pts): line(pts, MOUNT, 0.6, "#c03030")
def hole(x, y, r=1.2, label=None, fs=5.5, dx=3):
    cx, cy = P(x, y); ax.add_patch(plt.Circle((cx, cy), r, fill=False, lw=0.6))
    ax.plot([cx - r * 1.8, cx + r * 1.8], [cy, cy], lw=0.3, color="k"); ax.plot([cx, cx], [cy - r * 1.8, cy + r * 1.8], lw=0.3, color="k")
    if label: ax.text(cx + dx, cy, label, fontsize=fs, va="center")
def text(x, y, t, fs=6, **k): ax.text(*P(x, y), t, fontsize=fs, **k)

for sx in (1, -1):
    X = lambda v: sx * v
    # --- Contorno exterior de este lado (cortes) ---
    # base: borde de arriba hasta la columna de brazos, baja por el brazo y la correa
    cut([(0, -BASE), (X(COL1), -BASE), (X(COL1), STRAP_END)])
    cut([(X(COL1), STRAP_END), (X(COL0), STRAP_END)])
    cut([(X(COL0), STRAP_END), (X(COL0), 0)])             # lado interior del brazo y la correa (separa de la cuna)
    # entre brazo y cuna: corte a lo largo de la bisagra, de la cuna al brazo
    cut([(X(HX), 0), (X(COL0), 0)])
    # oreja
    cut([(X(HX), EAR_Y0), (X(EAR1), EAR_Y0), (X(EAR1), EAR_Y1), (X(HX), EAR_Y1)])
    # pared y pestaña lateral (de SIDE_Y0 a SIDE_Y1), con escotadura del USB
    cut([(X(HX), SIDE_Y0), (X(HX + WALL + LIP), SIDE_Y0), (X(HX + WALL + LIP), USB[0]), (X(HX + WALL - 1), USB[0]),
         (X(HX + WALL - 1), USB[1]), (X(HX + WALL + LIP), USB[1]), (X(HX + WALL + LIP), SIDE_Y1), (X(HX), SIDE_Y1)])
    cut([(X(HX), 0), (X(HX), SIDE_Y0)]); cut([(X(HX), SIDE_Y1), (X(HX), EAR_Y0)])   # la cuna se separa del brazo
    # orilla de la cuna bajo la oreja hasta la pared de abajo
    # --- Pliegues ---
    mount([(X(HX), SIDE_Y0), (X(HX), SIDE_Y1)])
    mount([(X(HX + WALL), SIDE_Y0), (X(HX + WALL), USB[0])]); mount([(X(HX + WALL), USB[1]), (X(HX + WALL), SIDE_Y1)])
    valley([(X(COL0), ARM), (X(COL1), ARM)])               # la correa baja desde el final del brazo
    # --- Agujeros ---
    hole(X(PIN_EAR[0]), PIN_EAR[1], label=None)
    text(X(PIN_EAR[0]) + (-14 if sx > 0 else 3), PIN_EAR[1] + 4.5, "oreja", fs=5)
    for c in range(15, 55, 5):
        y = ARM + strap_len(c)
        hole(X((COL0 + COL1) / 2), y, r=1.0, label=f"{c}°", fs=5, dx=-9.5 if sx > 0 else 3.2)
    for y in (-BASE + 8, -10):
        hole(X(COL0 + 8), y, r=0.9)
    for y in (12, ARM - 10):
        hole(X(COL0 + 8), y, r=0.9)
    text(X((COL0 + COL1) / 2) - 2.5, ARM / 2 + 6, "brazo", fs=5, rotation=90)
    text(X((COL0 + COL1) / 2) - 2.5, ARM + 14, "correa", fs=5, rotation=90)

# Base: contorno de arriba hecho; pines a lo ancho
for x in (-100, -60, -20, 20, 60, 100):
    hole(x, -BASE / 2 - 4, r=0.9)
text(-30, -BASE + 6, "BASE (contra el techo, hacia el parabrisas)", fs=6.5)
# Bisagra
valley([(-HX, 0), (HX, 0)])
text(-20, -2.5, "bisagra", fs=5, color="#1060c0")
# Cuna: ventana, pared y pestaña de abajo
cut([(-HX + FRAME, G + FRAME), (HX - FRAME, G + FRAME), (HX - FRAME, D - FRAME), (-HX + FRAME, D - FRAME), (-HX + FRAME, G + FRAME)])
line([(-HX, G), (HX, G)], (0, (1, 2)), 0.4, "#888")
text(-HX + 2, G - 2, "borde de arriba del teléfono", fs=4.5, color="#666")
text(-34, (G + D) / 2 - 6, "VENTANA (recortar)", fs=7)
text(-52, (G + D) / 2 + 1, "la cámara mira por aquí; el teléfono va del otro lado (el que da al techo),", fs=5.5)
text(-52, (G + D) / 2 + 6, "apoyado en el marco y con la pantalla hacia las pestañas", fs=5.5)
mount([(-HX, D), (HX, D)]); mount([(-HX, D + WALL), (HX, D + WALL)])
cut([(-HX, EAR_Y1), (-HX, D + WALL + LIP), (HX, D + WALL + LIP), (HX, EAR_Y1)])
text(-HX + 2, D + WALL / 2 + 1.5, "pared", fs=5); text(-HX + 2, D + WALL + LIP / 2 + 1.5, "pestaña", fs=5)
for sx in (1, -1):
    text(sx * (HX + 2) - (9 if sx < 0 else 0), (SIDE_Y0 + USB[0]) / 2, "pared", fs=4.5, rotation=90)

# Escala y leyenda
lx, ly = -HX, D + WALL + LIP + 8
line([(lx, ly), (lx + 100, ly)], "-", 1.0)
for k in range(0, 101, 10): line([(lx + k, ly - (2 if k % 50 else 3)), (lx + k, ly)], "-", 0.5)
text(lx, ly + 5, "100 mm: medir antes de recortar (imprimir al 100 %, sin ajustar a la página)", fs=5.5)
legend = [("—— cortar", "k"), ("- - - doblar hacia adentro (valle)", "#1060c0"), ("-·-· doblar hacia afuera (monte)", "#c03030")]
for i, (t, col) in enumerate(legend): text(lx + 105, ly - 1 + 4 * i, t, fs=5.5, color=col)
steps = ["1. Recortar el contorno, la ventana y la escotadura del USB. Marcar los pliegues con una regla y un lápiz sin tinta.",
         "2. Doblar pared y pestaña de abajo y de los lados (monte): el teléfono entra entre las pestañas y el marco.",
         "3. Fijar la base y los brazos al techo con alfileres (marcas +), la base hacia el parabrisas.",
         "4. Bajar la cuna (bisagra) y doblar la correa al final de cada brazo; pasar un alfiler por la oreja y el agujero",
         "   del ángulo elegido (el mismo en ambas). El modo prueba de la app muestra el ángulo real de la cámara."]
for i, t in enumerate(steps): text(lx, ly + 11 + 4.2 * i, t, fs=5.3)
fig.savefig(OUT)
print("listo", OUT, "| correa:", ", ".join(f"{c}°→{ARM + strap_len(c):.0f}mm" for c in range(15, 55, 5)),
      "| hoja usada:", f"x {ox - COL1:.0f}..{ox + COL1:.0f}, y {oy - BASE:.0f}..{oy + STRAP_END:.0f} mm")
