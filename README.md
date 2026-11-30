# The Cat Toolkit

Android apps and small tools I built for **my own electric car, a JAC e-JS1** ("The Cat"), and **my home charger, a Tuya-based Wi‑Fi wallbox (model GD4301, "EV Charger", Tuya category `qccdz`)**.

The e-JS1 is a small city EV (31.4 kWh battery, ~50 kW motor). It has no official app and no API, and its OBD port gives very little. So everything here works around that with what a phone *does* have: sensors, camera, GPS, open map and terrain data, and plain physics.

> The app UI is in Spanish (I'm in Chile). The code comments are in Spanish too, and the identifiers are in English.

<p align="center">
  <img src="docs/img/main.png" width="32%" alt="Main screen: estimated state of charge and charger switch">
  <img src="docs/img/charger.png" width="32%" alt="Charger screen: status, current, stop at X %">
  <img src="docs/img/charges_summary.png" width="32%" alt="Charges: totals and battery health">
</p>
<p align="center">
  <img src="docs/img/drive_window.png" width="80%" alt="Floating driving window (illustration): terrain profile and suggested speeds">
  <br><sub>Floating driving window (illustration with a synthetic profile). Left: current slope. Right: terrain 500 m behind and 4 km ahead. Below: a fixed suggested speed for each long climb or descent.</sub>
</p>

## What it does

### Home charging (no cloud required)
- **Local control of the wallbox.** Kotlin reimplementation of the **Tuya local protocol 3.5** (session-key negotiation, AES-GCM). It reads status, power, voltage and energy, starts and stops charging, and sets the current. It falls back to the **Tuya Cloud OpenAPI** when the charger isn't reachable on Wi‑Fi.
- **Estimated state of charge.** The car doesn't report its SoC, so the app estimates it: last known % plus the energy delivered × a charging efficiency that it **learns** from real full charges.
- **"Stop at X %"**, and **full-charge detection.** When charging stops, the app restarts the charger twice. If the car refuses both times, it's full.
- **A battery always in view.** Persistent notification (lock screen shows only the battery), a home-screen widget, and Wi‑Fi or cloud connection icons.
- **Charge history and battery health** (capacity measured on long home charges).

### Driving
- **Slope in real time** from the accelerometer of a phone in a car mount, with automatic recalibration when the phone is taken off and put back.
- **Terrain profile ahead**:
  - The road ahead is predicted from **OpenStreetMap**.
  - Heights come from the **Copernicus GLO‑30** elevation model, pre-processed into tiles or downloaded on the road.
- **Physics-based suggested speeds for long climbs and descents.** They are fixed numbers that move with the car, not advice that changes every second.
  - **Climb:** the speed at which the car delivers a reasonable power (20 kW at the wheels), from mass, rolling resistance, drag and the real headwind (Open‑Meteo).
  - **Descent:** the speed at which the car settles without pedal.
  - **Only long slopes:** 800 m or more and 15 m or more of elevation change.
- **Known routes.** A map of road cells × heading built from my own location history and recorded trips. At a fork, the profile follows the road I usually take.
- **Automatic trip start and end:**
  - **Start:** Android Auto connected, or GPS speed. A network-location jump alone is never enough; the GPS has to confirm it.
  - **End:** parked at home, walking away from the car, and other signals.
- **Trip log:**
  - Distance, energy, measured or estimated consumption, weather and Maps links.
  - Trips and charges under 2 minutes are discarded.
- **Reading the dashboard with the camera (ML Kit OCR):** the SoC %, and the "minutes to full" message when charging away from home.
- **Live telemetry to A Better Routeplanner** (ABRP).

### Data and family
- **Google Drive:** a spreadsheet of trips and charges, plus a daily backup. Scope `drive.file` only.
- **Email summaries:** weekly, monthly and yearly, from a Google Apps Script bound to the spreadsheet.
- **Mini Cat for Charge.** A tiny app for my kids' phones: the car's %, an on/off switch and "stop at X %" for the home charger. The % is shared from my phone through Drive, **encrypted with AES‑256‑GCM**.

## Repository layout

| Folder | What | Status |
|---|---|---|
| `viajes/` | **The Cat Toolkit**, the main app (`cl.faith.thecat.toolkit`) | In daily use |
| `minicat/` | **Mini Cat for Charge** (`cl.faith.thecat.minicat`) | In use |
| `google_apps_script/` | Email summaries (Apps Script, deployed with `clasp`) | In use |
| `cargador/` | Python script to read and control the charger from a PC | In use |
| `xiao_cam/`, `soporte_camara/` | Dashboard camera on a XIAO ESP32‑S3 (MJPEG/HTTP + BLE) and its 3D‑printed mount | In development |
| `tools/`, `viajes/tools/` | Python: elevation tiles, OSM pre-load, known-routes map | Tools |
| `obdexplorer/` | OBD-II / CAN explorer over an ELM327 Bluetooth adapter | Exploration |
| `app/` | Android Auto screen | Exploration |
| `dashcam/` | "The Cat eye for ABRP": dashboard OCR on a phone fixed to the dash | Retired (its OCR lives on in the toolkit) |
| *(separate repo)* | **iOS version** (SwiftUI), in progress: [the-cat-toolkit-ios](https://github.com/daniloarayazamora/the-cat-toolkit-ios) | Starting |

## Tech
- **Android:** Kotlin, plain Views (no Compose), minSdk 26.
  - **Dependencies:** few — CameraX, ML Kit text recognition, Google Identity.
  - **Networking:** HTTP, the Tuya protocol, crypto, the Drive and Sheets REST APIs and the physics are all implemented directly.
- **Tests:** the logic lives in small Android-free objects, with **JUnit tests**: slope estimation, speed hints, known routes, terrain, the Tuya protocol, full-charge detection, the SoC estimator, encryption, OCR parsing…
- **Python and Arduino:** Python for offline data preparation; Arduino (ESP32‑S3) for the camera.

## Adapting it to other cars and chargers

The two specific pieces of hardware are isolated enough to swap.

### Another car
| What | Where | Notes |
|---|---|---|
| Battery capacity | `Charger.BATTERY_KWH` | Used for SoC estimation, charge-time estimates and battery health |
| Mass, drag area (CdA), rolling resistance | `EcoAdvisor` in `Slope.kt` | Drives coasting speeds and suggested climb speeds |
| Reasonable climb power, top cruise speed | `SpeedHints.CLIMB_KW`, `CRUISE_MAX`, `CAR_MAX` | Scale with the motor |
| Dashboard text | `DashParser` | Regexes for the %, odometer, range and "minutes to full" messages on the e-JS1 cluster |
| ABRP car model | ABRP settings | Telemetry is generic |

A car that exposes its SoC (OBD PID, a manufacturer API, ABRP's own sources) can replace the estimate entirely: feed the real value where the toolkit now sets a confirmed % (`Charger.setArrival`). Estimation then becomes just a fallback.

### Another charger
What the app needs from a charger:
- **Status:** idle, plugged in, charging, finished, fault.
- **Commands:** on/off, and ideally a current setpoint.
- **Readings:** power or energy, so it can integrate kWh.

| Charger type | How |
|---|---|
| **Other Tuya wallboxes** | Usually the same protocol. Adjust the data-point map (switch `18`, current `4`, status `3`, power, energy, phase data `6`) and the accepted current steps (`Charger.AMP_STEPS`). Get the IDs from Tuya's device specification (`cargador/especificacion.json` is mine). |
| **OCPP wallboxes** (most commercial ones) | Implement a small OCPP 1.6J central system: `RemoteStart` / `RemoteStopTransaction`, charging profiles for current, `MeterValues` for energy. |
| **Smart plug + portable charger** (Shelly, Tasmota…) | A relay for on/off and the plug's meter for power. No current control, but "stop at X %" still works. |
| **Vendor cloud APIs** (Wallbox, Easee, Zaptec…) | Same interface, through their REST APIs. |

### Another region
- **Speed limits:** OSM `maxspeed`, with the Chilean defaults when a road has none (`SpeedLimits`).
- **Elevation tiles:** built for central and northern Chile (`viajes/tools/dem_bloques.py`). The app downloads missing GLO‑30 tiles on its own.
- **Language:** UI strings are Spanish and hard-coded. Translating means moving them to resources.

## Building
Requirements: **Android Studio** (or the Android SDK + JDK 17). Gradle comes with the repo through the wrapper, so it doesn't need to be installed.

```
git clone https://github.com/daniloarayazamora/the-cat-toolkit.git
cd the-cat-toolkit
./gradlew :viajes:assembleDebug        # The Cat Toolkit → viajes/build/outputs/apk/debug/
./gradlew :minicat:assembleDebug       # Mini Cat for Charge
./gradlew :viajes:testDebugUnitTest    # unit tests
```

Or open the folder in Android Studio and press Run.

**No keys are needed to build.** On first launch a **setup wizard** asks for everything: car, charger keys, Tuya Cloud, Google, ABRP, dashboard camera and home. Each step explains how to obtain the values, with links. For example, the ABRP telemetry API key is created on abetterrouteplanner.com (account → API keys). Everything is stored only on the phone, and the wizard can be reopened from ☰ → Configuración.

Mini Cat is paired by scanning a QR code shown by The Cat Toolkit (☰ → Vincular Mini Cat).

**Google Drive** only works if the app is registered under your own Google Cloud project. The wizard's Google step explains how: OAuth client for your package name and signing SHA‑1.

**Optional:** values in `local.properties` (not versioned) pre-fill the wizard, so your own builds start already configured:
- **Charger:** `charger.ip`, `charger.key`, `charger.id`
- **ABRP:** `abrp.apiKey`, `abrp.token`
- **Mini Cat:** `minicat.shareKey`, `minicat.sharedId`
- **Other:** `jaccam.pass`, `home.latlon`

`./gradlew -Plimpio :viajes:assembleDebug` ignores them and builds a separate test package, to try the wizard as a new user would.

For the camera firmware, copy `xiao_cam/JacCam/secrets.h.example` to `secrets.h`.

## Privacy
- **No server of mine.** Data stays on the phone and in **your own** Google Drive.
- **Weather:** the request uses a position rounded to about 2 km.
- **Keys:** charger, Tuya, ABRP and encryption keys come from `local.properties` and never enter the repository.

## About
A personal project: built for one car, one charger and one family, and used every day. Developed with AI pair programming (Claude Code).
