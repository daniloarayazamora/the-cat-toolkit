// XIAO ESP32-S3 + MPU6050 (GY-521) + BMP280 por I2C (10-dic): primera prueba en el escritorio.
// Conexión (los dos módulos al mismo bus): 3V3 → VCC de ambos, GND → GND, D4 (GPIO5) → SDA, D5 (GPIO6) → SCL.
// Escribe por USB (115200) cada 200 ms: aceleración (m/s²), giro (°/s), inclinación (grados), presión (hPa), °C.
// Sin librerías: registros directos (MPU6050 en 0x68/0x69, BMP280 en 0x76/0x77, ADXL345 en 0x53/0x1D).
// "Engendro" (11-dic, pedido del usuario): con un ADXL345 (GY-291) en el bus, la aceleración sale de él y del GY-521
// (clon con el acelerómetro malo) solo el giroscopio. Sin ADXL345, todo del MPU como antes.
#include <Wire.h>
#include <math.h>
#include <BLE.h>

// Bluetooth LE hacia el Moto (10-dic): "JAC-Sensores", servicio 6a1c0101-…, notificaciones de texto en 6a1c0102-… cada
// 200 ms: "S,<ms>,<hPa>,<°C>,<ax>,<ay>,<az>,<gx>,<gy>,<gz>,<cm>" (m/s², °/s; vacío lo que no haya). Igual que JAC-Cam (GATT).
static const BLEUUID SVC("6a1c0101-5c2e-4a8e-9d1f-0e5f2a7c3b10");
static const BLEUUID DAT("6a1c0102-5c2e-4a8e-9d1f-0e5f2a7c3b10");
static BLECharacteristic datChr;
static volatile bool suscrito = false;
static volatile uint16_t conn = 0;

static void startBle() {
  BTStatus st = BLE.begin("JAC-Sensores");
  if (!st) { Serial.printf("BLE no arranca: %s\n", st.toString()); return; }
  BLEServer server = BLE.createServer();
  server.onDisconnect([](BLEServer, const BLEConnInfo&, uint8_t) { suscrito = false; BLE.startAdvertising(); Serial.println("BLE: desconectado"); });
  BLEService svc = server.createService(SVC);
  datChr = svc.createCharacteristic(DAT, BLEProperty::Read | BLEProperty::Notify, BLEPermission::ReadOpen);
  datChr.onSubscribe([](BLECharacteristic&, const BLEConnInfo& c, uint16_t v) { conn = c.getHandle(); suscrito = v & 1; Serial.printf("BLE: suscrito=%d\n", (int)suscrito); });
  server.start();
  BLEAdvertising adv = BLE.getAdvertising();
  adv.addServiceUUID(SVC);
  adv.setName("JAC-Sensores");
  adv.start();
  Serial.println("BLE listo: JAC-Sensores");
}

// Últimos valores para el Moto (NAN = no hay)
static float vCm = NAN;
static float vHpa = NAN, vC = NAN, vA[3] = {NAN, NAN, NAN}, vG[3] = {NAN, NAN, NAN};
static void enviar() {
  static uint32_t ultimo = 0;
  if (!suscrito || millis() - ultimo < 200) return;
  ultimo = millis();
  char b[160]; int n = snprintf(b, sizeof b, "S,%lu", (unsigned long)millis());
  float v[9] = {vHpa, vC, vA[0], vA[1], vA[2], vG[0], vG[1], vG[2], vCm};
  for (int i = 0; i < 9; i++) n += isnan(v[i]) ? snprintf(b + n, sizeof b - n, ",") : snprintf(b + n, sizeof b - n, i < 2 ? ",%.2f" : ",%.2f", v[i]);
  datChr.notify(conn, (const uint8_t*)b, n);
}

static uint8_t mpu = 0, bmp = 0, adx = 0;

// HC-SR04 (10-dic): TRIG en D2 (GPIO3), ECHO en D3 (GPIO4). Alimentado con 3V3 (ECHO a 5 V dañaría la XIAO).
// Mediana de 5 disparos cada 60 ms; distancia en cm, NAN si no hay eco (nada a menos de ~4 m o sensor ausente).
static const int TRIG = 3, ECHO = 4;
static float distancia() {
  float v[5]; int n = 0;
  for (int i = 0; i < 5; i++) {
    digitalWrite(TRIG, LOW); delayMicroseconds(3);
    digitalWrite(TRIG, HIGH); delayMicroseconds(10); digitalWrite(TRIG, LOW);
    unsigned long us = pulseIn(ECHO, HIGH, 25000);   // 25 ms ≈ 4,3 m
    if (us > 0) v[n++] = us / 58.0f;
    delay(12);
  }
  if (!n) return NAN;
  for (int i = 1; i < n; i++) for (int j = i; j > 0 && v[j] < v[j - 1]; j--) { float t = v[j]; v[j] = v[j - 1]; v[j - 1] = t; }
  return v[n / 2];
}
static int sda0 = -1, scl0 = -1;

