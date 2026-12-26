/*
 * Sonda CAN (18-dic, pedido del usuario: llegó el SN65HVD230 y no hay multímetro).
 * XIAO ESP32-S3 + SN65HVD230 en modo SOLO ESCUCHA (no transmite ni confirma tramas: no toca el bus del auto).
 * Cableado: 3V3→3V3, GND→GND y pin 5 del conector, D7 (GPIO44)→CTX, D6 (GPIO43)→CRX, CANH/CANL → par candidato.
 * Prueba 500k, 250k, 125k y 1M (2 s cada una). Si una ve tramas sanas, se queda en ella.
 * LED (naranjo de la placa):
 *   - un destello corto cada 2 s ............ buscando, sin tramas (par equivocado o auto apagado)
 *   - N parpadeos y pausa, repetido ......... ¡bus encontrado! N = 1:500k, 2:250k, 3:125k, 4:1M
 * El resultado (velocidad, tramas, IDs distintos) queda guardado: al conectarla al PC lo imprime por USB.
 * Wifi (18-dic, idea del usuario): red abierta "JAC-CAN"; en el navegador del Moto, http://192.168.4.1 muestra en vivo
 * cada velocidad probada, tramas, errores e IDs (con cuántas veces se vio cada uno). Solo lectura.
 * App The Cat CAN (18-dic, pedido del usuario): TCP 3333 en la misma red; con el bus encontrado transmite cada trama
 * como línea "ms,ID,dlc,bytes_hex\n". La recepción corre en su propia tarea (cola de 1024) para no perder tramas.
 * Bluetooth (18-dic, pedido del usuario: manejando, el wifi del Moto lo usa Android Auto): "CAT-CAN" (hasta 25-dic "JAC-CAN"), servicio
 * 6a1c0201-…, notificaciones en 6a1c0202-…. Paquete 'T': [0]='T', [1..4] ms base (uint32 LE), y tramas de 12 bytes:
 * dt ms (uint16 LE), id|dlc<<11 (uint16 LE), 8 bytes de datos. Desde el resguardo: [1..4] secuencia de la primera trama
 * y [5..8] ms base; las tramas desde [9]. Paquete 'E': [0]='E' + texto de estado (buscando…).
 * Solo se transmiten los cambios: de cada ID, la trama si sus datos cambiaron o 1 vez por segundo si no.
 * Con la app suscrita por Bluetooth (o al encontrar el bus) se apaga el wifi (comparten la radio y el Bluetooth rinde más solo).
 * Autoprueba del cableado (SOLO a pedido, escribiendo "autoprueba" por USB; nunca en el auto, porque transmite): manda
 * 10 tramas a 500k en modo sin confirmación con autorrecepción; si vuelven por CRX, XIAO↔SN65HVD230 está bien cableado.
 */
#include <driver/twai.h>
#include <Preferences.h>
#include <WiFi.h>
#include <WebServer.h>
#include <BLE.h>
#include <Wire.h>
#include <Update.h>
#include <stdarg.h>

// 18-dic: en la protoboard quedaron D7→CTX y D6→CRX (lo encontró "buscar"); se cambian aquí en vez de recablear
static const gpio_num_t CAN_TX = GPIO_NUM_44, CAN_RX = GPIO_NUM_43;
static const int LED = 21;   // activo en bajo
static const char* NOMBRES[] = {"500k", "250k", "125k", "1M"};
Preferences pref;
int encontrada = -1;
// Modo dormido (19-dic, pedido del usuario: alimentar la sonda desde el pin 16 del auto sin bajar la batería de 12 V):
// con el bus en silencio 10 min, duerme y despierta cada 30 s a escuchar 1,5 s en la última velocidad; con tráfico,
// arranca normal. Con el USB conectado a un PC no duerme (para poder programarla y ver lo que imprime).
// 22-dic (pedido del usuario: "¿y si estoy una semana sin usar el auto?"): siestas cada vez más largas: 30 s la primera
// hora, 2 min hasta las 24 h y 10 min después. Prender o enchufar el auto se nota a lo más en esos minutos.
RTC_DATA_ATTR int velDormida = -1;
RTC_DATA_ATTR uint32_t dormidoS = 0;   // segundos durmiendo seguidos (se reinicia al despertar con tráfico)
static volatile uint32_t ultimaRx = 0;
static const uint32_t SILENCIO_MS = 10 * 60 * 1000UL;
static void dormir(int vel) {
  velDormida = vel; digitalWrite(21, HIGH);
  uint32_t siesta = dormidoS < 3600 ? 30 : dormidoS < 86400 ? 120 : 600;
  dormidoS += siesta + 2;
  esp_sleep_enable_timer_wakeup((uint64_t)siesta * 1000000ULL);
  esp_deep_sleep_start();
}
uint32_t tramas = 0;
uint32_t ids[64]; uint32_t cuenta[64]; int nIds = 0;
uint32_t probOk[4], probErr[4]; uint32_t probVez[4];
uint32_t vueltas = 0;
WebServer web(80);
WiFiServer tcp(3333);
WiFiClient app;
// Resguardo (18-dic, pedido del usuario: "por si se cae el enlace"): las tramas quedan en la PSRAM (~450.000, unos
// 8 min a 930/s); 'escrito' es el número de secuencia de la próxima. Al reconectar, la app escribe en 6a1c0203-… la
// última secuencia que recibió y se le manda lo que faltó (más rápido que en vivo hasta ponerse al día).
struct __attribute__((packed)) Trama { uint32_t ms, id; uint8_t dlc, d[8]; };
uint32_t ANILLO = 4096;
Trama* anillo = nullptr; volatile uint32_t escrito = 0; uint32_t leido = 0;
TaskHandle_t tareaRx = nullptr;
static const BLEUUID SVC("6a1c0201-5c2e-4a8e-9d1f-0e5f2a7c3b10");
static const BLEUUID DAT("6a1c0202-5c2e-4a8e-9d1f-0e5f2a7c3b10");
static const BLEUUID CMD("6a1c0203-5c2e-4a8e-9d1f-0e5f2a7c3b10");
static BLECharacteristic datChr, cmdChr;
static volatile bool suscrito = false, wifiApagado = false;
static volatile uint16_t conn = 0, mtu = 23;
static BLEServer servidor;
static volatile bool pedirEnlace = false;
uint32_t leidoBle = 0;

