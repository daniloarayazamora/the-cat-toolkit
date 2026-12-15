#!/usr/bin/env python3
"""Cuarto de auto (2 GDL) sobre un resalto, medido como el Moto (|a vertical| de la carrocería a 50 Hz): golpe esperado
según velocidad, alto y largo. 15-dic: con 1,3 Hz y amortiguamiento 0,3 el golpe crece ~v¹ entre 9 y 30 km/h (no v²)."""
# Cuarto de auto (2 GDL) sobre un resalto; se mide como el Moto: |aceleración vertical| de la carrocería a 50 Hz
import math, sys
MS, MU, KT = 315.0, 35.0, 200e3          # 1150 kg con 55 % adelante → 315 kg por rueda; rueda+eje 35 kg; neumático
def params(fb=1.3, z=0.30):
    ks = MS*(2*math.pi*fb)**2; return ks, 2*z*math.sqrt(ks*MS)
def perfil(x, h, L, forma):
    if x < 0 or x > L: return 0.0
    u = x/L
    return h*math.sin(math.pi*u)**2 if forma == "seno" else h*math.sin(math.pi*u)
def pico(v, h, L, forma, fb=1.3, z=0.30, fs=50):
    ks, cs = params(fb, z); dt = 2e-4
    zs = zu = vs = vu = 0.0; t = 0.0; T = (L+6)/v + 1.5; best = 0.0; nxt = 0.0
    while t < T:
        r = perfil(v*t - 1.0, h, L, forma)
        fsus = -ks*(zs-zu) - cs*(vs-vu)
        ftire = KT*(r-zu) if r > zu else 0.0       # el neumático solo empuja (puede despegar)
        a_s = fsus/MS; a_u = (-fsus + ftire)/MU - 0.0
        # gravedad: equilibrio estático ya descontado, salvo que la rueda despegue (entonces cae con g)
        if r <= zu and ftire == 0.0: a_u += -9.81*0  # simplificación: contacto casi siempre a estas velocidades
        vs += a_s*dt; zs += vs*dt; vu += a_u*dt; zu += vu*dt; t += dt
        if t >= nxt: best = max(best, abs(a_s)); nxt += 1/fs
    return best
if __name__ == "__main__":
    vels = [9,12,16,20,25,30]
    casos = [("arco",0.08,3.7,"Watts 8 cm × 3,7 m"),("seno",0.08,3.7,"lomo suave 8 × 3,7"),("seno",0.10,2.0,"lomo 10 × 2,0"),
             ("seno",0.07,1.2,"lomo corto 7 × 1,2"),("arco",0.05,0.5,"goma 5 × 0,5")]
    for forma,h,L,n in casos:
        p = [pico(k/3.6,h,L,forma) for k in vels]
        lx=[math.log(k) for k in vels]; ly=[math.log(x) for x in p]; mx=sum(lx)/6; my=sum(ly)/6
        e = sum((a-mx)*(b-my) for a,b in zip(lx,ly))/sum((a-mx)**2 for a in lx)
        print(f"{n:20s} "+" ".join(f"{k}:{x:4.1f}" for k,x in zip(vels,p))+f"   exp {e:.2f}   f@16 km/h {16/3.6/L:.1f} Hz")