static bool hay(uint8_t a) { Wire.beginTransmission(a); return Wire.endTransmission() == 0; }
static void w8(uint8_t a, uint8_t r, uint8_t v) { Wire.beginTransmission(a); Wire.write(r); Wire.write(v); Wire.endTransmission(); }
static bool leer(uint8_t a, uint8_t r, uint8_t *b, int n) {
  Wire.beginTransmission(a); Wire.write(r);
  if (Wire.endTransmission(false) != 0) return false;
  if (Wire.requestFrom((int)a, n) != n) return false;
  for (int i = 0; i < n; i++) b[i] = Wire.read();
  return true;
}

// BMP280: calibración de fábrica (datasheet 3.11)
static uint16_t cT1, cP1; static int16_t cT2, cT3, cP2, cP3, cP4, cP5, cP6, cP7, cP8, cP9;
static bool bmpInit() {
  uint8_t id; if (!leer(bmp, 0xD0, &id, 1)) return false;
  Serial.printf("BMP280 en 0x%02X, id 0x%02X (%s)\n", bmp, id, id == 0x58 ? "BMP280" : id == 0x60 ? "BME280" : "otro");
  uint8_t c[24]; if (!leer(bmp, 0x88, c, 24)) return false;
  auto u = [&](int i) { return (uint16_t)(c[i] | c[i + 1] << 8); };
  cT1 = u(0); cT2 = u(2); cT3 = u(4); cP1 = u(6); cP2 = u(8); cP3 = u(10); cP4 = u(12); cP5 = u(14); cP6 = u(16); cP7 = u(18); cP8 = u(20); cP9 = u(22);
  w8(bmp, 0xF5, 0x10);   // filtro x16, sin espera
  w8(bmp, 0xF4, 0xB7);   // temp x16, presión x16, modo normal
  return true;
}
static bool bmpLeer(float &hpa, float &c) {
  uint8_t d[6]; if (!leer(bmp, 0xF7, d, 6)) return false;
  int32_t ap = (d[0] << 12) | (d[1] << 4) | (d[2] >> 4), at = (d[3] << 12) | (d[4] << 4) | (d[5] >> 4);
  double v1 = (at / 16384.0 - cT1 / 1024.0) * cT2, v2 = (at / 131072.0 - cT1 / 8192.0); v2 = v2 * v2 * cT3;
  double tf = v1 + v2; c = tf / 5120.0;
  v1 = tf / 2.0 - 64000.0; v2 = v1 * v1 * cP6 / 32768.0; v2 += v1 * cP5 * 2.0; v2 = v2 / 4.0 + cP4 * 65536.0;
  v1 = (cP3 * v1 * v1 / 524288.0 + cP2 * v1) / 524288.0; v1 = (1.0 + v1 / 32768.0) * cP1;
  if (v1 == 0) return false;
  double p = 1048576.0 - ap; p = (p - v2 / 4096.0) * 6250.0 / v1;
  v1 = cP9 * p * p / 2147483648.0; v2 = p * cP8 / 32768.0; p += (v1 + v2 + cP7) / 16.0;
  hpa = p / 100.0; return true;
}

static bool mpuInit() {
  uint8_t id; if (!leer(mpu, 0x75, &id, 1)) return false;
  Serial.printf("MPU6050 en 0x%02X, WHO_AM_I 0x%02X\n", mpu, id);
  // Reinicio completo (algunos clones 0x72 arrancan con el acelerómetro mal): chip, y luego rutas de señal
  w8(mpu, 0x6B, 0x80); delay(100);
  w8(mpu, 0x68, 0x07); delay(100);
  w8(mpu, 0x6A, 0x01); delay(50);   // USER_CTRL: limpia los registros de los sensores
  w8(mpu, 0x6C, 0x00);              // PWR_MGMT_2: todos los ejes activos
  w8(mpu, 0x1D, 0x03);              // ACCEL_CONFIG2 (si es tipo MPU6500): filtro 44 Hz
  w8(mpu, 0x6B, 0x01);   // despierto, reloj del giroscopio
  w8(mpu, 0x1A, 0x03);   // filtro ~44 Hz
  w8(mpu, 0x1B, 0x08);   // ±500 °/s
  w8(mpu, 0x1C, 0x18);   // ±16 g (prueba: el clon satura en Y)
  return true;
}

