"""Soporte del G100 con un TUBO de cartón como eje (4-dic, pedido del usuario: cartón piedra, tubos y palillos).

    techo ─ placa de techo (cartón piedra, alfileres al tapiz, 2 palillos de refuerzo)
            └ EJE: tubo de toalla de papel pegado bajo la placa (cola + 3 tiras de cinta de embalaje)
               └ 2 MEJILLAS (cartón piedra) con un aro que gira en el tubo → el ángulo de la cámara
                  └ CUNA (cartón piedra, una pieza doblada): espalda con 2 ventanas para la cámara, paredes
                    laterales y de abajo con pestañas sobre la pantalla; las paredes laterales van pegadas a
                    las mejillas. Arriba queda abierta: el teléfono entra desde arriba y lo sujeta un elástico.
Las mejillas cuelgan la cuna [DROP] mm bajo el eje: con el eje (radio del tubo + placa) la cámara queda ~3 cm más
abajo que con el soporte de cartón v4. Palillos atravesados en el tubo, por fuera de las mejillas, no las dejan
salirse. El ángulo se ajusta girando la cuna (roce del aro); cuando esté bien, cinta o un punto de cola.

Uso: python tools/soporte_tubos_g100.py salida.pdf [diámetro del tubo en mm, 42] [caída en mm, 32] [carta|a4]
(medir el tubo por fuera: el aro tiene que entrar justo, sin juego).
"""
import math
import sys

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
from matplotlib.backends.backend_pdf import PdfPages

OUT = sys.argv[1] if len(sys.argv) > 1 else "soporte_tubos_g100.pdf"
TUBE_D = float(sys.argv[2]) if len(sys.argv) > 2 else 42.0
DROP = float(sys.argv[3]) if len(sys.argv) > 3 else 32.0
W, H = (297.0, 210.0) if (sys.argv[4:5] or ["carta"])[0].lower() == "a4" else (279.4, 215.9)   # apaisado

BOARD = 2.5                                   # cartón piedra
PL, PW, PT = 168.4 + 3, 74.0 + 2, 9.7 + 1.5   # teléfono con holgura (largo, ancho, grosor)
HX = PL / 2
WALL, LIP = PT, 9.0                           # pared (grosor del teléfono) y pestaña sobre la pantalla
CAM_W, CAM_H, CAM_M = 52.0, 30.0, 6.0         # ventanas de la cámara (como el v4)
USB_H = 16.0                                  # hueco del USB-C, al centro del lado corto
R_IN = TUBE_D / 2 + 0.3                       # aro de la mejilla: justo sobre el tubo
R_OUT = R_IN + 9.0
CW = 36.0                                     # ancho de la tira de la mejilla
PLATE_L, PLATE_D = PL - 14, 70.0              # placa de techo: más corta que la cuna (los aros no la tocan)
TUBE_L = PL + 4 * BOARD + 2 * 14              # eje: cuna + paredes + mejillas + 14 mm por lado para el palillo

VALLEY, MOUNT = (0, (4, 2)), (0, (6, 2, 1, 2))


def page():
    fig = plt.figure(figsize=(W / 25.4, H / 25.4))
    ax = fig.add_axes([0, 0, 1, 1]); ax.set_xlim(0, W); ax.set_ylim(H, 0); ax.axis("off")
    return fig, ax


def L(ax, pts, style="-", lw=0.7, color="k"):
    xs, ys = zip(*pts); ax.plot(xs, ys, linestyle=style, lw=lw, color=color, solid_capstyle="butt")


def cut(ax, pts): L(ax, pts, "-", 0.75)
def valley(ax, pts): L(ax, pts, VALLEY, 0.6, "#1060c0")
def mount(ax, pts): L(ax, pts, MOUNT, 0.6, "#c03030")
def T(ax, x, y, t, fs=6, **k): ax.text(x, y, t, fontsize=fs, **k)


def box(ax, x, y, w, h): cut(ax, [(x, y), (x + w, y), (x + w, y + h), (x, y + h), (x, y)])


