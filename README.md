# The Cat — apps para el JAC e-JS1

| Componente | Carpeta | Paquete | Estado |
|---|---|---|---|
| The Cat Toolkit (teléfono personal) | `viajes/` | `cl.faith.thecat.toolkit` | En uso |
| Mini Cat for Charge (teléfonos de los hijos) | `minicat/` | `cl.faith.thecat.minicat` | Nueva |
| Cámara del tablero (XIAO ESP32-S3) | `xiao_cam/` | — | En desarrollo |
| Cargador Tuya desde el PC | `cargador/` | — | En uso |
| OBD Explorer | `obdexplorer/` | `cl.faith.thecat.obd` | Exploración |
| autoinfo (Android Auto) | `app/` | `cl.faith.thecat.autoinfo` | Exploración |
| The Cat eye for ABRP | `dashcam/` | `cl.faith.thecat.eye` | **Retirada** |

## Teléfono del tablero XS13: retirado (2026-11-28)

The Cat eye for ABRP corría en un XS13 (MT6580, Android 9) fijo frente al
tablero. El teléfono quedó inutilizable: su memoria interna dejó de guardar
lo que se escribe. Se reemplazó por la cámara XIAO ESP32-S3, que lee el
tablero y envía los datos por BLE a The Cat Toolkit.

El código de `dashcam/` queda como referencia (la lectura del tablero se
reutiliza en The Cat Toolkit); ya no se instala ni se mantiene para el XS13.
