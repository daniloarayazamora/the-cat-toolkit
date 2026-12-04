"""Separador para BAJAR el soporte de cartón del G100 (tools/soporte_carton_g100.py) unos centímetros (4-dic).

Para que el aro del volante tape menos la fila de testigos del tablero, la cámara tiene que quedar más abajo (y un
poco más a la izquierda). El separador va entre el techo y la base del soporte actual, sin rehacer la cuna:

    techo ── placa A (alfileres al tapiz) ── 2 postes de tubo de cartón ── placa B ── base del soporte actual ── cuna

  - placas A y B: cartón piedra (2–3 mm), iguales; cada una con 2 palillos pegados a lo largo (no se doblan);
  - postes: 2 trozos de tubo de papel higiénico o de toalla, con pestañas cortadas en las dos puntas, dobladas hacia
    afuera y pegadas a las placas (cola fría o adhesivo de contacto; NO silicona caliente: se ablanda al sol).
El alto de los postes es lo que baja la cámara. La plantilla trae una tira para marcar el corte del tubo.

Uso: python tools/separador_carton_g100.py salida.pdf [baja_mm, 30 por omisión] [carta|a4]
"""
import sys

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

OUT = sys.argv[1] if len(sys.argv) > 1 else "separador_carton_g100.pdf"
DROP = float(sys.argv[2]) if len(sys.argv) > 2 else 30.0
W, H = (297.0, 210.0) if (sys.argv[3:4] or ["carta"])[0].lower() == "a4" else (279.4, 215.9)   # apaisado

BOARD = 2.5                     # grosor del cartón piedra
POST = DROP - 2 * BOARD         # alto libre del tubo entre las placas
TAB = 10.0                      # pestañas en cada punta del tubo
TUBE_D = 45.0                   # diámetro típico (papel higiénico ~42–45, toalla ~40–45)
PW, PD = 264.0, 74.0            # placa: tapa la base del soporte (263 × 28) y sus brazos (45 más allá de la bisagra)
POST_X = 92.0                   # centro de los postes desde el centro de la placa
BASE_D = 28.0                   # fondo de la base del soporte actual (hacia el parabrisas)

fig = plt.figure(figsize=(W / 25.4, H / 25.4))
ax = fig.add_axes([0, 0, 1, 1]); ax.set_xlim(0, W); ax.set_ylim(H, 0); ax.axis("off")


def rect(x, y, w, h, style="-", lw=0.7, color="k"):
    ax.add_patch(plt.Rectangle((x, y), w, h, fill=False, lw=lw, ls=style, ec=color))


def text(x, y, t, fs=6, **k): ax.text(x, y, t, fontsize=fs, **k)


def hole(cx, cy, r=1.2):
    ax.add_patch(plt.Circle((cx, cy), r, fill=False, lw=0.6))
    ax.plot([cx - r * 1.8, cx + r * 1.8], [cy, cy], lw=0.3, color="k"); ax.plot([cx, cx], [cy - r * 1.8, cy + r * 1.8], lw=0.3, color="k")


# ---- Placa (cortar DOS iguales: A al techo, B abajo) ----
x0, y0 = (W - PW) / 2, 14.0
rect(x0, y0, PW, PD, lw=0.8)
cx = W / 2
text(cx, y0 - 3, "PLACA — cortar DOS iguales en cartón piedra (A: contra el techo · B: abajo, lleva el soporte actual)",
     6.5, ha="center")
text(x0 + 2, y0 + 4.5, "↑ parabrisas", 5.5)
text(x0 + 2, y0 + PD - 2, "↓ conductor", 5.5)
# Dónde queda la base del soporte actual (en la placa B, por abajo) y la línea de su bisagra
ax.plot([x0 + 1, x0 + PW - 1], [y0 + BASE_D, y0 + BASE_D], lw=0.5, ls=(0, (4, 2)), color="#1060c0")
text(cx, y0 + BASE_D - 1.5, "placa B: aquí va la bisagra del soporte actual (la base hacia el parabrisas, los brazos hacia ti)",
     5, ha="center", color="#1060c0")
# Palillos de refuerzo (por la cara de arriba de cada placa)
for py in (y0 + 7, y0 + PD - 7):
    ax.plot([cx - 115, cx + 115], [py, py], lw=2.2, color="#c8a060", solid_capstyle="round")