// Resumen para el anuncio Bluetooth (22-dic, coordinación con el Sidekick): la sonda descifra lo básico y lo pone en
// el anuncio (datos de fabricante 0xFFFF, 'J', versión 1), que cualquiera lee sin conectarse. Así el Sidekick sabe el %,
// si carga, la potencia, los 12 V, la carga en curso (o la última, 30 min) y si el Moto está conectado (entonces él no
// hace nada). Señales: 0x44A b0 ÷2 = %; 0x236 V b4-5 ÷10, A (b6-7 − 3000) ÷10 (negativa = carga); 0x013 b6-7 ×0,01 A
// del cargador AC; 0x212 b5-6 ×0,00289 km/h; 0x210 b7 ÷10 = 12 V.
static volatile float rSoc = -1, rV = 0, rA = 0, rAc = 0, rVel = 0, r12 = 0;
static volatile uint32_t rDato = 0, rBatMs = 0, rAcMs = 0;
static volatile bool rCargando = false, rCargaFin = false;
static volatile float cKwh = 0, cSoc0 = -1; static volatile uint32_t cIni = 0, cFin = 0, cNoCarga = 0;
static void descifrar(uint32_t id, const uint8_t* d) {
  uint32_t ahora = millis(); rDato = ahora;
  switch (id) {
    case 0x44A: rSoc = d[0] / 2.0f; break;
    case 0x212: rVel = (d[5] * 256 + d[6]) * 0.00289f; break;
    case 0x210: if (d[7] > 50) r12 = d[7] / 10.0f; break;
    case 0x013: rAc = (d[6] * 256 + d[7]) * 0.01f; rAcMs = ahora; break;
    case 0x236: {
      float v = (d[4] * 256 + d[5]) / 10.0f, a = (d[6] * 256 + d[7] - 3000) / 10.0f;
      bool carga = (ahora - rAcMs < 5000 && rAc > 0.5f) || (a < -3 && rVel < 1);
      if (carga) {
        if (!rCargando && (cIni == 0 || rCargaFin)) { cIni = ahora; cKwh = 0; cSoc0 = rSoc; rCargaFin = false; }
        if (rBatMs && ahora - rBatMs < 5000 && a < 0) cKwh += -v * a / 1000.0f * (ahora - rBatMs) / 3600000.0f;
        cNoCarga = 0; cFin = ahora;
      } else if (rCargando || cNoCarga) {
        if (!cNoCarga) cNoCarga = ahora;
        if (ahora - cNoCarga > 120000 && cIni && !rCargaFin) rCargaFin = true;   // 2 min sin cargar: terminó
      }
      rCargando = carga; rV = v; rA = a; rBatMs = ahora;
      break;
    }
  }
}

static bool bleOk = false;
static void anunciar() {
  if (!bleOk) return;
  static uint8_t seq = 0;
  uint32_t ahora = millis();
  bool fresco = rDato && ahora - rDato < 10000;
  bool finReciente = rCargaFin && ahora - cFin < 30UL * 60000;
  uint8_t f = (encontrada >= 0 ? 1 : 0) | (fresco && rCargando ? 2 : 0) | (servidor.getConnectedCount() > 0 ? 4 : 0) | (finReciente ? 8 : 0) | (fresco ? 16 : 0);
  int16_t kw = (int16_t)(rV * rA / 100.0f), a10 = (int16_t)(rA * 10);
  uint16_t v10 = (uint16_t)(rV * 10), kwh = (uint16_t)(cKwh * 100), mins = cIni ? (uint16_t)(((rCargaFin ? cFin : ahora) - cIni) / 60000) : 0;
  uint8_t p[18] = {'J', 1, f, (uint8_t)(rSoc < 0 ? 255 : rSoc * 2), (uint8_t)kw, (uint8_t)(kw >> 8), (uint8_t)v10, (uint8_t)(v10 >> 8),
                   (uint8_t)a10, (uint8_t)(a10 >> 8), (uint8_t)(r12 * 10), (uint8_t)kwh, (uint8_t)(kwh >> 8), (uint8_t)mins, (uint8_t)(mins >> 8),
                   (uint8_t)(cSoc0 < 0 ? 255 : cSoc0 * 2), seq++, (uint8_t)(rDato ? min(255UL, (unsigned long)(ahora - rDato) / 1000) : 255)};
  BLEAdvertisementData ad; ad.setFlags(BLEAdvFlag::GeneralDisc | BLEAdvFlag::BrEdrNotSupported); ad.setManufacturerData(0xFFFF, p, sizeof p);
  BLEAdvertisementData sr; sr.addServiceUUID(SVC); sr.setName("CAT-CAN");
  BLEAdvertising adv = BLE.getAdvertising();
  adv.stop(); adv.setAdvertisementData(ad); adv.setScanResponseData(sr); adv.start();
}

