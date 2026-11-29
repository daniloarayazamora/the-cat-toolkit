import math
W,H=270,200  # mm
o=[]
def a(s): o.append(s)
wood='fill="#d9b382" stroke="#6b4a24" stroke-width="0.4"'
def stick(x,y,L,ang,t=6,extra=''):  # rectangle from (x,y) along angle (deg, svg coords), thickness t to the "left"
    a(f'<g transform="translate({x},{y}) rotate({ang})"><rect x="0" y="{-t}" width="{L}" height="{t}" {wood} {extra}/></g>')
def txt(x,y,s,size=4,anchor='start',col='#222',w='normal'):
    a(f'<text x="{x}" y="{y}" font-size="{size}" text-anchor="{anchor}" fill="{col}" font-weight="{w}" font-family="DejaVu Sans,sans-serif">{s}</text>')
def dim(x1,y1,x2,y2,label,off=0):
    a(f'<line x1="{x1}" y1="{y1}" x2="{x2}" y2="{y2}" stroke="#c0392b" stroke-width="0.3" marker-start="url(#ar)" marker-end="url(#ar)"/>')
    txt((x1+x2)/2,(y1+y2)/2-1.2+off,label,3.2,'middle','#c0392b')
a(f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}mm" height="{H}mm" viewBox="0 0 {W} {H}">')
a('<defs><marker id="ar" viewBox="0 0 6 6" refX="3" refY="3" markerWidth="4" markerHeight="4" orient="auto-start-reverse"><path d="M0,0 L6,3 L0,6 z" fill="#c0392b"/></marker></defs>')
a(f'<rect width="{W}" height="{H}" fill="white"/>')
txt(8,12,'Soporte de cámara XIAO ESP32-S3 Sense — palitos de bambú de 6 mm',6.5,w='bold')
txt(8,19,'Escala 1:1 (imprimir al 100 %, sin "ajustar a la página"). Medidas en mm.',3.8,col='#555')

# ---------- VISTA DE LADO ----------
gx,gy=100,95  # hinge point (top of base, front end)
txt(8,30,'1. Vista de lado (ejemplo: muesca de 40 mm → lente 30° hacia arriba)',4.5,w='bold')
# shroud
a(f'<path d="M{gx-95},{gy+9} Q{gx-35},{gy+5} {gx+25},{gy+9} L{gx+25},{gy+16} L{gx-95},{gy+16} z" fill="#bbb"/>')
txt(gx-35,gy+14,'cubierta de la columna',3.2,'middle','#444')
a(f'<rect x="{gx-72}" y="{gy+6}" width="74" height="2" fill="#7fb3d5"/>')
txt(gx+4,gy+8,'cinta doble contacto (espuma)',2.8,col='#2e6f9e')
# base rail
a(f'<rect x="{gx-70}" y="{gy}" width="70" height="6" {wood}/>')
notches=[21,27,34,40,46,51,57]
for d in notches:
    a(f'<path d="M{gx-d-1.5},{gy} L{gx-d},{gy+2} L{gx-d+1.5},{gy} z" fill="white" stroke="#6b4a24" stroke-width="0.3"/>')
# backrest: from hinge, phi=60 from horizontal leaning back (left)
phi=math.radians(60)
dx,dy=-math.cos(phi),-math.sin(phi)   # svg y up = negative
nx,ny=math.sin(phi),-math.cos(phi)     # normal toward screen (right-up)
ang=math.degrees(math.atan2(dy,dx))
# upright: draw as rect along dir, thickness on the back side
a(f'<g transform="translate({gx},{gy}) rotate({ang})"><rect x="0" y="0" width="45" height="6" {wood}/></g>')
def P(s,t): return gx+dx*s+nx*t, gy+dy*s+ny*t
# crossbars end-on (on front face): bottom ledge (repisa), middle
for s,lab in [(3,'repisa'),(30,''),(42,'')]:
    cx,cy=P(s,3)
    a(f'<rect x="{cx-3}" y="{cy-3}" width="6" height="6" transform="rotate({ang} {cx} {cy})" fill="#c99a63" stroke="#6b4a24" stroke-width="0.4"/>')
