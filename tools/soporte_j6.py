"""Plantilla 1:1 (carta) del soporte de cartón para montar el Galaxy J6 en el techo del auto como cámara del tablero.
Uso: ~/.local/opt/ayvenv/bin/python tools/soporte_j6.py salida.pdf   (imprimir al 100 %, sin "ajustar a página")"""
import math
import sys

from reportlab.lib.pagesizes import letter
from reportlab.lib.units import mm
from reportlab.pdfgen import canvas

out = sys.argv[1] if len(sys.argv) > 1 else 'soporte_j6.pdf'
c = canvas.Canvas(out, pagesize=letter)
W, H = letter


def rect(x, y, w, h, label, sub=''):
    c.setDash(); c.setLineWidth(0.8); c.rect(x * mm, y * mm, w * mm, h * mm)
    c.setFont('Helvetica-Bold', 13); c.drawCentredString((x + w / 2) * mm, (y + h / 2 + 2) * mm, label)
    if sub:
        c.setFont('Helvetica', 8.5); c.drawCentredString((x + w / 2) * mm, (y + h / 2 - 4) * mm, sub)


def fold(x1, y1, x2, y2):
    c.setDash(4, 3); c.setLineWidth(0.6); c.line(x1 * mm, y1 * mm, x2 * mm, y2 * mm); c.setDash()


def scale_bar(x, y):
    c.setLineWidth(1); c.line(x * mm, y * mm, (x + 100) * mm, y * mm)
    for i in range(11):
        t = 3 if i % 5 == 0 else 1.5
        c.line((x + i * 10) * mm, y * mm, (x + i * 10) * mm, (y + t) * mm)
    c.setFont('Helvetica', 8); c.drawString(x * mm, (y - 4) * mm, 'Control de escala: esta barra debe medir exactamente 10 cm. Si no, imprime al 100 % ("tamaño real").')


# ---------- Página 1: base y funda ----------
c.setFont('Helvetica-Bold', 15); c.drawString(15 * mm, H - 15 * mm, 'Soporte de cartón para el J6 — página 1 de 2 (escala 1:1)')
c.setFont('Helvetica', 9)
c.drawString(15 * mm, H - 21 * mm, 'Línea continua = cortar.  Línea punteada = doblar.  Cartón corrugado, ojalá doble capa.')

# A) Base 180 x 100
rect(15, 150, 180, 100, 'A) BASE  180 × 100 mm', 'Doble faz de espuma en toda la cara de arriba. Este borde inferior = borde DELANTERO (bisagra).')
c.setFont('Helvetica', 8); c.drawString(17 * mm, 152 * mm, '(^) borde delantero: aquí va la bisagra con la funda B')

# B) Funda 160 x 85 con ventana para el lente
bx, by, bw, bh = 25, 40, 160, 85
rect(bx, by, bw, bh, 'B) FUNDA  160 × 85 mm', 'Espalda del J6 contra esta cara. Borde de arriba = bisagra con A.')
# ventana del lente: el J6 horizontal tiene el lente cerca de un extremo, centrado en el lado corto
wx, ww = bx + 6, 30
wy, wh = by + bh / 2 - 15, 30
c.setLineWidth(0.8); c.rect(wx * mm, wy * mm, ww * mm, wh * mm)
c.line(wx * mm, wy * mm, (wx + ww) * mm, (wy + wh) * mm); c.line(wx * mm, (wy + wh) * mm, (wx + ww) * mm, wy * mm)
c.setFont('Helvetica', 7.5)
c.drawString(wx * mm, (wy - 4) * mm, 'Ventana del lente (recortar)')
c.drawString(wx * mm, (wy - 8) * mm, 'Verifica: pon el J6 encima y ajústala al lente')
c.drawString((bx + 2) * mm, (by + bh - 5) * mm, '(^) borde de arriba: bisagra con A')
c.drawString((bx + bw - 62) * mm, (by + 2) * mm, 'borde de abajo: aquí va la tira inferior')

