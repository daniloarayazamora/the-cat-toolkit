#!/data/data/com.termux/files/usr/bin/sh
# Videos del Moto a la tele (casa/tele_casa.py, puerto 8093): si se cae, vuelve a partir en 10 s.
while true; do python ~/casa/tele_casa.py; sleep 10; done