// ADXL345: id 0xE5; resolución completa ±16 g (3,9 mg por cuenta), 100 Hz, midiendo
static bool adxInit() {
  uint8_t id; if (!leer(adx, 0x00, &id, 1)) return false;
  Serial.printf("ADXL345 en 0x%02X, id 0x%02X (%s)\n", adx, id, id == 0xE5 ? "ok" : "NO es ADXL345");
  if (id != 0xE5) return false;
  w8(adx, 0x2D, 0x00);   // POWER_CTL: en espera mientras se configura
  w8(adx, 0x2C, 0x0A);   // BW_RATE: 100 Hz
  w8(adx, 0x31, 0x0B);   // DATA_FORMAT: resolución completa, ±16 g
  w8(adx, 0x2D, 0x08);   // POWER_CTL: midiendo
  return true;
}
static bool adxLeer(float &ax, float &ay, float &az) {
  uint8_t d[6]; if (!leer(adx, 0x32, d, 6)) return false;
  auto s = [&](int i) { return (int16_t)(d[i + 1] << 8 | d[i]); };   // little-endian
  const float k = 0.0039f * 9.80665f;
  ax = s(0) * k; ay = s(2) * k; az = s(4) * k;
  return true;
}

void setup() {
  Serial.begin(115200);
  delay(1500);
  // Diagnóstico: sin pull-up interno, SDA/SCL quedan en 1 solo si los pull-ups de los módulos tienen 3V3
  pinMode(5, INPUT_PULLDOWN); pinMode(6, INPUT_PULLDOWN); delay(5);   // con pull-down interno: 1 solo si hay pull-up externo
  sda0 = digitalRead(5); scl0 = digitalRead(6);
  Wire.begin(5, 6, 100000); Wire.setTimeOut(50);
  pinMode(TRIG, OUTPUT); pinMode(ECHO, INPUT);
  startBle();
  Serial.println("\n== XIAO sensores: busco en el bus I2C ==");
  for (uint8_t a = 1; a < 127; a++) if (hay(a)) Serial.printf("  algo en 0x%02X\n", a);
  if (hay(0x68)) mpu = 0x68; else if (hay(0x69)) mpu = 0x69;
  if (hay(0x76)) bmp = 0x76; else if (hay(0x77)) bmp = 0x77;
  if (hay(0x53)) adx = 0x53; else if (hay(0x1D)) adx = 0x1D;
  if (adx && !adxInit()) adx = 0;
  if (!mpu || !mpuInit()) { Serial.println("MPU6050: NO responde (revisa SDA/SCL y 3V3)"); mpu = 0; }
  if (!bmp || !bmpInit()) { Serial.println("BMP280: NO responde (revisa SDA/SCL y 3V3)"); bmp = 0; }
}

