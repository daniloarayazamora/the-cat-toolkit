"""Plantilla de cartón para colgar el Moto G100 del techo del auto (una sola pieza, carta o A4 apaisado, escala 1:1).

Piezas (todas unidas):
  - base en U contra el techo (alfileres a través del tapiz), con dos brazos que pasan junto a la cuna;
  - cuna: espalda entera con dos ventanas para la cámara (esquinas opuestas: el teléfono se puede girar 180°) y un
    BOLSILLO trabado: la pared de abajo y la tapa frontal se doblan sobre el teléfono y las aletas de la tapa quedan por
    fuera de las paredes laterales, donde se traban con 2 alfileres por lado (o cinta / pegamento). Arriba, las paredes
    laterales siguen con pestañas para que el teléfono no se salga de lado;
  - dos correas que nacen al final de los brazos, bajan y se fijan con un alfiler a las orejas (los extremos de la
    pared de abajo). Cada agujero de la correa trae el ángulo de la cámara hacia abajo que da (aprox.).
La bisagra es el doblez entre la base y la cuna. Montaje: la base hacia el parabrisas, la cuna cuelga hacia el
conductor; el teléfono apoya la espalda en la cuna y la cámara mira adelante-abajo por una de las ventanas.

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
HX = PL / 2                              # medio largo de la cuna
G = 22.0                                 # franja entre la bisagra y el teléfono (si no, choca con el techo al inclinarlo)
D = G + PW + 1                           # de la bisagra al borde de abajo de la cuna
WALL, LIP = PT, 9.0                      # pared (grosor del teléfono) y pestaña sobre la pantalla
FRONT = 28.0                             # alto de la tapa del bolsillo (llega justo bajo el USB)
OVER = 2.5                               # la tapa es un poco más larga: sus aletas quedan por fuera de las paredes
# Ventanas para la cámara: el módulo del G100 está en una esquina de la espalda (~8 mm de los bordes, ~45 × 22 mm con
# el teléfono horizontal); girándolo 180° pasa a la esquina opuesta. Una ventana holgada en cada una.
CAM_W, CAM_H, CAM_M = 52.0, 30.0, 6.0   # deja 6–7 mm de cartón entre la ventana y los pliegues
BASE = 28.0                              # fondo de la base (contra el techo)
ARM = 45.0                               # largo de los brazos (más allá de la bisagra)
EAR1 = HX + 27                           # las orejas siguen la pared de abajo hasta aquí
COL0 = EAR1 + 5; COL1 = COL0 + 14        # columna de brazos y correas
SIDE_Y0 = G + 2                          # paredes laterales: desde aquí hasta el borde de abajo
USB = ((G + D) / 2 - 10, D - FRONT)      # hueco del USB-C en la pared lateral (centro del lado corto)
LIP_Y1 = USB[0]                          # pestañas laterales arriba del USB (abajo manda el bolsillo)
STRAP_END = ARM + 112
PIN_EAR_X = (HX + EAR1) / 2 + 3          # agujero de la oreja (en la pared de abajo)

def strap_len(cam_deg):
    """Largo de la correa (de la punta del brazo al alfiler de la oreja) para que la cámara mire cam_deg hacia abajo."""
    th = math.radians(90 - cam_deg)                       # la cuna cuelga θ bajo el techo
    u = (math.cos(th), -math.sin(th)); n = (math.sin(th), math.cos(th))   # a lo largo de la cuna; normal hacia el techo
    p = (D * u[0] + WALL / 2 * n[0], D * u[1] + WALL / 2 * n[1])          # el alfiler: mitad de la pared de abajo
    dx = (COL0 + COL1) / 2 - PIN_EAR_X
    return math.sqrt(dx * dx + (p[0] - ARM) ** 2 + p[1] ** 2)

# Coordenadas: x a lo largo del teléfono (centro 0), y hacia abajo desde la bisagra (y=0); la base en y<0
ox, oy = W / 2, 10 + BASE
fig = plt.figure(figsize=(W / 25.4, H / 25.4))
ax = fig.add_axes([0, 0, 1, 1]); ax.set_xlim(0, W); ax.set_ylim(H, 0); ax.axis("off")

def P(x, y): return ox + x, oy + y
def line(pts, style="-", lw=0.6, color="k"):
    xs, ys = zip(*[P(*p) for p in pts]); ax.plot(xs, ys, linestyle=style, lw=lw, color=color, solid_capstyle="butt")
VALLEY, MOUNT = (0, (4, 2)), (0, (6, 2, 1, 2))
def cut(pts): line(pts, "-", 0.7)
def valley(pts): line(pts, VALLEY, 0.6, "#1060c0")
def mount(pts): line(pts, MOUNT, 0.6, "#c03030")
def hole(x, y, r=1.2, label=None, fs=5.5, dx=3):
    cx, cy = P(x, y); ax.add_patch(plt.Circle((cx, cy), r, fill=False, lw=0.6))
    ax.plot([cx - r * 1.8, cx + r * 1.8], [cy, cy], lw=0.3, color="k"); ax.plot([cx, cx], [cy - r * 1.8, cy + r * 1.8], lw=0.3, color="k")
    if label: ax.text(cx + dx, cy, label, fontsize=fs, va="center")
def pin(x, y):   # marca de alfiler para trabar (no es agujero)
    cx, cy = P(x, y); ax.plot([cx - 1.6, cx + 1.6], [cy - 1.6, cy + 1.6], lw=0.5, color="#c03030"); ax.plot([cx - 1.6, cx + 1.6], [cy + 1.6, cy - 1.6], lw=0.5, color="#c03030")
def text(x, y, t, fs=6, **k): ax.text(*P(x, y), t, fontsize=fs, **k)

FY0, FY1 = D + WALL, D + WALL + FRONT      # tapa del bolsillo (en la hoja)
def front_y(s):  # posición en la hoja de la tapa que queda sobre el punto s de la cuna (la tapa se dobla sobre ella)
    return FY0 + (D - s)

for sx in (1, -1):
    X = lambda v: sx * v
    # --- Base y brazo/correa ---
    cut([(0, -BASE), (X(COL1), -BASE), (X(COL1), STRAP_END), (X(COL0), STRAP_END), (X(COL0), 0), (X(HX), 0)])
    valley([(X(COL0), ARM), (X(COL1), ARM)])
    for c in range(15, 55, 5):
        hole(X((COL0 + COL1) / 2), ARM + strap_len(c), r=1.0, label=f"{c}°", fs=5, dx=-9.5 if sx > 0 else 3.2)
    for y in (-BASE + 8, -10, 12, ARM - 10):
        hole(X((COL0 + COL1) / 2), y, r=0.9)
    text(X((COL0 + COL1) / 2) - 2.5, ARM / 2 + 6, "brazo", fs=5, rotation=90)
    text(X((COL0 + COL1) / 2) - 2.5, ARM + 14, "correa", fs=5, rotation=90)
    # --- Pared lateral (de SIDE_Y0 al borde de abajo) con pestaña arriba y escotadura del USB ---
    wl = HX + WALL; ll = HX + WALL + LIP
    cut([(X(HX), 0), (X(HX), SIDE_Y0), (X(ll), SIDE_Y0), (X(ll), LIP_Y1), (X(wl), LIP_Y1)])
    cut([(X(wl), USB[0]), (X(HX), USB[0]), (X(HX), USB[1]), (X(wl), USB[1]), (X(wl), D)])   # pared abierta frente al USB
    mount([(X(HX), SIDE_Y0), (X(HX), USB[0])]); mount([(X(HX), USB[1]), (X(HX), D)]); mount([(X(wl), SIDE_Y0), (X(wl), LIP_Y1)])
    cut([(X(wl), D), (X(HX), D)])                      # separa la pared lateral de la oreja
    for s in (D - 7, D - FRONT + 7):                   # alfileres para trabar con la aleta de la tapa
        pin(X(HX + WALL / 2), s)
    text(X(HX + 1.5) - (0 if sx > 0 else 4.5), (SIDE_Y0 + USB[0]) / 2, "pared", fs=4.5, rotation=90)
    # --- Oreja: la pared de abajo sigue más allá del extremo ---
    cut([(X(HX), D), (X(EAR1), D), (X(EAR1), D + WALL), (X(HX + OVER), D + WALL)])
    hole(X(PIN_EAR_X), D + WALL / 2, r=1.1)
    text(X(PIN_EAR_X) + (3 if sx > 0 else -11), D + WALL / 2 + 1.5, "oreja", fs=4.5)
    # --- Aleta de la tapa (queda por fuera de la pared lateral) ---
    fl = HX + OVER; fw = HX + OVER + WALL - 0.5
    cut([(X(HX + OVER), FY0), (X(fw), FY0), (X(fw), FY1), (X(fl), FY1)])
    mount([(X(fl), FY0), (X(fl), FY1)])
    for s in (D - 7, D - FRONT + 7):
        pin(X(fl + WALL / 2), front_y(s))
    text(X(fl + 1.5) - (0 if sx > 0 else 4.5), FY0 + 17, "aleta", fs=4.5, rotation=90)

# Base
for x in (-100, -60, -20, 20, 60, 100):
    hole(x, -BASE / 2 - 4, r=0.9)
text(-30, -BASE + 6, "BASE (contra el techo, hacia el parabrisas)", fs=6.5)
valley([(-HX, 0), (HX, 0)]); text(-20, -2.5, "bisagra", fs=5, color="#1060c0")
# Espalda de la cuna: ventanas de la cámara
line([(-HX, G), (HX, G)], (0, (1, 2)), 0.4, "#888"); text(-HX + 2, G - 2, "borde de arriba del teléfono", fs=4.5, color="#666")
for (x0, y0) in ((HX - CAM_M - CAM_W, G + CAM_M), (-HX + CAM_M, D - 1 - CAM_M - CAM_H)):
    cut([(x0, y0), (x0 + CAM_W, y0), (x0 + CAM_W, y0 + CAM_H), (x0, y0 + CAM_H), (x0, y0)])
    text(x0 + 4, y0 + CAM_H / 2 + 1.5, "ventana cámara", fs=5.5)
text(-50, (G + D) / 2 - 8, "ESPALDA: el teléfono apoya aquí por el otro lado (el que da al techo).", fs=5.3)
text(-50, (G + D) / 2 - 3, "La cámara calza en una de las dos ventanas; si no, gíralo 180°.", fs=5.3)
# Pared de abajo y tapa del bolsillo
mount([(-HX, D), (HX, D)]); mount([(-HX - OVER, FY0), (HX + OVER, FY0)])
cut([(-HX - OVER, FY1), (HX + OVER, FY1)])
text(-HX + 2, D + WALL / 2 + 1.5, "pared de abajo", fs=5); text(-HX + 2, (USB[0] + USB[1]) / 2, "hueco USB", fs=4.5)
# Instrucciones (en la espalda, entre las ventanas)
steps = ["Cortar las líneas negras (contorno y 2 ventanas). Marcar cada pliegue apretando con un",
         "lápiz sin tinta y doblar: rojo punto-raya hacia el otro lado, azul a trazos hacia ti.",
         "1. Paredes laterales y sus pestañas. 2. Pared de abajo y TAPA sobre el teléfono: las aletas",
         "   quedan POR FUERA de las paredes laterales; 2 alfileres por lado en las ✕ (o cinta).",
         "3. Base y brazos al techo con alfileres (+), la base hacia el parabrisas.",
         "4. Correa: alfiler por la oreja y el agujero del ángulo (el mismo en ambas)."]
for i, t in enumerate(steps): text(-HX + CAM_M + CAM_W + 5, (G + D) / 2 + 9 + 4.6 * i, t, fs=4.8)
text(-HX + 3, FY0 + 9, "TAPA DEL BOLSILLO (cubre el borde de abajo de la pantalla)", fs=5.5)
# Escala y leyenda (en la base)
lx, ly = -HX + 10, -6
line([(lx, ly), (lx + 100, ly)], "-", 1.0)
for k in range(0, 101, 10): line([(lx + k, ly - (2 if k % 50 else 3)), (lx + k, ly)], "-", 0.5)
text(lx + 104, ly - 1, "100 mm: medir (imprimir al 100 %)", fs=5)
fig.savefig(OUT)
print("listo", OUT, "| correa:", ", ".join(f"{c}°→{ARM + strap_len(c):.0f}mm" for c in range(15, 55, 5)),
      "| hoja usada:", f"x {ox - COL1:.0f}..{ox + COL1:.0f}, y {oy - BASE:.0f}..{oy + max(STRAP_END, FY1):.0f} mm")
