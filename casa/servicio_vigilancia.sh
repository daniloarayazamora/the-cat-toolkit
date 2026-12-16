#!/data/data/com.termux/files/usr/bin/sh
# Vigilancia de la casa (cámara casacam + subida a Drive + avisos): si se cae, vuelve a partir en 10 s.
am start -n cl.faith.thecat.casacam/.MainActivity >/dev/null 2>&1; sleep 5
while true; do python ~/casa/vigilancia.py; sleep 10; done