static volatile char ordenBle[24] = {0};
static void iniciarBle() {
  BLE.setMTU(247);
  BTStatus st = BLE.begin("CAT-CAN");   // 25-dic: antes JAC-CAN (pedido del usuario)
  if (!st) { Serial.printf("BLE no arranca: %s\n", st.toString()); return; }
  BLEServer server = BLE.createServer(); servidor = server;
  server.onDisconnect([](BLEServer, const BLEConnInfo&, uint8_t) { suscrito = false; BLE.startAdvertising(); Serial.println("BLE: desconectado"); });
  BLEService svc = server.createService(SVC);
  datChr = svc.createCharacteristic(DAT, BLEProperty::Read | BLEProperty::Notify, BLEPermission::ReadOpen);
  cmdChr = svc.createCharacteristic(CMD, BLEProperty::Write | BLEProperty::WriteNR, BLEPermission::WriteOpen);
  cmdChr.onWrite([](BLECharacteristic& c, const BLEConnInfo&) {
    size_t n = 0; const uint8_t* v = c.getValue(&n);
    // 26-dic: órdenes de texto "#…" desde el Toolkit (el retomar son 4 bytes justos); se atienden en loop()
    if (n > 4 && v[0] == '#') { size_t k = n - 1 < sizeof(ordenBle) - 1 ? n - 1 : sizeof(ordenBle) - 1; memcpy((void*)ordenBle, v + 1, k); ordenBle[k] = 0; return; }
    if (n < 4) return;
    uint32_t ult; memcpy(&ult, v, 4);
    uint32_t desde = ult + 1;
    if (ult == 0xFFFFFFFF || desde > escrito) desde = escrito;                // sin historia: desde ahora
    else if (escrito - desde > ANILLO) desde = escrito - ANILLO;              // pidió algo que ya se sobrescribió
    leidoBle = desde;
    Serial.printf("BLE: la app retoma desde %u (faltan %u)\n", (unsigned)desde, (unsigned)(escrito - desde));
  });
  datChr.onSubscribe([](BLECharacteristic&, const BLEConnInfo& c, uint16_t v) {
    conn = c.getHandle(); mtu = c.getMTU(); suscrito = v & 1; leidoBle = escrito; pedirEnlace = suscrito;
    Serial.printf("BLE: suscrito=%d mtu=%u\n", (int)suscrito, (unsigned)mtu);
  });
  server.start();
  server.advertiseOnDisconnect(true);
  bleOk = true; anunciar();
  Serial.println("BLE listo: CAT-CAN");
}

static void estadoBle(const char* txt) {
  if (!suscrito) return;
  uint8_t b[100]; b[0] = 'E'; int n = strlen(txt); if (n > 98) n = 98; memcpy(b + 1, txt, n);
  datChr.notify(conn, b, n + 1);
}

// 26-dic: actualización por Wi-Fi (sin USB). Solo con la ventana abierta (orden "ota" por Bluetooth o USB, 10 min):
// prende el AP JAC-CAN y acepta POST /ota con el .bin (tools/sonda_ota.py desde el PC).
static uint32_t otaHasta = 0;
static bool otaAbierta() { return otaHasta && (int32_t)(otaHasta - millis()) > 0; }
static void decir(const char* fmt, ...);
static void abrirOta() {
  otaHasta = millis() + 600000UL;
  if (wifiApagado) { WiFi.mode(WIFI_AP); WiFi.softAP("JAC-CAN"); wifiApagado = false; }
  decir("Actualizacion abierta 10 min: wifi JAC-CAN, http://192.168.4.1/ota");
}
static void finOta() {
  bool ok = !Update.hasError();
  web.send(200, "text/plain", ok ? "OK: la sonda se reinicia con el firmware nuevo" : "FALLA al grabar");
  decir(ok ? "Actualizacion: OK, reinicio" : "Actualizacion: FALLA");
  if (ok) { delay(500); ESP.restart(); }
}
static void subidaOta() {
  HTTPUpload& u = web.upload();
  if (!otaAbierta()) return;
  if (u.status == UPLOAD_FILE_START) { Serial.printf("OTA: %s\n", u.filename.c_str()); Update.begin(UPDATE_SIZE_UNKNOWN); }
  else if (u.status == UPLOAD_FILE_WRITE) Update.write(u.buf, u.currentSize);
  else if (u.status == UPLOAD_FILE_END) Update.end(true);
}