# board on top of crossbars: from s=7 to 28, t=6..14
pts=[P(7,6),P(28,6),P(28,14),P(7,14)]
a('<polygon points="'+' '.join(f'{x:.2f},{y:.2f}' for x,y in pts)+'" fill="#2f6b3a" stroke="#123" stroke-width="0.4"/>')
lx,ly=P(17.5,14)
lx2,ly2=P(17.5,19)
a(f'<line x1="{lx}" y1="{ly}" x2="{lx2}" y2="{ly2}" stroke="#111" stroke-width="5"/>')
# view ray
ex,ey=lx2+nx*60,ly2+ny*60
a(f'<line x1="{lx2}" y1="{ly2}" x2="{ex}" y2="{ey}" stroke="#2e86c1" stroke-width="0.6" stroke-dasharray="2,1.5"/>')
txt(ex+2,ey,'→ pantalla del tablero',3.6,col='#2e86c1')
bx,by=P(25,22); txt(bx+2,by+3,'placa + cámara',3.2,col='#2f6b3a',w='bold')
# elastic
e1=P(12,-1); e2=P(12,15.5)
a(f'<line x1="{e1[0]}" y1="{e1[1]}" x2="{e2[0]}" y2="{e2[1]}" stroke="#8e44ad" stroke-width="0.9"/>')
txt(e2[0]+3,e2[1]+5,'elástico',3,col='#8e44ad')
# strut from s=40 on back of upright to notch 40
sx,sy=gx+dx*40,gy+dy*40
tx,ty=gx-40,gy
L=math.hypot(tx-sx,ty-sy); sang=math.degrees(math.atan2(ty-sy,tx-sx))
a(f'<g transform="translate({sx},{sy}) rotate({sang})"><rect x="0" y="-3" width="{L}" height="6" {wood}/></g>')
txt(sx-48,sy+14,'palito 40 mm',3.4,w='bold')
txt(gx-4,gy-4,'bisagra',3,'end','#555')
a(f'<circle cx="{gx}" cy="{gy}" r="1.2" fill="#555"/>')
txt(gx-95,gy-50,'← tú (conductor)',3.6,'start','#777')
# angle arc
txt(lx2+9,ly2+2,'30°',3.6,col='#2e86c1',w='bold')
a(f'<line x1="{lx2}" y1="{ly2}" x2="{lx2+20}" y2="{ly2}" stroke="#2e86c1" stroke-width="0.3"/>')
dim(gx-70,gy+21,gx,gy+21,'70',4.5)

# ---------- VISTA DE ARRIBA (base) ----------
ox,oy=8,140
txt(ox,oy-5,'2. Base desde arriba',4.5,w='bold')
for yy in (oy, oy+20):
    a(f'<rect x="{ox}" y="{yy}" width="70" height="6" {wood}/>')
for xx in (ox, ox+64):
    a(f'<rect x="{xx}" y="{oy-3}" width="6" height="32" fill="#c99a63" stroke="#6b4a24" stroke-width="0.4" opacity="0.85"/>')
hx=ox+70
for d,g in zip(notches,[15,20,25,30,35,40,45]):
    a(f'<line x1="{hx-d}" y1="{oy-1}" x2="{hx-d}" y2="{oy+27}" stroke="#6b4a24" stroke-width="0.5"/>')
    txt(hx-d,oy+11+(notches.index(d)%2)*6,f'{g}°',2.8,'middle','#2e86c1')
    txt(hx-d,oy+33+(notches.index(d)%2)*4,f'{d}',2.8,'middle','#c0392b')
txt(hx+2,oy+14,'← bisagra',3,col='#555')
txt(ox,oy+45,'rojo: mm desde la bisagra · azul: ángulo del lente',3,col='#555')
txt(ox,oy+50,'travesaños de los extremos: 32 mm (cruzan los rieles por debajo)',3,col='#555')

# ---------- VISTA DE FRENTE (respaldo) ----------
fx,fy=128,140
txt(fx,fy-5,'3. Respaldo de frente',4.5,w='bold')
for xx in (fx, fx+20):
    a(f'<rect x="{xx}" y="{fy}" width="6" height="45" {wood}/>')
for yy,lab in [(fy+39,'repisa'),(fy+16,'medio'),(fy+3,'arriba')]:
    a(f'<rect x="{fx-3}" y="{yy}" width="32" height="6" fill="#c99a63" stroke="#6b4a24" stroke-width="0.4" opacity="0.9"/>')
    txt(fx+31,yy+4.5,lab,3,col='#555')
a(f'<rect x="{fx+13-8.9}" y="{fy+18}" width="17.8" height="21" fill="#2f6b3a" stroke="#123" stroke-width="0.4" rx="1"/>')
a(f'<circle cx="{fx+13}" cy="{fy+26}" r="3.5" fill="#111"/><circle cx="{fx+13}" cy="{fy+26}" r="1.5" fill="#345"/>')
a(f'<rect x="{fx+13-4.5}" y="{fy+36}" width="9" height="3" fill="#aaa"/>')
txt(fx+13,fy+52,'placa 17,8 × 21 · USB-C abajo',3,'middle','#2f6b3a')
dim(fx,fy-1.5,fx+26,fy-1.5,'26',0)
dim(fx-6,fy,fx-6,fy+45,'',0); txt(fx-8,fy+24,'45',3.2,'end','#c0392b')

# ---------- LISTA ----------
lx0=200
txt(lx0,oy-5,'Piezas',4.5,w='bold')
rows=[('2','rieles base','70'),('2','travesaños base','32'),('2','patas respaldo','45'),('3','travesaños respaldo','32'),('1','palito','40'),('1','travesaño del palito','32')]
for i,(n,p,l) in enumerate(rows):
    txt(lx0,oy+3+i*6,f'{n} × {p}',3.4); txt(lx0+60,oy+3+i*6,f'{l} mm',3.4,'end')
txt(lx0,oy+42,'Pegar con epoxi o La Gotita',3.2,col='#c0392b',w='bold')
txt(lx0,oy+47,'(no silicona caliente: se suelta al sol)',3,col='#c0392b')
txt(lx0,oy+53,'Respaldo abierto atrás: ventilación',3.2,col='#555')
a('</svg>')
open('soporte.svg','w').write('\n'.join(o))
open('soporte.html','w').write('<!doctype html><html><head><meta charset="utf-8"><style>@page{size:270mm 200mm;margin:0}html,body{margin:0}</style></head><body>'+'\n'.join(o)+'</body></html>')
