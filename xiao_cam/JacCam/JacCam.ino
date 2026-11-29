// Cámara del tablero: XIAO ESP32-S3 Sense (OV3660).
// Crea su propio WiFi "JAC-Cam" y sirve:
//   http://192.168.4.1/        página con video en vivo
//   http://192.168.4.1:81/stream  video MJPEG (puerto 81)
//   http://192.168.4.1/foto    foto grande para guardar
//   http://192.168.4.1/jpg     una foto
//   http://192.168.4.1/set     ajustes (tamaño, calidad, exposición)
// Y por Bluetooth LE (GATT, nombre "JAC-Cam", ver más abajo): así el teléfono deja el Wi‑Fi libre para
// el dongle de Android Auto. Comandos de texto (un mensaje por comando):
//   "snap"                      foto completa
//   "crop x y w h [q]"          recorte en milésimas del cuadro (0..1000), calidad JPEG opcional
//   "set clave valor"           mismo ajuste que /set (size, q, ae, af, …)
//   "wifi 0|1"                  apaga/enciende la red JAC-Cam
// Respuesta: 'J' + largo (4 bytes, little endian) + JPEG,  o  'T' + largo + texto.
#include "esp_camera.h"
#include "img_converters.h"
#include <BLE.h>
#include <WiFi.h>
#include <ESPmDNS.h>
#include <ArduinoOTA.h>
#include "secrets.h"   // HOME_SSID, HOME_PASS, OTA_PASS, AP_PASS (archivo local)
#include "esp_http_server.h"
#include "ESP32_OV5640_AF.h"   // autoenfoque del OV5640

OV5640 af;

const char* SSID = "JAC-Cam";
const char* PASS = AP_PASS;   // en secrets.h (mínimo 8 caracteres)
const int LED = 21;                // LED naranjo, se enciende con LOW

static camera_config_t cfg() {
  camera_config_t c = {};
  c.pin_pwdn = -1; c.pin_reset = -1; c.pin_xclk = 10;
  c.pin_sccb_sda = 40; c.pin_sccb_scl = 39;
  c.pin_d7 = 48; c.pin_d6 = 11; c.pin_d5 = 12; c.pin_d4 = 14;
  c.pin_d3 = 16; c.pin_d2 = 18; c.pin_d1 = 17; c.pin_d0 = 15;
  c.pin_vsync = 38; c.pin_href = 47; c.pin_pclk = 13;
  c.xclk_freq_hz = 20000000; c.ledc_timer = LEDC_TIMER_0; c.ledc_channel = LEDC_CHANNEL_0;
  c.pixel_format = PIXFORMAT_JPEG; c.frame_size = FRAMESIZE_QXGA; c.jpeg_quality = 12;  // reserva memoria para fotos grandes
  c.fb_count = 2; c.fb_location = CAMERA_FB_IN_PSRAM; c.grab_mode = CAMERA_GRAB_LATEST;
  return c;
}