static void atenderBle() {
  if (!suscrito) { leidoBle = escrito; return; }
  if (!wifiApagado && !otaAbierta()) { wifiApagado = true; WiFi.softAPdisconnect(true); WiFi.mode(WIFI_OFF); Serial.println("wifi apagado (app por Bluetooth)"); }
  if (pedirEnlace) {   // 2 Mbps e intervalo de 7,5–15 ms: más tramas por segundo
    pedirEnlace = false;
    servidor.setPhy(conn, BLEPhy::PHY_2M, BLEPhy::PHY_2M);
    BLEConnParams cp{6, 12, 0, 400}; servidor.updateConnParams(conn, cp);
  }
  if (escrito - leidoBle > ANILLO) leidoBle = escrito - ANILLO;
  int porPaquete = ((mtu > 23 ? mtu : 23) - 3 - 9) / 12; if (porPaquete < 1) porPaquete = 1; if (porPaquete > 20) porPaquete = 20;
  static uint32_t ultimoEnvio = 0;
  for (int vuelta = 0; vuelta < 40; vuelta++) {
    uint32_t hay = escrito - leidoBle;
    if (hay == 0 || (hay < (uint32_t)porPaquete && millis() - ultimoEnvio < 100)) break;   // paquetes llenos, o lo que haya cada 100 ms
    int cuantos = hay < (uint32_t)porPaquete ? hay : porPaquete;
    uint8_t b[9 + 20 * 12]; b[0] = 'T';
    uint32_t sec = leidoBle, base = anillo[leidoBle % ANILLO].ms; memcpy(b + 1, &sec, 4); memcpy(b + 5, &base, 4);
    int n = 9, k = 0;
    for (; k < cuantos; k++) {
      const Trama& t = anillo[(leidoBle + k) % ANILLO];
      uint16_t dt = t.ms - base, idd = (t.id & 0x7FF) | (t.dlc << 11);
      memcpy(b + n, &dt, 2); memcpy(b + n + 2, &idd, 2); memset(b + n + 4, 0, 8); memcpy(b + n + 4, t.d, t.dlc); n += 12;
    }
    if (!datChr.notify(conn, b, n)) break;      // sin espacio en el Bluetooth: se reintenta en la próxima vuelta
    leidoBle += k; ultimoEnvio = millis();
  }
}

static twai_timing_config_t tiempo(int i) {
  switch (i) {
    case 0: return TWAI_TIMING_CONFIG_500KBITS();
    case 1: return TWAI_TIMING_CONFIG_250KBITS();
    case 2: return TWAI_TIMING_CONFIG_125KBITS();
    default: return TWAI_TIMING_CONFIG_1MBITS();
  }
}

static bool iniciar(int i) {
  twai_general_config_t g = TWAI_GENERAL_CONFIG_DEFAULT(CAN_TX, CAN_RX, TWAI_MODE_LISTEN_ONLY);
  g.rx_queue_len = 1024;
  twai_timing_config_t t = tiempo(i);
  twai_filter_config_t f = TWAI_FILTER_CONFIG_ACCEPT_ALL();
  if (twai_driver_install(&g, &t, &f) != ESP_OK) return false;
  return twai_start() == ESP_OK;
}
static void parar() { twai_stop(); twai_driver_uninstall(); }

static int anotar(uint32_t id) {
  for (int k = 0; k < nIds; k++) if (ids[k] == id) { cuenta[k]++; return k; }
  if (nIds < 64) { cuenta[nIds] = 1; ids[nIds] = id; return nIds++; }
  return -1;
}
// Solo cambios (18-dic: por Bluetooth no alcanzaban las ~930 tramas/s): de cada ID se guarda la trama si sus datos
// cambiaron o si pasó 1 s desde la última guardada. Las repetidas idénticas son casi todo el tráfico.
uint8_t ultDatos[64][8]; uint8_t ultDlc[64]; uint32_t ultMs[64];

static void pagina() {
  String h = "<!DOCTYPE html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width'>"
             "<meta http-equiv='refresh' content='2'><title>Sonda CAN</title><style>body{font-family:sans-serif;font-size:20px;margin:16px}"
             "td,th{padding:4px 10px;text-align:right}.si{color:#080;font-weight:bold}.no{color:#a00}</style></head><body>";
  h += "<h2>Sonda CAN (solo escucha)</h2>";
  if (encontrada >= 0) h += "<p class='si'>BUS ENCONTRADO a " + String(NOMBRES[encontrada]) + ": " + String(tramas) + " tramas, " + String(nIds) + " IDs</p>";
  else h += "<p class='no'>Buscando… sin tramas todavía (vuelta " + String(vueltas) + ")</p>";
  h += "<table><tr><th>velocidad</th><th>tramas (2 s)</th><th>errores rx</th><th>hace</th></tr>";
  for (int i = 0; i < 4; i++) h += "<tr><td>" + String(NOMBRES[i]) + "</td><td>" + String(probOk[i]) + "</td><td>" + String(probErr[i]) + "</td><td>" +
                               (probVez[i] ? String((millis() - probVez[i]) / 1000) + " s" : "—") + "</td></tr>";
  h += "</table>";
  if (nIds) {
    h += "<h3>IDs vistos</h3><table><tr><th>ID</th><th>veces</th></tr>";
    for (int k = 0; k < nIds; k++) { char b[12]; snprintf(b, sizeof b, "%03X", (unsigned)ids[k]); h += "<tr><td>" + String(b) + "</td><td>" + String(cuenta[k]) + "</td></tr>"; }
    h += "</table>";
  }
  h += "<p style='color:#666;font-size:15px'>Errores rx altos con 0 tramas = hay bus pero a otra velocidad, o CANH/CANL invertidos. Todo en 0 = ese par no es CAN.</p></body></html>";
  web.send(200, "text/html", h);
}

