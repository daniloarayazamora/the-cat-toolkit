#!/data/data/com.termux/files/usr/bin/sh
# Reemplazo del PC cuando está apagado (casa/pc_respaldo.py): si se cae, vuelve a partir en 10 s.
while true; do python ~/casa/pc_respaldo.py; sleep 10; done