void loop() {
  char linea[200]; int n = 0;
  vHpa = vC = NAN; for (int i = 0; i < 3; i++) vA[i] = vG[i] = NAN;
  vCm = distancia();
  if (!isnan(vCm)) n += snprintf(linea + n, sizeof(linea) - n, "  dist %6.1f cm", vCm);
  static uint32_t busca = 0;
  if (!bmp && millis() - busca > 2000) { busca = millis(); if (hay(0x76) || hay(0x77)) { bmp = hay(0x76) ? 0x76 : 0x77; if (!bmpInit()) bmp = 0; } }
  static uint32_t buscaAdx = 0;
  if (!adx && millis() - buscaAdx > 2000) { buscaAdx = millis(); if (hay(0x53) || hay(0x1D)) { adx = hay(0x53) ? 0x53 : 0x1D; if (!adxInit()) adx = 0; } }
  if (mpu) {
    uint8_t d[14];
    if (leer(mpu, 0x3B, d, 14)) {
      auto s = [&](int i) { return (int16_t)(d[i] << 8 | d[i + 1]); };
      float ax = s(0) / 2048.0 * 9.80665, ay = s(2) / 2048.0 * 9.80665, az = s(4) / 2048.0 * 9.80665;
      float gx = s(8) / 65.5, gy = s(10) / 65.5, gz = s(12) / 65.5;
      if (adx && !adxLeer(ax, ay, az)) { adx = 0; Serial.println("ADXL345: se perdió el contacto"); }
      vA[0] = ax; vA[1] = ay; vA[2] = az; vG[0] = gx; vG[1] = gy; vG[2] = gz;
      float cab = atan2(ax, sqrt(ay * ay + az * az)) * 180 / M_PI, lado = atan2(ay, az) * 180 / M_PI;
      static uint32_t diag = 0;
      if (millis() - diag > 3000) { diag = millis(); uint8_t who = 0, ac = 0, pw = 0; leer(mpu, 0x75, &who, 1); leer(mpu, 0x1C, &ac, 1); leer(mpu, 0x6B, &pw, 1);
        Serial.printf("[MPU 0x%02X who=0x%02X accel_cfg=0x%02X pwr=0x%02X crudo %d %d %d · bus:", mpu, who, ac, pw, s(0), s(2), s(4));
        for (uint8_t a = 1; a < 127; a++) if (hay(a)) Serial.printf(" 0x%02X", a);
        Serial.println("]"); }
      n += snprintf(linea + n, sizeof(linea) - n, adx ? "acel %6.2f %6.2f %6.2f (ADXL)  giro" : "acel %6.2f %6.2f %6.2f  giro %6.1f %6.1f %6.1f  incl %5.1f° lado %5.1f°", ax, ay, az, gx, gy, gz, cab, lado);
    }
  }
  else if (adx) {
    float ax, ay, az;
    if (adxLeer(ax, ay, az)) {
      vA[0] = ax; vA[1] = ay; vA[2] = az;
      float cab = atan2(ax, sqrt(ay * ay + az * az)) * 180 / M_PI, lado = atan2(ay, az) * 180 / M_PI;
      n += snprintf(linea + n, sizeof(linea) - n, "acel %6.2f %6.2f %6.2f (ADXL)  incl %5.1f° lado %5.1f°", ax, ay, az, cab, lado);
    } else { adx = 0; Serial.println("ADXL345: se perdió el contacto"); }
  }
  if (bmp) {
    float hpa, c;
    static int fallas = 0;
    // Una presión imposible o una lectura fallida = contacto perdido (pines sin soldar): 5 seguidas y se vuelve a buscar
    if (bmpLeer(hpa, c) && hpa > 900 && hpa < 1100) { fallas = 0; vHpa = hpa; vC = c; n += snprintf(linea + n, sizeof(linea) - n, "  %7.2f hPa %5.1f °C", hpa, c); }
    else if (++fallas >= 5) { fallas = 0; bmp = 0; Serial.println("BMP280: se perdió el contacto, lo vuelvo a buscar"); }
  }
  enviar();
  if (n) { Serial.println(linea); delay(200); return; }
  // Sin sensores: se vuelven a buscar (contactos sin soldar pueden aparecer en cualquier momento)
  if (!mpu && (hay(0x68) || hay(0x69))) { mpu = hay(0x68) ? 0x68 : 0x69; if (!mpuInit()) mpu = 0; }
  if (!bmp && (hay(0x76) || hay(0x77))) { bmp = hay(0x76) ? 0x76 : 0x77; if (!bmpInit()) bmp = 0; }
  if (mpu || bmp || adx) return;
  // Sin sensores: diagnóstico cada 2 s (líneas en reposo al arrancar; 1 = pull-ups de los módulos con 3V3)
  // En vivo: se suelta el bus y se mira cada línea con pull-down interno (1 = llega el pull-up de un módulo)
  Wire.end(); pinMode(5, INPUT_PULLDOWN); pinMode(6, INPUT_PULLDOWN); delay(2);
  int sda = digitalRead(5), scl = digitalRead(6);
  Wire.begin(5, 6, 100000); Wire.setTimeOut(50);
  Serial.printf("sin sensores · ahora SDA(D4)=%d SCL(D5)=%d · bus:", sda, scl);
  if (!sda || !scl) { Serial.println(" (sin pull-up: no se escanea)"); delay(300); return; }
  for (uint8_t a = 1; a < 127; a++) if (hay(a)) Serial.printf(" 0x%02X", a);
  Serial.println();
  delay(500);
}