static void imprimirGuardado() {
  pref.begin("sonda", true);
  int v = pref.getInt("vel", -1);
  if (v < 0) Serial.println("Sonda CAN: todavía no ha encontrado un bus.");
  else Serial.printf("Último hallazgo: %s, %u tramas, %d IDs: %s\n", NOMBRES[v], pref.getUInt("tramas", 0), pref.getInt("nids", 0), pref.getString("ids", "").c_str());
  pref.end();
}

static void guardar() {
  String s; for (int k = 0; k < nIds; k++) { char b[12]; snprintf(b, sizeof b, "%03X ", (unsigned)ids[k]); s += b; }
  pref.begin("sonda", false);
  pref.putInt("vel", encontrada); pref.putUInt("tramas", tramas); pref.putInt("nids", nIds); pref.putString("ids", s);
  pref.end();
}

static void recibir(void*) {
  twai_message_t m;
  for (;;) {
    if (twai_receive(&m, pdMS_TO_TICKS(100)) != ESP_OK) { vTaskDelay(1); continue; }
    tramas++; ultimaRx = millis(); int k = anotar(m.identifier);
    if (m.data_length_code == 8) descifrar(m.identifier, m.data);
    uint8_t dlc = m.data_length_code > 8 ? 8 : m.data_length_code; uint32_t ahora = millis();
    if (k >= 0) {
      if (ultMs[k] && ultDlc[k] == dlc && !memcmp(ultDatos[k], m.data, dlc) && ahora - ultMs[k] < 1000) continue;
      memcpy(ultDatos[k], m.data, dlc); ultDlc[k] = dlc; ultMs[k] = ahora;
    }
    Trama& t = anillo[escrito % ANILLO]; t.ms = millis(); t.id = m.identifier; t.dlc = m.data_length_code > 8 ? 8 : m.data_length_code;
    memcpy(t.d, m.data, t.dlc); escrito++;
  }
}

static void atenderApp() {
  if (!app || !app.connected()) { WiFiClient c = tcp.available(); if (c) { app = c; leido = escrito; Serial.println("App conectada"); } }
  if (!app || !app.connected()) { leido = escrito; return; }
  if (escrito - leido > ANILLO) leido = escrito - ANILLO;   // la app se atrasó: se pierden las más viejas
  static char b[1400]; int n = 0;
  while (leido != escrito && n < (int)sizeof b - 40) {
    const Trama& t = anillo[leido % ANILLO]; leido++;
    n += snprintf(b + n, sizeof b - n, "%lu,%03lX,%u,", (unsigned long)t.ms, (unsigned long)t.id, t.dlc);
    for (int k = 0; k < t.dlc; k++) n += snprintf(b + n, sizeof b - n, "%02X", t.d[k]);
    b[n++] = '\n';
  }
  if (n) app.write((const uint8_t*)b, n);
}

void setup() {
  // Despertó de la siesta: escucha un momento; sin tráfico, vuelve a dormir sin prender wifi ni Bluetooth
  if (esp_sleep_get_wakeup_cause() == ESP_SLEEP_WAKEUP_TIMER && velDormida >= 0) {
    uint32_t ok = 0;
    if (iniciar(velDormida)) { uint32_t t0 = millis(); twai_message_t m; while (millis() - t0 < 1500) if (twai_receive(&m, pdMS_TO_TICKS(50)) == ESP_OK) ok++; parar(); }
    if (ok < 5) dormir(velDormida);
  }
  dormidoS = 0;
  if (psramFound()) { ANILLO = 450000; anillo = (Trama*)ps_malloc(ANILLO * sizeof(Trama)); }
  if (!anillo) { ANILLO = 4096; anillo = (Trama*)malloc(ANILLO * sizeof(Trama)); }
  pinMode(LED, OUTPUT); digitalWrite(LED, HIGH);
  Serial.begin(115200); delay(1500);
  imprimirGuardado();
  Serial.printf("Motivo del reinicio: %d (1 encendido, 3 software, 4 excepción, 5/6/7 watchdog, 9 bajo voltaje)\n", (int)esp_reset_reason());
  WiFi.mode(WIFI_AP); WiFi.softAP("JAC-CAN");
  web.on("/", pagina); web.on("/ota", HTTP_POST, [] { if (!otaAbierta()) { web.send(403, "text/plain", "cerrada: manda la orden ota"); return; } finOta(); }, subidaOta); web.begin(); tcp.begin(); tcp.setNoDelay(true);
  Serial.println("Wifi JAC-CAN listo: http://192.168.4.1");
  iniciarBle();
  Serial.printf("Resguardo: %u tramas (%s)\n", (unsigned)ANILLO, ANILLO > 4096 ? "PSRAM" : "sin PSRAM");
}

// Mensaje por USB y, si el Toolkit está conectado, como aviso 'E' (respuesta a las órdenes por Bluetooth)
static void decir(const char* fmt, ...) {
  char b[160]; va_list a; va_start(a, fmt); vsnprintf(b, sizeof b, fmt, a); va_end(a);
  Serial.println(b); estadoBle(b);
}