// Página de calibración: video en vivo (puerto 81, para que los botones sigan funcionando mientras corre),
// enfocar, brillo y guardar una foto grande en el teléfono.
static esp_err_t page(httpd_req_t* r) {
  static const char html[] = R"HTML(<!doctype html><meta name=viewport content='width=device-width,initial-scale=1'>
<title>JAC-Cam</title>
<style>body{margin:0;background:#111;color:#eee;font:16px sans-serif}img{width:100%;display:block}
.b{display:flex;flex-wrap:wrap;gap:8px;padding:8px}button,a{flex:1 1 30%;padding:14px 4px;font-size:16px;border:0;border-radius:10px;
background:#333;color:#fff;text-align:center;text-decoration:none}a{background:#c60}#s{padding:0 8px 12px;font-size:13px;color:#aaa}</style>
<img id=v>
<div class=b>
<button onclick="go('af=2')">Enfocar</button>
<button onclick="ae(-1)">Brillo −</button>
<button onclick="ae(1)">Brillo +</button>
<button onclick="r=(r+90)%360;v.style.transform='rotate('+r+'deg)'">Girar vista</button>
<a href="/foto" download>📷 Guardar foto</a>
</div><div id=s>…</div>
<script>
var r=0,lv=0;v.src='http://'+location.hostname+':81/stream';
function go(q){fetch('/set?'+q).then(x=>x.text()).then(t=>{s.textContent=t;var m=t.match(/ae=(-?\d+)/);if(m)lv=+m[1]})}
function ae(d){lv=Math.max(-2,Math.min(2,lv+d));go('ae='+lv)}
go('');
</script>)HTML";
  httpd_resp_set_type(r, "text/html");
  return httpd_resp_send(r, html, HTTPD_RESP_USE_STRLEN);
}

// Foto grande (1600×1200) para descargar; después vuelve al tamaño que tenía.
static esp_err_t foto(httpd_req_t* r) {
  sensor_t* s = esp_camera_sensor_get();
  framesize_t was = s->status.framesize;
  s->set_framesize(s, FRAMESIZE_UXGA);
  delay(300);
  for (int i = 0; i < 2; i++) { camera_fb_t* f = esp_camera_fb_get(); if (f) esp_camera_fb_return(f); }  // descartar cuadros viejos
  camera_fb_t* fb = esp_camera_fb_get();
  if (!fb) { s->set_framesize(s, was); httpd_resp_send_500(r); return ESP_FAIL; }
  static int n = 0;
  char hdr[64]; snprintf(hdr, sizeof hdr, "attachment; filename=\"tablero_%lu_%d.jpg\"", millis() / 1000, ++n);
  httpd_resp_set_type(r, "image/jpeg");
  httpd_resp_set_hdr(r, "Content-Disposition", hdr);
  esp_err_t e = httpd_resp_send(r, (const char*)fb->buf, fb->len);
  esp_camera_fb_return(fb);
  s->set_framesize(s, was);
  return e;
}

static esp_err_t jpg(httpd_req_t* r) {
  camera_fb_t* fb = esp_camera_fb_get();
  if (!fb) { httpd_resp_send_500(r); return ESP_FAIL; }
  httpd_resp_set_type(r, "image/jpeg");
  esp_err_t e = httpd_resp_send(r, (const char*)fb->buf, fb->len);
  esp_camera_fb_return(fb);
  return e;
}

static esp_err_t stream(httpd_req_t* r) {
  httpd_resp_set_type(r, "multipart/x-mixed-replace;boundary=frame");
  char head[64];
  while (true) {
    camera_fb_t* fb = esp_camera_fb_get();
    if (!fb) return ESP_FAIL;
    int n = snprintf(head, sizeof head, "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: %u\r\n\r\n", fb->len);
    esp_err_t e = httpd_resp_send_chunk(r, head, n);
    if (e == ESP_OK) e = httpd_resp_send_chunk(r, (const char*)fb->buf, fb->len);
    if (e == ESP_OK) e = httpd_resp_send_chunk(r, "\r\n", 2);
    esp_camera_fb_return(fb);
    if (e != ESP_OK) return e;   // se cerró la página
  }
}

// Un ajuste por clave (lo usan /set y el comando "set" por Bluetooth). Devuelve false si la clave no existe.
static bool applySet(const char* k, int x, int val = 0) {
  sensor_t* s = esp_camera_sensor_get();
  if (!strcmp(k, "size")) s->set_framesize(s, (framesize_t)x);   // 9 SVGA, 10 XGA, 11 HD, 13 UXGA, 17 QXGA (5 MP)
  else if (!strcmp(k, "q")) s->set_quality(s, x);                // 4 mejor … 30 peor
  else if (!strcmp(k, "ae")) s->set_ae_level(s, x);              // −2 … 2
  else if (!strcmp(k, "aec")) s->set_exposure_ctrl(s, x);        // 0 exposición manual
  else if (!strcmp(k, "exp")) s->set_aec_value(s, x);            // 0 … 1200 con aec=0
  else if (!strcmp(k, "agc")) s->set_gain_ctrl(s, x);
  else if (!strcmp(k, "gain")) s->set_agc_gain(s, x);
  else if (!strcmp(k, "bright")) s->set_brightness(s, x);
  else if (!strcmp(k, "contrast")) s->set_contrast(s, x);
  else if (!strcmp(k, "sharp")) s->set_sharpness(s, x);
  else if (!strcmp(k, "awb")) s->set_whitebal(s, x);
  else if (!strcmp(k, "hmirror")) s->set_hmirror(s, x);
  else if (!strcmp(k, "vflip")) s->set_vflip(s, x);
  else if (!strcmp(k, "wb")) s->set_wb_mode(s, x);               // 0 auto, 1 sol, 2 nublado, 3 oficina, 4 casa
  else if (!strcmp(k, "af")) {
    if (x == 1) { af.focusInit(); af.autoFocusMode(); }      // continuo
    else if (x == 2) s->set_reg(s, 0x3022, 0xff, 0x03);     // enfocar una vez
    else if (x == 3) s->set_reg(s, 0x3022, 0xff, 0x06);     // pausar
    else s->set_reg(s, 0x3022, 0xff, 0x08);                  // soltar (lente a reposo)
  }
  else if (!strcmp(k, "reg")) s->set_reg(s, x, 0xff, val);
  else return false;
  return true;
}

static int statusText(char* out, size_t n) {
  sensor_t* s = esp_camera_sensor_get();
  return snprintf(out, n, "af=0x%x size=%d q=%d ae=%d aec=%d exp=%d agc=%d gain=%d bright=%d contrast=%d wifi=%d ip=%s\n",
    af.getFWStatus(), s->status.framesize, s->status.quality, s->status.ae_level, s->status.aec, s->status.aec_value,
    s->status.agc, s->status.agc_gain, s->status.brightness, s->status.contrast, WiFi.getMode() != WIFI_OFF,
    WiFi.status() == WL_CONNECTED ? WiFi.localIP().toString().c_str() : "-");
}

// Ajustes en vivo: /set?ae=-2&q=10&size=10&gain=0 ...  (responde con el valor actual)
static esp_err_t setp(httpd_req_t* r) {
  char q[160] = "", v[16], v2[16];
  httpd_req_get_url_query_str(r, q, sizeof q);
  static const char* keys[] = {"size", "q", "ae", "aec", "exp", "agc", "gain", "bright", "contrast", "sharp", "awb", "wb", "af"};
  for (auto k : keys) if (httpd_query_key_value(q, k, v, sizeof v) == ESP_OK) applySet(k, atoi(v));
  if (httpd_query_key_value(q, "reg", v, sizeof v) == ESP_OK && httpd_query_key_value(q, "val", v2, sizeof v2) == ESP_OK)
    applySet("reg", strtol(v, nullptr, 0), strtol(v2, nullptr, 0));
  char out[240];
  int n = statusText(out, sizeof out);
  httpd_resp_set_type(r, "text/plain");
  return httpd_resp_send(r, out, n);
}

static bool DEBUG = true;

// ------------------------------------------------------------------ Bluetooth (GATT)
// Se probó un canal L2CAP (más rápido en teoría), pero la pila NimBLE se quedaba sin búferes a mitad de un mensaje y
// lo botaba entero: el teléfono cerraba el canal (27-nov). Con notificaciones GATT cada paquete sale entero o no
// sale, y si no sale se reintenta.
//   servicio 6a1c0001-…, comandos: escribir en 6a1c0002-…, respuestas: notificaciones de 6a1c0003-…

static const BLEUUID SVC("6a1c0001-5c2e-4a8e-9d1f-0e5f2a7c3b10");
static const BLEUUID CMD_UUID("6a1c0002-5c2e-4a8e-9d1f-0e5f2a7c3b10");
static const BLEUUID DATA_UUID("6a1c0003-5c2e-4a8e-9d1f-0e5f2a7c3b10");
static BLECharacteristic dataChr, cmdChr;
static volatile uint16_t connHandle = 0xffff;
static volatile uint16_t connMtu = 23;
static volatile bool haveChan = false;   // hay un cliente suscrito a las respuestas
static char pending[96];                 // comando recibido, lo atiende loop() (no se envía desde el callback)
static volatile bool havePending = false;

static bool chanSend(const uint8_t* buf, size_t total) {
  size_t piece = min((size_t)connMtu - 3, (size_t)509);
  size_t off = 0; unsigned long t0 = millis(); int waits = 0;
  while (off < total) {
    if (!haveChan || millis() - t0 > 20000) { Serial.printf("BLE: envío cortado en %u/%u\n", off, total); return false; }
    size_t n = min(piece, total - off);
    BTStatus st = dataChr.notify(connHandle, buf + off, n);
    if (st) { off += n; continue; }
    waits++; delay(2);   // sin búferes libres: esperar que salgan los anteriores
  }
  if (DEBUG) Serial.printf("BLE: %u bytes en %lu ms (paquetes de %u, %d esperas)\n", total, millis() - t0, piece, waits);
  return true;
}

static void sendFrame(char type, const uint8_t* data, uint32_t len) {
  uint8_t* buf = (uint8_t*)ps_malloc(len + 5);
  if (!buf) return;
  buf[0] = type; buf[1] = len; buf[2] = len >> 8; buf[3] = len >> 16; buf[4] = len >> 24;
  memcpy(buf + 5, data, len);
  chanSend(buf, len + 5);
  free(buf);
}
static void sendText(const char* t) { sendFrame('T', (const uint8_t*)t, strlen(t)); }

// Recorta [x,y,w,h] (milésimas del cuadro) de la foto actual y la vuelve a comprimir.
static void sendCrop(int x, int y, int w, int h, int q) {
  camera_fb_t* fb = esp_camera_fb_get();
  if (!fb) { sendText("ERR sin foto"); return; }
  int W = fb->width, H = fb->height;
  int cx = W * x / 1000, cy = H * y / 1000, cw = W * w / 1000, ch = H * h / 1000;
  cx = constrain(cx, 0, W - 8); cy = constrain(cy, 0, H - 8);
  cw = constrain(cw, 8, W - cx); ch = constrain(ch, 8, H - cy);
  uint8_t* rgb = (uint8_t*)ps_malloc((size_t)W * H * 3);
  bool ok = rgb && fmt2rgb888(fb->buf, fb->len, fb->format, rgb);
  esp_camera_fb_return(fb);
  if (!ok) { free(rgb); sendText("ERR decodificar"); return; }
  // Compactar el recorte al comienzo del mismo búfer (fila por fila, siempre hacia atrás: no se pisa)
  for (int r = 0; r < ch; r++) memmove(rgb + (size_t)r * cw * 3, rgb + ((size_t)(cy + r) * W + cx) * 3, (size_t)cw * 3);
  uint8_t* jpg = nullptr; size_t jl = 0;
  ok = fmt2jpg(rgb, (size_t)cw * ch * 3, cw, ch, PIXFORMAT_RGB888, q, &jpg, &jl);
  free(rgb);
  if (!ok) { sendText("ERR comprimir"); return; }
  sendFrame('J', jpg, jl);
  free(jpg);
}

static void handleCommand(char* c) {
  unsigned long t0 = millis();
  if (!strncmp(c, "snap", 4)) {
    camera_fb_t* fb = esp_camera_fb_get();
    if (!fb) { sendText("ERR sin foto"); return; }
    sendFrame('J', fb->buf, fb->len);
    Serial.printf("BLE: foto %u bytes en %lu ms\n", fb->len, millis() - t0);
    esp_camera_fb_return(fb);
  } else if (!strncmp(c, "crop", 4)) {
    int x = 0, y = 0, w = 1000, h = 1000, q = 12;
    sscanf(c + 4, "%d %d %d %d %d", &x, &y, &w, &h, &q);
    sendCrop(x, y, w, h, q);
    Serial.printf("BLE: recorte en %lu ms\n", millis() - t0);
  } else if (!strncmp(c, "set", 3)) {
    char k[16] = ""; int v = 0, v2 = 0;
    sscanf(c + 3, "%15s %i %i", k, &v, &v2);
    char out[240];
    if (!applySet(k, v, v2)) { sendText("ERR clave"); return; }
    statusText(out, sizeof out); sendText(out);
  } else if (!strncmp(c, "wifi", 4)) {
    if (atoi(c + 4)) startWifi(); else WiFi.mode(WIFI_OFF);
    char out[240]; statusText(out, sizeof out); sendText(out);
  } else if (!strncmp(c, "status", 6)) {
    char out[240]; statusText(out, sizeof out); sendText(out);
  } else sendText("ERR comando");
}

static void startBle() {
  BTStatus st = BLE.begin("JAC-Cam");
  if (!st) { Serial.printf("BLE no arranca: %s\n", st.toString()); return; }
  BLE.setMTU(517);
  BLEServer server = BLE.createServer();
  server.onDisconnect([](BLEServer, const BLEConnInfo&, uint8_t) { haveChan = false; BLE.startAdvertising(); Serial.println("BLE: desconectado"); });
  BLEService svc = server.createService(SVC);
  dataChr = svc.createCharacteristic(DATA_UUID, BLEProperty::Read | BLEProperty::Notify, BLEPermission::ReadOpen);
  cmdChr = svc.createCharacteristic(CMD_UUID, BLEProperty::Write | BLEProperty::WriteNR, BLEPermission::WriteOpen);
  dataChr.onSubscribe([](BLECharacteristic&, const BLEConnInfo& c, uint16_t v) {
    connHandle = c.getHandle(); connMtu = c.getMTU(); haveChan = v & 1;
    Serial.printf("BLE: suscrito=%d MTU %u\n", haveChan, connMtu);
  });
  cmdChr.onWrite([](BLECharacteristic& chr, const BLEConnInfo& c) {
    connHandle = c.getHandle(); connMtu = c.getMTU();
    if (havePending) return;   // ocupado con el comando anterior
    size_t n = 0; const uint8_t* d = chr.getValue(&n);
    n = min(n, sizeof pending - 1);
    memcpy(pending, d, n); pending[n] = 0; havePending = true;
  });
  server.start();
  BLEAdvertising adv = BLE.getAdvertising();
  adv.addServiceUUID(SVC);
  adv.setName("JAC-Cam");
  adv.start();
  Serial.println("BLE listo: JAC-Cam (GATT)");
}

// Wi‑Fi: red propia JAC-Cam (siempre, para el auto) y además el router de la casa cuando está al alcance, como
// "jac-cam.local". En casa se puede ver desde el PC o el Moto sin cambiar de red y actualizar el firmware por Wi‑Fi.
static void startWifi() {
  WiFi.mode(WIFI_AP_STA);
  WiFi.setHostname("jac-cam");
  WiFi.softAP(SSID, PASS);
  WiFi.setAutoReconnect(true);
  WiFi.begin(HOME_SSID, HOME_PASS);
  Serial.printf("WiFi %s listo en http://%s/ (y buscando %s)\n", SSID, WiFi.softAPIP().toString().c_str(), HOME_SSID);
}

static void onHomeWifi() {
  static bool announced = false;
  bool up = WiFi.status() == WL_CONNECTED;
  if (up && !announced) {
    announced = true;
    Serial.printf("Conectada al router: http://%s/  (jac-cam.local)\n", WiFi.localIP().toString().c_str());
    MDNS.begin("jac-cam");
    MDNS.addService("http", "tcp", 80);
    ArduinoOTA.setHostname("jac-cam");
    ArduinoOTA.setPassword(OTA_PASS);
    ArduinoOTA.begin();
  }
  if (!up && announced) { announced = false; MDNS.end(); }
}

void setup() {
  Serial.begin(115200);
  pinMode(LED, OUTPUT); digitalWrite(LED, HIGH);
  camera_config_t c = cfg();
  esp_err_t e = esp_camera_init(&c);
  if (e != ESP_OK) {
    Serial.printf("Cámara no responde (0x%x): revisa la placa de la cámara\n", e);
    while (true) { digitalWrite(LED, !digitalRead(LED)); delay(150); }  // parpadeo rápido = error
  }
  sensor_t* s = esp_camera_sensor_get();
  Serial.printf("Sensor PID 0x%x\n", s->id.PID);
  s->set_framesize(s, FRAMESIZE_HD);     // el video parte en 1280×720
  s->set_hmirror(s, 1);                  // sin esto la imagen sale en espejo (texto al revés, visto el 27-nov)
  af.start(s);   // el autoenfoque se enciende con /set?af=1 (aún en prueba)
  startWifi();

  httpd_config_t hc = HTTPD_DEFAULT_CONFIG();
  httpd_handle_t srv;
  if (httpd_start(&srv, &hc) == ESP_OK) {
    httpd_uri_t u1 = {"/", HTTP_GET, page, nullptr};
    httpd_uri_t u2 = {"/jpg", HTTP_GET, jpg, nullptr};
    httpd_uri_t u4 = {"/set", HTTP_GET, setp, nullptr};
    httpd_uri_t u5 = {"/foto", HTTP_GET, foto, nullptr};
    httpd_register_uri_handler(srv, &u1);
    httpd_register_uri_handler(srv, &u2);
    httpd_register_uri_handler(srv, &u4);
    httpd_register_uri_handler(srv, &u5);
  }
  // El video va en otro servidor (puerto 81): el de arriba atiende un pedido a la vez y el video no termina nunca
  httpd_config_t hs = HTTPD_DEFAULT_CONFIG();
  hs.server_port = 81; hs.ctrl_port = 32769;
  httpd_handle_t vid;
  if (httpd_start(&vid, &hs) == ESP_OK) {
    httpd_uri_t u3 = {"/stream", HTTP_GET, stream, nullptr};
    httpd_register_uri_handler(vid, &u3);
  }
  startBle();
  digitalWrite(LED, LOW);  // LED fijo = todo bien
}

void loop() {
  onHomeWifi();
  ArduinoOTA.handle();
  if (havePending) {
    if (haveChan) handleCommand(pending);
    havePending = false;
  }
  delay(5);
}
