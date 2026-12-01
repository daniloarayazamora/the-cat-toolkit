#!/bin/bash
# Foto del otro teléfono con foco cercano, aclarada y girada: $AYDIR/ver.jpg
H=$(dirname "$0"); AYDIR=${AYDIR:-/tmp/ayudante}
bash "$H/ay.sh" foto "${EXP:-200}" "${ISO:-3200}" "${FOCO:-0.12}" >/dev/null 2>&1
~/.local/opt/ayvenv/bin/python -I "$H/aclarar.py" "$AYDIR/ayfoto.jpg" "$AYDIR/ver.jpg"