static void autoprueba() {
  decir("Autoprueba: mandando 10 tramas por el SN65HVD230 (sin conectar al auto)...");
  if (encontrada >= 0) { parar(); encontrada = -1; }
  twai_general_config_t g = TWAI_GENERAL_CONFIG_DEFAULT(CAN_TX, CAN_RX, TWAI_MODE_NO_ACK);
  twai_timing_config_t t = TWAI_TIMING_CONFIG_500KBITS();
  twai_filter_config_t f = TWAI_FILTER_CONFIG_ACCEPT_ALL();
  if (twai_driver_install(&g, &t, &f) != ESP_OK || twai_start() != ESP_OK) { decir("Autoprueba: el controlador no inicia"); return; }
  int env = 0, rec = 0;
  for (int k = 0; k < 10; k++) {
    twai_message_t m = {}; m.identifier = 0x7A0 + k; m.data_length_code = 2; m.data[0] = 0xCA; m.data[1] = k; m.self = 1;
    if (twai_transmit(&m, pdMS_TO_TICKS(100)) == ESP_OK) env++;
    twai_message_t r; if (twai_receive(&r, pdMS_TO_TICKS(100)) == ESP_OK && r.identifier == m.identifier) rec++;
  }
  twai_status_info_t st; twai_get_status_info(&st);
  decir("Autoprueba: enviadas %d, recibidas de vuelta %d, errores tx %u rx %u, estado %d", env, rec, st.tx_error_counter, st.rx_error_counter, (int)st.state);
  if (rec >= 9) decir("Autoprueba: OK, el cableado XIAO <-> SN65HVD230 está bien.");
  else if (env == 0 || st.tx_error_counter > 100) decir("Autoprueba: FALLA al transmitir: revisa D6->CTX, 3V3 y GND del SN65HVD230.");
  else decir("Autoprueba: FALLA al recibir: revisa D7->CRX (¿CTX y CRX invertidos?).");
  parar();
}

// Simulación (25-dic, pedido del usuario: probar todo antes de ir al auto). SOLO a pedido por USB ("simular"), nunca en
// el auto: transmite. Durante 2 min manda por el SN65HVD230 tramas con autorrecepción (batería 350,0 V y 10,0 A de
// descarga = 3,5 kW; 12 V = 12,8) que vuelven por CRX y siguen el camino normal: tarea rx → Bluetooth → Toolkit (barrita).
// Sin SOC ni velocidad a propósito: el Toolkit guarda el último SOC como lectura real y la velocidad haría partir un viaje.
static volatile uint32_t simFin = 0;
static void simular() {
  if (encontrada >= 0) { parar(); encontrada = -1; }
  twai_general_config_t g = TWAI_GENERAL_CONFIG_DEFAULT(CAN_TX, CAN_RX, TWAI_MODE_NO_ACK);
  g.rx_queue_len = 1024;
  twai_timing_config_t t = TWAI_TIMING_CONFIG_500KBITS();
  twai_filter_config_t f = TWAI_FILTER_CONFIG_ACCEPT_ALL();
  if (twai_driver_install(&g, &t, &f) != ESP_OK || twai_start() != ESP_OK) { decir("Simular: el controlador no inicia"); return; }
  encontrada = 0; simFin = millis() + 120000; ultimaRx = millis();
  decir("Simular: 2 min de tramas de prueba (3,5 kW, 12,8 V) por el SN65HVD230 -> Bluetooth");
}
static void simularPaso() {
  static uint32_t ult = 0;
  if (millis() - ult < 100) return;
  ult = millis();
  twai_message_t m = {}; m.data_length_code = 8; m.self = 1;
  m.identifier = 0x236; m.data[4] = 3500 >> 8; m.data[5] = 3500 & 0xFF; m.data[6] = 3100 >> 8; m.data[7] = 3100 & 0xFF;
  twai_transmit(&m, pdMS_TO_TICKS(20));
  twai_message_t v = {}; v.data_length_code = 8; v.self = 1; v.identifier = 0x210; v.data[7] = 128;
  twai_transmit(&v, pdMS_TO_TICKS(20));
}

// Diagnóstico sin CAN (a pedido, "diagnostico"): CTX alto/bajo a mano y se lee CRX (con pulldown: suelto = 0).
// Transceptor sano y alimentado: CTX 1 → CRX 1 (recesivo); CTX 0 → CRX 0 (dominante, vuelve el eco).
static void diagnostico() {
  if (encontrada >= 0) { parar(); encontrada = -1; }
  pinMode(CAN_TX, OUTPUT); pinMode(CAN_RX, INPUT_PULLDOWN);
  for (int v : {1, 0, 1, 0}) { digitalWrite(CAN_TX, v); delay(20); decir("Diagnóstico: CTX=%d → CRX=%d", v, digitalRead(CAN_RX)); }
  pinMode(CAN_RX, INPUT_PULLUP); digitalWrite(CAN_TX, 1); delay(20); decir("Diagnóstico: CRX con pullup (CTX=1) = %d", digitalRead(CAN_RX));
  pinMode(CAN_TX, INPUT); pinMode(CAN_RX, INPUT);
}