def hole(ax, cx, cy, r=1.0):
    ax.add_patch(plt.Circle((cx, cy), r, fill=False, lw=0.6))
    ax.plot([cx - r * 1.8, cx + r * 1.8], [cy, cy], lw=0.3, color="k"); ax.plot([cx, cx], [cy - r * 1.8, cy + r * 1.8], lw=0.3, color="k")


def ruler(ax, x, y):
    L(ax, [(x, y), (x + 100, y)], "-", 0.9)
    for k in range(0, 101, 10): L(ax, [(x + k, y), (x + k, y - (2 if k % 50 else 3.5))], "-", 0.5)
    T(ax, x + 103, y, "100 mm: medir (imprimir al 100 %)", 5.5, va="center")


pdf = PdfPages(OUT)

# ================= Hoja 1: CUNA y PLACA DE TECHO =================
fig, ax = page()
cx, top = W / 2, 22.0                 # centro y borde de arriba de la espalda (= borde de arriba del teléfono)
bot = top + PW
o1, o2 = HX + WALL, HX + WALL + LIP   # pliegue pared/pestaña y borde de la pestaña, lados
b1, b2 = bot + WALL, bot + WALL + LIP
uy0, uy1 = top + PW / 2 - USB_H / 2, top + PW / 2 + USB_H / 2
T(ax, cx, top - 9, "CUNA — una pieza de cartón piedra. Negro: cortar. Pliegues: marcar con lápiz sin tinta (o medio corte)"
  " y doblar hacia el lado del teléfono", 6.2, ha="center")
for s in (-1, 1):
    X = lambda v: cx + s * v
    # pared lateral + pestaña, con hueco para el USB, y esquina libre abajo
    cut(ax, [(X(HX), top), (X(o2), top), (X(o2), uy0), (X(HX), uy0)])
    cut(ax, [(X(HX), uy1), (X(o2), uy1), (X(o2), bot), (X(HX), bot)])
    mount(ax, [(X(HX), top), (X(HX), uy0)]); mount(ax, [(X(HX), uy1), (X(HX), bot)])
    mount(ax, [(X(o1), top), (X(o1), uy0)]); mount(ax, [(X(o1), uy1), (X(o1), bot)])
    T(ax, X(HX + WALL / 2) - 1.5, top + 22, "pared", 4.8, rotation=90)
    T(ax, X(o1 + LIP / 2) - 1.5, top + 25, "pestaña", 4.8, rotation=90)
    T(ax, X(HX + WALL / 2) - 1.5, uy0 + 1, "USB", 4.5, rotation=90)
# pared de abajo + pestaña
cut(ax, [(cx - HX, bot), (cx - HX, b2), (cx + HX, b2), (cx + HX, bot)])
mount(ax, [(cx - HX, bot), (cx + HX, bot)]); mount(ax, [(cx - HX, b1), (cx + HX, b1)])
T(ax, cx, bot + WALL / 2 + 1.5, "pared de abajo", 5, ha="center"); T(ax, cx, b1 + LIP / 2 + 1.5, "pestaña (cubre el borde de la pantalla)", 5, ha="center")
cut(ax, [(cx - HX, top), (cx + HX, top)])
T(ax, cx - HX + 2, top + 4, "↑ arriba: abierto (el teléfono entra por aquí; un elástico lo sujeta)", 5)
# ventanas de la cámara (esquinas opuestas: el teléfono se puede girar 180°)
for (x0, y0) in ((cx + HX - CAM_M - CAM_W, top + CAM_M), (cx - HX + CAM_M, bot - CAM_M - CAM_H)):
    box(ax, x0, y0, CAM_W, CAM_H); T(ax, x0 + CAM_W / 2, y0 + CAM_H / 2, "ventana cámara", 5.5, ha="center", va="center")
T(ax, cx - 20, top + 30, "ESPALDA (el teléfono apoya por el otro lado)", 5.5, ha="center")
T(ax, cx - 20, top + 35, "la cámara calza en una ventana; si no, gíralo 180°", 5.2, ha="center")

# Placa de techo
py0 = b2 + 14
px0 = cx - PLATE_L / 2
box(ax, px0, py0, PLATE_L, PLATE_D)
T(ax, cx, py0 - 2.5, f"PLACA DE TECHO — cartón piedra ({PLATE_L:.0f} × {PLATE_D:.0f} mm). El tubo va pegado por abajo, a lo largo, al centro",
  6, ha="center")
