/*
 * Sonda CAN (18-dic, pedido del usuario: llegó el SN65HVD230 y no hay multímetro).
 * XIAO ESP32-S3 + SN65HVD230 en modo SOLO ESCUCHA (no transmite ni confirma tramas: no toca el bus del auto).
 * Cableado: 3V3→3V3, GND→GND y pin 5 del conector, D6 (GPIO43)→CTX, D7 (GPIO44)→CRX, CANH/CANL → par candidato.
 * Prueba 500k, 250k, 125k y 1M (2 s cada una). Si una ve tramas sanas, se queda en ella.
 * LED (naranjo de la placa):
 *   - un destello corto cada 2 s ............ buscando, sin tramas (par equivocado o auto apagado)
 *   - N parpadeos y pausa, repetido ......... ¡bus encontrado! N = 1:500k, 2:250k, 3:125k, 4:1M
 * El resultado (velocidad, tramas, IDs distintos) queda guardado: al conectarla al PC lo imprime por USB.
 */
#include <driver/twai.h>
#include <Preferences.h>

static const gpio_num_t CAN_TX = GPIO_NUM_43, CAN_RX = GPIO_NUM_44;
static const int LED = 21;   // activo en bajo
static const char* NOMBRES[] = {"500k", "250k", "125k", "1M"};
Preferences pref;
int encontrada = -1;
uint32_t tramas = 0;
uint32_t ids[64]; int nIds = 0;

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
  g.rx_queue_len = 64;
  twai_timing_config_t t = tiempo(i);
  twai_filter_config_t f = TWAI_FILTER_CONFIG_ACCEPT_ALL();
  if (twai_driver_install(&g, &t, &f) != ESP_OK) return false;
  return twai_start() == ESP_OK;
}
static void parar() { twai_stop(); twai_driver_uninstall(); }

static void anotar(uint32_t id) {
  for (int k = 0; k < nIds; k++) if (ids[k] == id) return;
  if (nIds < 64) ids[nIds++] = id;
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

void setup() {
  pinMode(LED, OUTPUT); digitalWrite(LED, HIGH);
  Serial.begin(115200); delay(1500);
  imprimirGuardado();
}

void loop() {
  if (encontrada < 0) {
    for (int i = 0; i < 4 && encontrada < 0; i++) {
      digitalWrite(LED, LOW); delay(60); digitalWrite(LED, HIGH);
      if (!iniciar(i)) { Serial.printf("%s: no inicia el controlador\n", NOMBRES[i]); continue; }
      uint32_t ok = 0, t0 = millis(); twai_message_t m;
      while (millis() - t0 < 2000) if (twai_receive(&m, pdMS_TO_TICKS(50)) == ESP_OK) { ok++; anotar(m.identifier); }
      twai_status_info_t st; twai_get_status_info(&st);
      Serial.printf("%s: %u tramas, errores rx %u, bus %s\n", NOMBRES[i], ok, st.rx_error_counter, st.state == TWAI_STATE_RUNNING ? "ok" : "con error");
      if (ok >= 20 && st.rx_error_counter < 50) { encontrada = i; tramas = ok; Serial.printf("¡Bus encontrado a %s!\n", NOMBRES[i]); }
      else { parar(); nIds = 0; }
    }
    if (encontrada >= 0) guardar();
    return;
  }
  // Bus encontrado: sigue escuchando, cuenta y avisa con el LED
  twai_message_t m; uint32_t t0 = millis();
  while (millis() - t0 < 300) if (twai_receive(&m, pdMS_TO_TICKS(20)) == ESP_OK) { tramas++; anotar(m.identifier); }
  static uint32_t ultimoLed = 0, ultimoGuardado = 0;
  if (millis() - ultimoLed > 3000) {
    ultimoLed = millis();
    for (int k = 0; k <= encontrada; k++) { digitalWrite(LED, LOW); delay(150); digitalWrite(LED, HIGH); delay(250); }
    Serial.printf("%s: %u tramas, %d IDs\n", NOMBRES[encontrada], tramas, nIds);
  }
  if (millis() - ultimoGuardado > 10000) { ultimoGuardado = millis(); guardar(); }
}