// Busca dónde quedaron CTX/CRX ("buscar"): cada pin libre hace de CTX (alto/bajo) y se miran los demás con pulldown.
// Se omiten D2–D5 (ultrasónico e I2C de la protoboard).
static void buscar() {
  if (encontrada >= 0) { parar(); encontrada = -1; }
  const int g[] = {1, 2, 43, 44, 7, 8, 9}; const char* n[] = {"D0", "D1", "D6", "D7", "D8", "D9", "D10"};
  for (int i = 0; i < 7; i++) {
    for (int k = 0; k < 7; k++) pinMode(g[k], INPUT_PULLDOWN);
    pinMode(g[i], OUTPUT);
    for (int k = 0; k < 7; k++) if (k != i) {
      digitalWrite(g[i], 1); delay(5); int a = digitalRead(g[k]);
      digitalWrite(g[i], 0); delay(5); int b = digitalRead(g[k]);
      if (a == 1 && b == 0) decir("Buscar: %s sigue a %s (eco: ese par es CTX→CRX)", n[k], n[i]);
    }
  }
  for (int k = 0; k < 7; k++) { pinMode(g[k], INPUT_PULLUP); delay(2); int u = digitalRead(g[k]); pinMode(g[k], INPUT_PULLDOWN); delay(2); int d = digitalRead(g[k]);
    decir("Buscar: %s %s", n[k], u == d ? (u ? "con señal ALTA (algo lo maneja)" : "con señal BAJA (algo lo maneja)") : "suelto"); }
  for (int k = 0; k < 7; k++) pinMode(g[k], INPUT);
  decir("Buscar: fin");
}

// 26-dic: órdenes por Bluetooth desde el Toolkit. Las que transmiten o mueven CTX solo sin bus: antes se escucha
// 1,6 s (500k y 250k); con cualquier trama o error de bus se rechazan (en el auto la sonda solo escucha).
static bool hayTrafico() {
  for (int i = 0; i < 2; i++) {
    if (!iniciar(i)) continue;
    uint32_t ok = 0, t0 = millis(); twai_message_t m;
    while (millis() - t0 < 800) if (twai_receive(&m, pdMS_TO_TICKS(50)) == ESP_OK) ok++;
    twai_status_info_t st; twai_get_status_info(&st); parar();
    if (ok || st.rx_error_counter) return true;
  }
  return false;
}
static void pruebaI2C();
static void ordenRemota(const char* o) {
  if (!strcmp(o, "ota")) { abrirOta(); return; }
  if (!strcmp(o, "estado")) { decir("Sonda: bus %s, wifi %s, motivo reinicio %d", encontrada >= 0 ? NOMBRES[encontrada] : "no", wifiApagado ? "apagado" : "JAC-CAN", (int)esp_reset_reason()); return; }
  bool conocida = !strcmp(o, "autoprueba") || !strcmp(o, "simular") || !strcmp(o, "diagnostico") || !strcmp(o, "buscar") || !strcmp(o, "i2c");
  if (!conocida) { decir("Orden desconocida: %s", o); return; }
  if (strcmp(o, "i2c")) {
    if (encontrada >= 0 && !simFin) { decir("Orden %s rechazada: hay bus CAN (la sonda solo escucha en el auto)", o); return; }
    if (simFin) { decir("Orden %s rechazada: simulacion en curso", o); return; }
    decir("Orden %s: escuchando 2 s que no haya bus...", o);
    if (hayTrafico()) { decir("Orden %s rechazada: hay trafico CAN (la sonda solo escucha en el auto)", o); return; }
  }
  if (!strcmp(o, "autoprueba")) autoprueba(); else if (!strcmp(o, "simular")) simular();
  else if (!strcmp(o, "diagnostico")) diagnostico(); else if (!strcmp(o, "buscar")) buscar(); else pruebaI2C();
}

// Prueba de los sensores de la protoboard 2 (21-dic, "i2c" por USB): busca en el bus I2C (D4 = SDA, D5 = SCL) y lee
// el identificador de cada uno: ADXL345 0x53 (reg 0x00 = 0xE5), BMP280 0x76/0x77 (reg 0xD0 = 0x58; 0x60 = BME280),
// MPU6050/GY-521 0x68/0x69 (reg 0x75 = 0x68). Solo lee.
static int leeReg(uint8_t dir, uint8_t reg) {
  Wire.beginTransmission(dir); Wire.write(reg); if (Wire.endTransmission(false)) return -1;
  if (Wire.requestFrom((int)dir, 1) != 1) return -1; return Wire.read();
}
static void pruebaI2C() {
  Wire.begin(5, 6, 100000);
  int n = 0;
  for (uint8_t a = 1; a < 127; a++) { Wire.beginTransmission(a); if (Wire.endTransmission() == 0) { Serial.printf("I2C: responde 0x%02X\n", a); n++; } }
  Serial.printf("I2C: %d dispositivos\n", n);
  int v;
  v = leeReg(0x53, 0x00); Serial.printf("ADXL345 (0x53): id 0x%02X %s\n", v & 0xFF, v == 0xE5 ? "OK" : (v < 0 ? "no responde" : "id inesperado"));
  for (uint8_t a : {0x76, 0x77}) { v = leeReg(a, 0xD0); if (v >= 0) Serial.printf("BMP280 (0x%02X): id 0x%02X %s\n", a, v, v == 0x58 ? "OK (BMP280)" : v == 0x60 ? "OK (es BME280)" : "id inesperado"); }
  if (leeReg(0x76, 0xD0) < 0 && leeReg(0x77, 0xD0) < 0) Serial.println("BMP280: no responde");
  for (uint8_t a : {0x68, 0x69}) { v = leeReg(a, 0x75); if (v >= 0) Serial.printf("GY-521 (0x%02X): WHO_AM_I 0x%02X %s\n", a, v, v == 0x68 ? "OK" : "clon (id distinto, puede andar igual)"); }
  if (leeReg(0x68, 0x75) < 0 && leeReg(0x69, 0x75) < 0) Serial.println("GY-521: no responde");
  Serial.println("I2C: fin");
}