tube_y = py0 + PLATE_D / 2
L(ax, [(px0 + 2, tube_y), (px0 + PLATE_L - 2, tube_y)], VALLEY, 0.6, "#1060c0")
T(ax, cx, tube_y - 1.5, "línea del tubo (cola a lo largo)", 5, ha="center", color="#1060c0")
for k in (-1, 0, 1):
    sx = cx + k * (PLATE_L / 2 - 22)
    ax.add_patch(plt.Rectangle((sx - 9, py0), 18, PLATE_D, fill=True, fc="#e8e0c8", ec="none", zorder=0))
T(ax, cx + PLATE_L / 2 - 22, py0 + PLATE_D - 3, "cinta", 4.8, ha="center")
for py in (py0 + 6, py0 + PLATE_D - 6):
    L(ax, [(px0 + 4, py), (px0 + PLATE_L - 4, py)], "-", 2.0, "#c8a060")
T(ax, px0 + 5, py0 + 10.5, "palillo (por arriba)", 4.8, color="#8a6020")
for hx in (-60, -30, 0, 30, 60):
    for hy in (py0 + 15, py0 + PLATE_D - 15):
        hole(ax, cx + hx, hy)
T(ax, px0 + 5, py0 + 19.5, "+ alfileres al techo", 4.8)
T(ax, px0 + 2, py0 + PLATE_D + 5, "↑ parabrisas (por arriba de la hoja) · la cuna cuelga hacia ti", 5)
ruler(ax, cx - 50, py0 + PLATE_D + 12)
pdf.savefig(fig); plt.close(fig)

# ================= Hoja 2: MEJILLAS, TUBO, VISTA DE LADO, PASOS =================
fig, ax = page()
T(ax, 14, 12, f"MEJILLAS (×2, cartón piedra) — aro para tubo de {TUBE_D:.0f} mm por fuera (medir el tuyo; si no, regenerar con tu medida)", 6.2)
a = math.asin((CW / 2) / R_OUT)       # donde la tira se junta con el aro
strip_end = DROP + PW + WALL + 4
for i, mx in enumerate((14 + R_OUT, 14 + 3 * R_OUT + 12)):
    my = 20 + R_OUT
    angs = [math.pi / 2 + a + k * (2 * math.pi - 2 * a) / 60 for k in range(61)]
    pts = [(mx + CW / 2, my + strip_end)] + [(mx + R_OUT * math.cos(t), my + R_OUT * math.sin(t)) for t in angs]
    # angs va de abajo-izquierda pasando por arriba a abajo-derecha (en pantalla y crece hacia abajo)
    pts = [(mx - CW / 2, my + strip_end), (mx - CW / 2, my + R_OUT * math.cos(a))]
    pts += [(mx + R_OUT * math.sin(t), my + R_OUT * math.cos(t)) for t in
            [-(a + k * (2 * math.pi - 2 * a) / 60) for k in range(61)]]
    pts += [(mx + CW / 2, my + strip_end), (mx - CW / 2, my + strip_end)]
    cut(ax, pts)
    ax.add_patch(plt.Circle((mx, my), R_IN, fill=False, lw=0.75)); hole(ax, mx, my, 0.6)
    # dónde va la pared lateral de la cuna (pegada por fuera): desde DROP bajo el eje, PW de alto
    wy0 = my + DROP
    ax.add_patch(plt.Rectangle((mx - (WALL + BOARD) / 2, wy0), WALL + BOARD, PW, fill=True, fc="#dde8f4", ec="#1060c0", lw=0.5, ls=(0, (3, 2))))
    T(ax, mx, wy0 + PW / 2 + 18, "pegar aquí\nla pared\nde la cuna", 4.6, ha="center", va="center", color="#1060c0")
    box(ax, mx - CW / 2 + 3, wy0 + PW / 2 - USB_H / 2, CW - 6, USB_H)
    T(ax, mx, wy0 + PW / 2, "USB", 4.6, ha="center", va="center")
    L(ax, [(mx - CW / 2, wy0), (mx + CW / 2, wy0)], (0, (1, 2)), 0.4, "#888")
    T(ax, mx + CW / 2 + 1, wy0, "borde de arriba\ndel teléfono", 4.2, va="center", color="#666")

