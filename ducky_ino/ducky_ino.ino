#include <WiFi.h>
#include <WebServer.h>
#include <ArduinoOTA.h>
#include <Wire.h>
#include <Adafruit_GFX.h>
#include <Adafruit_SSD1306.h>
#include <Adafruit_GC9A01A.h>
#include "secrets.h"
#include "sprites.h"

#define TFT_CS   5
#define TFT_DC   16
#define TFT_RST  17

Adafruit_GC9A01A tft(TFT_CS, TFT_DC, TFT_RST);
Adafruit_SSD1306 oled(128, 64, &Wire, -1);
bool oledOk = false;
WebServer server(80);
String state = "idle";

// ---------- duck rendering ----------
#define LO 27                        
#define SCALE 9                     
uint16_t lo[LO * LO];
uint16_t lineBuf[LO * SCALE];
const uint16_t BG = 0x9EDD;         // light sky blue

struct Anim { const uint8_t* const* frames; uint8_t len; uint16_t ms; };
const Anim A_IDLE     = { anim_idle,     anim_idle_len,     450 };
const Anim A_STAND    = { anim_stand,    anim_stand_len,    400 };
const Anim A_TALK     = { anim_talk,     anim_talk_len,     120 };
const Anim A_WALK     = { anim_walk,     anim_walk_len,     150 };
const Anim A_FLY      = { anim_fly,      anim_fly_len,      110 };
const Anim A_LOOKBACK = { anim_lookback, anim_lookback_len, 1000 };

const Anim* anim = &A_IDLE;
uint8_t frame = 0;
unsigned long lastFrame = 0;

const Anim* animFor(const String& s) {
  if (s == "talk")     return &A_TALK;
  if (s == "walk")     return &A_WALK;
  if (s == "fly")      return &A_FLY;
  if (s == "stand")    return &A_STAND;
  if (s == "lookback") return &A_LOOKBACK;
  return &A_IDLE;
}

void drawSprite(const uint8_t* f, int ox, int oy) {
  for (int y = 0; y < DUCK_H; y++)
    for (int x = 0; x < DUCK_W; x++) {
      uint8_t i = pgm_read_byte(&f[y * DUCK_W + x]);
      if (i == DUCK_TRANSPARENT) continue;
      int px = ox + x, py = oy + y;
      if (px >= 0 && px < LO && py >= 0 && py < LO) lo[py * LO + px] = duckPalette[i];
    }
}

void pushFrame() {
  tft.startWrite();
  tft.setAddrWindow(0, 0, LO * SCALE, LO * SCALE);
  for (int y = 0; y < LO; y++) {
    for (int x = 0; x < LO; x++) {
      uint16_t c = lo[y * LO + x];
      for (int k = 0; k < SCALE; k++) lineBuf[x * SCALE + k] = c;
    }
    for (int r = 0; r < SCALE; r++) tft.writePixels(lineBuf, LO * SCALE);
  }
  tft.endWrite();
}

void renderDuck() {
  for (int i = 0; i < LO * LO; i++) lo[i] = BG;
  drawSprite(anim->frames[frame], (LO - DUCK_W) / 2, (LO - DUCK_H) / 2);
  pushFrame();
}

// ---------- OLED ----------
void showStatus() {
  if (!oledOk) return;
  oled.clearDisplay();
  oled.setTextSize(1);
  oled.setCursor(0, 0);
  oled.println("DUCKY");
  oled.println(WiFi.localIP());
  oled.println();
  oled.setTextSize(2);
  oled.println(state);
  oled.display();
}

void showMessage(const String& msg) {
  if (!oledOk) return;
  oled.clearDisplay();
  oled.setTextSize(1);
  oled.setCursor(0, 0);
  oled.println(msg);
  oled.display();
}

// ---------- web + OTA ----------
void handleState() {
  if (server.hasArg("anim")) {
    state = server.arg("anim");
    anim = animFor(state);
    frame = 0;
    lastFrame = 0;    
    Serial.println("State -> " + state);
    showStatus();
  }
  server.send(200, "text/plain", "state: " + state);
}

void setupOTA() {
  ArduinoOTA.setHostname("ducky");
  ArduinoOTA.setPassword(OTA_PASS);
  ArduinoOTA.onStart([]() { showMessage("OTA update..."); });
  ArduinoOTA.onProgress([](unsigned int done, unsigned int total) {
    static int last = -1;
    int pct = done * 100 / total;
    if (pct != last && pct % 5 == 0) {
      last = pct;
      showMessage("OTA update...\n\n" + String(pct) + "%");
    }
  });
  ArduinoOTA.onEnd([]() { showMessage("Done, rebooting"); });
  ArduinoOTA.onError([](ota_error_t e) { showMessage("OTA error " + String(e)); });
  ArduinoOTA.begin();
}

void setup() {
  Serial.begin(115200);

  tft.begin(40000000);
  tft.fillScreen(BG);

  Wire.begin(21, 22);
  Wire.setClock(400000);
  oledOk = oled.begin(SSD1306_SWITCHCAPVCC, 0x3C);
  if (!oledOk) Serial.println("OLED not found");
  oled.setRotation(2);       
  oled.setTextColor(SSD1306_WHITE);
  showMessage("Connecting to WiFi...");

  WiFi.mode(WIFI_STA);
  WiFi.begin(WIFI_SSID, WIFI_PASS);
  while (WiFi.status() != WL_CONNECTED) delay(500);
  Serial.print("Connected! IP: ");
  Serial.println(WiFi.localIP());

  setupOTA();
  server.on("/state", handleState);
  server.begin();
  showStatus();
}

void loop() {
  ArduinoOTA.handle();
  server.handleClient();

  if (millis() - lastFrame >= anim->ms) {
    lastFrame = millis();
    renderDuck();
    frame = (frame + 1) % anim->len;
  }
}