void loop() {
  web.handleClient();
  { static uint32_t ultAnuncio = 0; if (millis() - ultAnuncio > 2000) { ultAnuncio = millis(); anunciar(); } }
  if (ordenBle[0]) { char o[24]; strncpy(o, (const char*)ordenBle, 23); o[23] = 0; ordenBle[0] = 0; ordenRemota(o); }
  if (Serial.available() && Serial.peek() == 'b') { Serial.readStringUntil('\n'); buscar(); }
  if (Serial.available()) { String c = Serial.readStringUntil('\n'); c.trim(); if (c == "autoprueba") autoprueba(); else if (c == "diagnostico") diagnostico(); else if (c == "i2c") pruebaI2C(); else if (c == "simular") simular(); else if (c == "ota") abrirOta(); }
  if (encontrada < 0) {
    for (int i = 0; i < 4 && encontrada < 0; i++) {
      digitalWrite(LED, LOW); delay(60); digitalWrite(LED, HIGH);
      if (!iniciar(i)) { Serial.printf("%s: no inicia el controlador\n", NOMBRES[i]); continue; }
      uint32_t ok = 0, t0 = millis(); twai_message_t m;
      while (millis() - t0 < 2000) { web.handleClient(); if (twai_receive(&m, pdMS_TO_TICKS(50)) == ESP_OK) { ok++; anotar(m.identifier); } }
      twai_status_info_t st; twai_get_status_info(&st);
      probOk[i] = ok; probErr[i] = st.rx_error_counter; probVez[i] = millis();
      Serial.printf("%s: %u tramas, errores rx %u, bus %s\n", NOMBRES[i], ok, st.rx_error_counter, st.state == TWAI_STATE_RUNNING ? "ok" : "con error");
      { char e[90]; snprintf(e, sizeof e, "buscando el bus: %s %u tramas, %u errores", NOMBRES[i], ok, st.rx_error_counter); estadoBle(e); }
      if (ok >= 20 && st.rx_error_counter < 50) {
        encontrada = i; tramas = ok; Serial.printf("¡Bus encontrado a %s!\n", NOMBRES[i]);
        // 18-dic: en el auto el wifi solo estorba al Bluetooth (comparten la radio): se apaga al encontrar el bus
        if (!wifiApagado) { wifiApagado = true; WiFi.softAPdisconnect(true); WiFi.mode(WIFI_OFF); Serial.println("wifi apagado (bus encontrado)"); }
      }
      else { parar(); nIds = 0; }
    }
    vueltas++;
    if (encontrada >= 0) { guardar(); ultimaRx = millis(); }
    else if (millis() > SILENCIO_MS && !Serial && !suscrito && !otaAbierta()) dormir(0);   // auto apagado desde el comienzo: a dormir (despierta a 500k)
    return;
  }
  // Bus encontrado: la tarea recibe; aquí la app, la página y el LED (sin bloquear)
  if (!tareaRx) xTaskCreatePinnedToCore(recibir, "rx", 4096, nullptr, 5, &tareaRx, 0);
  if (simFin) {
    if ((int32_t)(millis() - simFin) < 0) simularPaso();
    else {   // reinicio limpio: apagar el controlador con la tarea rx esperando la dejaba colgada (la 2.ª simulación no recibía)
      Serial.println("Simular: fin (la sonda se reinicia)"); Serial.flush(); delay(100); ESP.restart();
    }
  }
  atenderApp();
  atenderBle();
  static uint32_t ultimoLed = 0, ultimoGuardado = 0; static int fase = 0;
  uint32_t ahora = millis();
  if (fase == 0 && ahora - ultimoLed > 3000) { fase = 1; ultimoLed = ahora; }
  if (fase > 0) {   // N parpadeos: 150 ms prendido, 250 ms apagado
    int k = (ahora - ultimoLed) / 400, dentro = (ahora - ultimoLed) % 400;
    if (k > encontrada) { fase = 0; digitalWrite(LED, HIGH); Serial.printf("%s: %u tramas, %d IDs\n", NOMBRES[encontrada], tramas, nIds); }
    else digitalWrite(LED, dentro < 150 ? LOW : HIGH);
  }
  if (millis() - ultimoGuardado > 10000) { ultimoGuardado = millis(); guardar(); }
  if (millis() - ultimaRx > SILENCIO_MS && !Serial && !otaAbierta()) { guardar(); Serial.println("bus en silencio: a dormir"); dormir(encontrada); }
}