# Vista de lado (escala 1:1), cámara mirando 30° hacia abajo
vx, vy = 182.0, 30.0
cam = math.radians(30)
L(ax, [(vx - 10, vy), (vx + 85, vy)], "-", 1.2, "#999"); T(ax, vx + 60, vy - 2, "techo", 5, color="#777")
ax.add_patch(plt.Rectangle((vx - 5, vy), 70, BOARD, fc="#c8b890", ec="k", lw=0.4))
ac = (vx + 30, vy + BOARD + TUBE_D / 2)
ax.add_patch(plt.Circle(ac, TUBE_D / 2, fc="#f0e6d0", ec="k", lw=0.5)); ax.add_patch(plt.Circle(ac, R_OUT, fill=False, ec="#555", lw=0.4))
u = (math.sin(cam), math.cos(cam))                  # hacia abajo por la cuna (inclinada cam desde la vertical, hacia ti)
n = (math.cos(cam), -math.sin(cam))                 # normal a la espalda, hacia el tablero
p0 = (ac[0] + DROP * u[0], ac[1] + DROP * u[1]); p1 = (p0[0] + PW * u[0], p0[1] + PW * u[1])
L(ax, [ac, p0], "-", 3.0, "#b0a080")
q0 = (p0[0] - PT * n[0], p0[1] - PT * n[1]); q1 = (p1[0] - PT * n[0], p1[1] - PT * n[1])
ax.add_patch(plt.Polygon([p0, p1, q1, q0], fc="#444", ec="k", lw=0.5))
cm = (q0[0] + 10 * u[0], q0[1] + 10 * u[1])          # la cámara está en la espalda (lado del tablero)
ax.annotate("", xy=(cm[0] - 30 * n[0], cm[1] - 30 * n[1]), xytext=cm, arrowprops=dict(arrowstyle="->", lw=0.8, color="#c03030"))
T(ax, cm[0] - 36 * n[0], cm[1] - 30 * n[1] + 6, "cámara →\ntablero", 5, color="#c03030")
T(ax, vx - 10, vy + 120, "VISTA DE LADO (1:1)\n← parabrisas · tú →", 5.5)
T(ax, ac[0] + R_OUT + 1, ac[1], "eje (tubo)", 5)
T(ax, p1[0] + 3, p1[1], "teléfono", 5)

steps = ["1. Imprimir al 100 % (regla de 100 mm). Cortar en cartón piedra.",
         "2. Cuna: doblar paredes y pestañas; pegar las esquinas con cinta.",
         "3. Placa: 2 palillos pegados por arriba. Tubo pegado por abajo",
         "   en la línea, y 3 tiras de cinta alrededor (zonas beige).",
         "4. Pasar las mejillas por las puntas del tubo; pegar las paredes",
         "   de la cuna en las zonas azules. Palillos en los ✛ del tubo.",
         "5. Placa al techo con alfileres, ~2 cm más hacia tu puerta que hoy.",
         "6. Girar la cuna hasta ver el tablero; foto completa → yo ajusto.",
         "   Cuando quede bien: cinta en el aro. Elástico arriba del teléfono.",
         f"Eje: tubo de toalla cortado a {TUBE_L:.0f} mm; palillo atravesado a 7 mm de",
         "   cada punta (por fuera de las mejillas, no se salen).",
         "Pegamento: cola fría o de contacto (NO silicona caliente)."]
for i, s in enumerate(steps):
    T(ax, 158, 156 + 4.4 * i, s, 5.2, va="top",
      color="#c03030" if s.startswith("Pegamento") else "k")
ruler(ax, 14, 200)
pdf.savefig(fig); plt.close(fig)
pdf.close()
print(OUT, f"| eje {TUBE_L:.0f} mm | mejilla {2 * R_OUT:.0f} mm de aro, {R_OUT + strip_end:.0f} mm de largo")