scale_bar(25, 24)
c.setFont('Helvetica', 8.5)
c.drawString(15 * mm, 12 * mm, 'J6 (SM-J600G): 149 × 70 × 8 mm. Va horizontal, con la pantalla hacia ti y la cámara trasera mirando al tablero.')
c.showPage()

# ---------- Página 2: tiras, puntal, guía de ángulo e instrucciones ----------
c.setFont('Helvetica-Bold', 15); c.drawString(15 * mm, H - 15 * mm, 'Soporte de cartón para el J6 — página 2 de 2 (escala 1:1)')

# Tiras del bolsillo
rect(15, 227, 85, 15, 'Tira lateral 85 × 15')
rect(110, 227, 85, 15, 'Tira lateral 85 × 15', '')
c.setLineWidth(0.8); c.rect((110 + 35) * mm, 227 * mm, 15 * mm, 10 * mm); c.setFont('Helvetica', 7); c.drawString(110 * mm, 223 * mm, 'ranura 15 x 10 mm para el cable USB (recortar)')
rect(15, 204, 160, 15, 'Tira inferior 160 × 15 mm')

# Puntal 140 x 30 doblado en 3
rect(15, 162, 140, 30, '', '')
fold(15, 172, 155, 172); fold(15, 182, 155, 182)
c.setFont('Helvetica-Bold', 11); c.drawString(20 * mm, 185 * mm, 'C) PUNTAL 140 × 30 mm — doblar en 3 a lo largo (queda 140 × 10, rígido)')

# Guía de ángulo: 25° y 30° desde la vertical
gx, gy, L = 40, 77, 70
c.setFont('Helvetica-Bold', 11); c.drawString(15 * mm, 152 * mm, 'Guía de ángulo (la funda B respecto de la vertical; ajusta en el auto mirando la foto en el Moto)')
c.setLineWidth(1.2); c.line(gx * mm, gy * mm + L * mm, gx * mm, gy * mm)  # vertical
c.setFont('Helvetica', 8); c.drawString((gx - 12) * mm, (gy - 4) * mm, 'vertical')
for ang, col in ((25, 0.0), (30, 0.45)):
    a = math.radians(ang)
    c.setStrokeGray(col); c.line(gx * mm, (gy + L) * mm, (gx + L * math.sin(a)) * mm, (gy + L - L * math.cos(a)) * mm)
    c.setFillGray(col); c.drawString((gx + L * math.sin(a) + 2) * mm, (gy + L - L * math.cos(a)) * mm, f'{ang}°')
c.setStrokeGray(0); c.setFillGray(0)
c.drawString((gx - 3) * mm, (gy + L + 2) * mm, 'bisagra (techo)')
c.drawString((gx + 30) * mm, (gy + 40) * mm, '-> hacia atrás (hacia ti)')

# Instrucciones
y = 64
c.setFont('Helvetica-Bold', 11); c.drawString(15 * mm, y * mm, 'Armado')
pasos = [
    '1. Pega las 2 tiras laterales y la inferior al borde de B con cinta de embalar: forman un bolsillo; el J6 entra',
    '    deslizándose desde arriba. La tira con ranura va del lado del conector USB del J6.',
    '2. Une el borde de arriba de B al borde DELANTERO de A con cinta de embalar por ambos lados (bisagra).',
    '3. Pega A con doble faz de espuma justo detrás de la visera (o a la visera, que es plástico duro).',
    '4. Inclina B hacia atrás 25–30° desde la vertical y sujétala con el puntal C entre el fondo de B y la parte trasera de A.',
    '5. Antes de fijar el puntal: en el Moto, menú -> Cámara BLE -> Foto, y ajusta hasta ver la pantalla del tablero por el volante.',
    '6. Calor: el cartón se ablanda y la doble faz común se suelta sobre ~60 °C. Usa doble faz de espuma para exterior.',
]
c.setFont('Helvetica', 8.5)
for i, p in enumerate(pasos):
    c.drawString(15 * mm, (y - 6 - i * 5.5) * mm, p)
scale_bar(25, 13)
c.save()
print(out)
