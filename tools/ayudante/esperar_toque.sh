#!/bin/bash
# Espera que toquen la pantalla del Ayudante (o que el otro teléfono se conecte al mouse BLE) y termina
H=$(dirname "$0"); AYDIR=${AYDIR:-/tmp/ayudante}; mkdir -p "$AYDIR"
MOTO=${MOTO:-$(adb devices -l | grep -m1 "motorola_edge" | cut -d" " -f1)}; M="adb -s $MOTO"
$M logcat -c
while true; do
  sleep 1
  L=$($M logcat -d -s Ayudante)
  if echo "$L" | grep -qE "notificaciones (mouse|teclado): true"; then echo "MOUSE CONECTADO"; exit 0; fi
  if echo "$L" | grep -q "TOQUE" && echo "$L" | grep -q "foto lista"; then
    $M pull /sdcard/Android/data/cl.faith.thecat.ayudante/files/foto.jpg "$AYDIR/ayfoto.jpg" >/dev/null 2>&1
    ~/.local/opt/ayvenv/bin/python -I "$H/aclarar.py" "$AYDIR/ayfoto.jpg" "$AYDIR/ver.jpg"
    echo "TOQUE: $AYDIR/ver.jpg"; exit 0
  fi
done
