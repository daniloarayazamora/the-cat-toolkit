#!/bin/bash
# Encuentra el teléfono de la casa (Moto G8 Power, Termux sshd :8022) aunque el router le cambie la IP.
# Sin argumentos imprime la IP; con "nc PUERTO" hace de ProxyCommand para ssh (Host thecat-casa).
# Se reconoce por su llave de host SSH (guardada la primera vez en ~/.config/thecat/casa.hostkey), no por la IP.
CACHE=~/.config/thecat/casa.ip; KEY=~/.config/thecat/casa.hostkey; PORT=8022
mkdir -p ~/.config/thecat
es_casa() { [ -s "$KEY" ] && ssh-keyscan -T 2 -t ed25519 -p $PORT "$1" 2>/dev/null | awk '{print $3}' | grep -qxF "$(cat "$KEY")"; }
buscar() {
  ip=$(cat "$CACHE" 2>/dev/null); [ -n "$ip" ] && es_casa "$ip" && { echo "$ip"; return; }
  red=$(ip -4 route | awk '/proto kernel/ && /192\.168\./ {print $1; exit}' | cut -d/ -f1 | cut -d. -f1-3)
  for i in $(seq 1 254); do (timeout 0.4 bash -c "echo > /dev/tcp/$red.$i/$PORT" 2>/dev/null && echo "$red.$i") & done | while read c; do
    es_casa "$c" && { echo "$c" > "$CACHE"; echo "$c"; break; }
  done
}
ip=$(buscar | head -1); [ -z "$ip" ] && { echo "teléfono de la casa no encontrado" >&2; exit 1; }
if [ "$1" = nc ]; then exec nc "$ip" "${2:-$PORT}"; else echo "$ip"; fi
