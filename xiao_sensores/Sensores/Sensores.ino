// XIAO ESP32-S3 + MPU6050 (GY-521) + BMP280 por I2C (10-dic): primera prueba en el escritorio.
// Conexión (los dos módulos al mismo bus): 3V3 → VCC de ambos, GND → GND, D4 (GPIO5) → SDA, D5 (GPIO6) → SCL.
// Escribe por USB (115200) cada 200 ms: aceleración (m/s²), giro (°/s), inclinación (grados), presión (hPa), °C.
// Sin librerías: registros directos (MPU6050 en 0x68/0x69, BMP280 en 0x76/0x77).
#include <Wire.h>
#include <math.h>

static uint8_t mpu = 0, bmp = 0;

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
  w8(mpu, 0x6B, 0x01);   // despierto, reloj del giroscopio
  w8(mpu, 0x1A, 0x03);   // filtro ~44 Hz
  w8(mpu, 0x1B, 0x08);   // ±500 °/s
  w8(mpu, 0x1C, 0x08);   // ±4 g
  return true;
}

void setup() {
  Serial.begin(115200);
  delay(1500);
  Wire.begin(5, 6, 400000);
  Serial.println("\n== XIAO sensores: busco en el bus I2C ==");
  for (uint8_t a = 1; a < 127; a++) if (hay(a)) Serial.printf("  algo en 0x%02X\n", a);
  if (hay(0x68)) mpu = 0x68; else if (hay(0x69)) mpu = 0x69;
  if (hay(0x76)) bmp = 0x76; else if (hay(0x77)) bmp = 0x77;
  if (!mpu || !mpuInit()) { Serial.println("MPU6050: NO responde (revisa SDA/SCL y 3V3)"); mpu = 0; }
  if (!bmp || !bmpInit()) { Serial.println("BMP280: NO responde (revisa SDA/SCL y 3V3)"); bmp = 0; }
}

void loop() {
  char linea[200]; int n = 0;
  if (mpu) {
    uint8_t d[14];
    if (leer(mpu, 0x3B, d, 14)) {
      auto s = [&](int i) { return (int16_t)(d[i] << 8 | d[i + 1]); };
      float ax = s(0) / 8192.0 * 9.80665, ay = s(2) / 8192.0 * 9.80665, az = s(4) / 8192.0 * 9.80665;
      float gx = s(8) / 65.5, gy = s(10) / 65.5, gz = s(12) / 65.5;
      float cab = atan2(ax, sqrt(ay * ay + az * az)) * 180 / M_PI, lado = atan2(ay, az) * 180 / M_PI;
      n += snprintf(linea + n, sizeof(linea) - n, "acel %6.2f %6.2f %6.2f  giro %6.1f %6.1f %6.1f  incl %5.1f° lado %5.1f°", ax, ay, az, gx, gy, gz, cab, lado);
    }
  }
  if (bmp) {
    float hpa, c;
    if (bmpLeer(hpa, c)) n += snprintf(linea + n, sizeof(linea) - n, "  %7.2f hPa %5.1f °C", hpa, c);
  }
  if (n) Serial.println(linea); else Serial.println("sin sensores");
  delay(200);
}
