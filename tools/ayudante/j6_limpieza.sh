#!/bin/bash
# Apps preinstaladas que se quitaron del J6 (solo para el usuario: siguen en el sistema).
# Quitar:    bash j6_limpieza.sh quitar
# Devolver:  bash j6_limpieza.sh devolver [paquete]   (sin paquete: todas)
# Se conservan: Google Play services y Play Store (Firebase), voces (Google TTS y Samsung SMT), teclado,
# teléfono/mensajes/IMS (chip y datos), ubicación, Find My Mobile (Samsung) y el lanzador original de respaldo.
J="adb -s ${J6:-192.168.100.129:5555}"
APPS="com.amazon.appmanager com.amazon.mShop.android.shopping com.facebook.appmanager com.facebook.katana com.facebook.services
com.facebook.system com.linkedin.android com.microsoft.office.excel com.microsoft.office.powerpoint com.microsoft.office.word
com.microsoft.skydrive flipboard.boxer.app com.hiya.star com.movistar.musica cl.movistar.android com.google.android.youtube
com.google.android.videos com.google.android.apps.photos com.google.android.apps.docs com.google.android.gm
com.google.android.apps.tachyon com.google.android.googlequicksearchbox com.google.android.apps.maps
com.google.android.projection.gearhead com.android.chrome com.samsung.android.app.settings.bixby com.samsung.android.bixby.service
com.samsung.android.app.spage com.samsung.android.game.gametools com.samsung.android.game.gos
com.samsung.android.app.camera.sticker.facear.preload com.samsung.android.app.camera.sticker.stamp.preload
com.samsung.android.app.dressroom com.samsung.android.app.notes com.samsung.android.app.reminder com.samsung.android.themestore
com.sec.android.app.samsungapps com.sec.android.widgetapp.samsungapps com.samsung.android.kidsinstaller com.sec.android.app.voicenote
com.sec.android.app.fm com.samsung.android.samsungpass com.samsung.android.samsungpassautofill com.samsung.android.scloud
com.sec.android.easyMover.Agent com.samsung.android.smartswitchassistant com.sec.android.mimage.photoretouching com.samsung.app.newtrim
com.samsung.storyservice com.samsung.android.video com.samsung.android.app.galaxyfinder com.samsung.android.smartfitting
com.samsung.android.app.watchmanagerstub com.samsung.android.stickercenter com.samsung.android.app.social
com.sec.android.widgetapp.webmanual com.diotek.sec.lookup.dictionary com.samsung.android.dynamiclock com.samsung.android.voc
com.samsung.knox.securefolder"
case "$1" in
  quitar) for p in $APPS; do $J shell pm uninstall -k --user 0 "$p" | grep -q Success && echo "quitada $p"; done ;;
  devolver) for p in ${2:-$APPS}; do $J shell cmd package install-existing "$p" >/dev/null && echo "devuelta $p"; done ;;
  *) echo "uso: $0 quitar | devolver [paquete]" ;;
esac
