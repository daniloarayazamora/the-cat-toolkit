#!/bin/bash
# ay.sh <comando>  → manda el comando al Ayudante del Moto (ver MainActivity) y muestra su registro.
# ay.sh foto [exp iso foco zoom] → además baja la foto a $AYDIR/ayfoto.jpg
MOTO=${MOTO:-$(adb devices -l | grep -m1 "motorola_edge" | cut -d" " -f1)}; M="adb -s $MOTO"
AYDIR=${AYDIR:-/tmp/ayudante}; mkdir -p "$AYDIR"
$M logcat -c
[ "$1" = foto ] && { $M shell am start -n cl.faith.thecat.ayudante/.MainActivity >/dev/null 2>&1; sleep 2.5; }
$M shell am broadcast -p cl.faith.thecat.ayudante -a cl.faith.thecat.ayudante.CMD --es c "'$*'" >/dev/null
sleep 1
if [ "$1" = foto ]; then
  for i in $(seq 1 15); do $M logcat -d -s Ayudante | grep -q "foto lista" && break; sleep 0.5; done
  $M pull /sdcard/Android/data/cl.faith.thecat.ayudante/files/foto.jpg "$AYDIR/ayfoto.jpg" >/dev/null 2>&1
fi
$M logcat -d -s Ayudante | sed 's/^.*Ayudante: //' | grep -v '^-'