text(cx, y0 + 12, "palillo pegado a lo largo (por arriba, el lado de los postes)", 5, ha="center", color="#8a6020")
text(cx, y0 + PD - 9.5, "palillo", 5, ha="center", color="#8a6020")
# Postes
py = y0 + PD / 2 + 4
for s in (-1, 1):
    pcx = cx + s * POST_X
    ax.add_patch(plt.Circle((pcx, py), TUBE_D / 2, fill=False, lw=0.6, ls=(0, (2, 2))))
    ax.add_patch(plt.Circle((pcx, py), TUBE_D / 2 + TAB, fill=False, lw=0.4, ls=(0, (1, 2)), color="#888"))
    text(pcx, py, "poste\n(tubo)", 5.5, ha="center", va="center")
# Alfileres al techo (placa A): fila hacia el parabrisas y en los extremos
for hx in (-120, -80, -40, 0, 40, 80, 120):
    hole(cx + hx, y0 + 18)
for s in (-1, 1):
    hole(cx + s * 125, y0 + PD - 16)
text(cx - 40, y0 + 22.5, "+ alfileres al techo (solo placa A)", 5, ha="center")
# Regla de control de escala
ry = y0 + PD + 7
ax.plot([cx - 50, cx + 50], [ry, ry], lw=0.6, color="k")
for i in range(11):
    ax.plot([cx - 50 + 10 * i, cx - 50 + 10 * i], [ry, ry - (2.5 if i % 5 else 4)], lw=0.5, color="k")
text(cx + 53, ry, "100 mm: medir (imprimir al 100 %)", 5.5, va="center")

# ---- Tira para cortar el tubo ----
circ = 3.1416 * TUBE_D
SH = POST + 2 * TAB
tx, ty = 14.0, ry + 9
rect(tx, ty, circ, SH, lw=0.8)
for yy in (ty + TAB, ty + TAB + POST):
    ax.plot([tx, tx + circ], [yy, yy], lw=0.5, ls=(0, (4, 2)), color="#1060c0")
n = 8
for i in range(1, n):
    xx = tx + circ * i / n
    ax.plot([xx, xx], [ty, ty + TAB], lw=0.6, color="k"); ax.plot([xx, xx], [ty + TAB + POST, ty + SH], lw=0.6, color="k")
text(tx, ty - 1.5, f"TIRA DEL TUBO (×2): baja {DROP:.0f} mm → tubo de {SH:.0f} mm de alto", 6)
text(tx + circ / 2, ty + TAB + POST / 2, f"{POST:.0f} mm libres entre placas", 5.5, ha="center", va="center")
text(tx + circ + 3, ty + 3, "← envolver el tubo, marcar\n   y cortar a este alto.\n   Líneas negras: cortar (pestañas).\n   Azules: doblar hacia afuera.", 5.5, va="top")

# ---- Instrucciones ----
ix, iy = tx, ty + SH + 6
steps = [
    "1. Imprimir al 100 % (medir la regla de 100 mm). Cortar 2 placas en cartón piedra.",
    "2. Pegar 2 palillos a lo largo de cada placa (cola fría; con cinta encima mientras seca).",
    "3. Tubos: envolver la tira, marcar y cortar 2 postes. Cortar las líneas",
    "   negras (pestañas) y doblarlas hacia afuera por las azules.",
    "4. Pegar los postes entre las placas, en los círculos, palillos hacia adentro.",
    "   Reforzar las pestañas con cinta de embalaje. Secar bien (horas).",
    "5. Placa A al techo con alfileres, ~2 cm MÁS A LA IZQUIERDA",
    "   (hacia tu puerta) que el soporte actual.",
    "6. Base del soporte actual a la placa B: cola + 2 amarras o cinta.",
    "7. Mandar una foto completa: ajusto la zona del tablero y te digo si falta bajar más.",
    f"Cuidado: la cámara queda {DROP / 10:.0f} cm más cerca de tu cabeza.",
]
for i, s in enumerate(steps):
    col, row = divmod(i, 6)
    text(ix + col * 132, iy + row * 4.6, s, 5.6, va="top", color="#c03030" if s.startswith("Cuidado") else "k")

fig.savefig(OUT)
print(OUT)
