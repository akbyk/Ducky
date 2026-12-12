#include <WiFi.h>
#include <WiFiMulti.h>
#include <WiFiUdp.h>
#include <WebServer.h>
#include <ArduinoOTA.h>
#include <HTTPClient.h>
#include <Wire.h>
#include <Adafruit_GFX.h>
#include <Adafruit_SSD1306.h>
#include <Adafruit_GC9A01A.h>
#include <WiFiClientSecure.h>
#include <DHT.h>                      // "DHT sensor library" by Adafruit (+ Adafruit Unified Sensor)
#include <time.h>
#include "secrets.h"
#include "aio_secrets.h"              // AIO_USER, AIO_KEY (gitignored)
#if !defined(AIO_USER) && defined(IO_USERNAME)   // also accept Adafruit's example names
#define AIO_USER IO_USERNAME
#endif
#if !defined(AIO_KEY) && defined(IO_KEY)
#define AIO_KEY IO_KEY
#endif
#include "sprites.h"
#include "background.h"

#define TFT_CS     5
#define TFT_DC     16
#define TFT_RST    17
#define BUZZER_PIN 25
#define DHT_PIN    4                  // DHT22 data pin (needs a 10k pull-up to 3.3V unless it's a 3-pin module)
#define DHT_TYPE   DHT22

#define TZ_INFO        "<+03>-3"      // Turkey, UTC+3 all year
#define AIO_FEED       "temperature"  // feed key on Adafruit IO
#define AIO_INTERVAL_MS 120000UL      // one reading every 2 min = 720 a day (the API returns up to 1000 per request)

Adafruit_GC9A01A tft(TFT_CS, TFT_DC, TFT_RST);
Adafruit_SSD1306 oled(128, 64, &Wire, -1);
bool oledOk = false;
WebServer server(80);
WiFiMulti wifiMulti;
WiFiUDP udp;
String state = "idle";

// ================= finding Spring Boot on any network =================
#define DISCOVERY_PORT 4210
#define SPRING_PORT    8080
IPAddress serverIP;               // learned from Spring's own requests
bool haveServer = false;
unsigned long lastBeacon = 0;
unsigned long lastWifiCheck = 0;


// ================= duck rendering =================
#define LO    30                    // low-res buffer is 30x30...
#define SCALE 8                     // ...scaled 8x to fill 240x240
uint16_t lo[LO * LO];
uint16_t lineBuf[LO * SCALE];
const uint16_t BG = 0x9EDD;         // light sky blue (only used while booting)

#define DUCK_X 4                    // where the duck sits in the 30x30 buffer
#define DUCK_Y 1                    // feet land on the grass
#define NEAR_SCROLL_MS 130          // ground speed while walking (lower = faster)
#define FAR_SCROLL_MS  2000         // clouds drift slowly all the time
int nearOffset = 0, farOffset = 0;
bool night = false;                 // set by /scene?name=night|day

// little crescent moon, fixed in the top right at night
const char* MOON[] = { ".###", "##..", "##..", ".###" };
#define MOON_X 20
#define MOON_Y 3
const uint16_t MOON_COLOR = 0xFF99;
unsigned long lastNearScroll = 0, lastFarScroll = 0;

struct Anim { const uint8_t* const* frames; uint8_t len; uint16_t ms; };
const Anim A_IDLE     = { anim_idle,     anim_idle_len,     450 };
const Anim A_STAND    = { anim_stand,    anim_stand_len,    400 };
const Anim A_TALK     = { anim_talk,     anim_talk_len,     120 };
const Anim A_WALK     = { anim_walk,     anim_walk_len,     150 };
const Anim A_FLY      = { anim_fly,      anim_fly_len,      110 };
const Anim A_LOOKBACK = { anim_lookback, anim_lookback_len, 1000 };
const Anim A_LISTEN   = { anim_listen,   anim_listen_len,   250 };
const Anim A_NOD      = { anim_nod,      anim_nod_len,      180 };

const Anim* anim = &A_IDLE;
uint8_t frame = 0;                  // next frame to show
uint8_t shown = 0;                  // frame currently on screen
unsigned long lastFrame = 0;

const Anim* animFor(const String& s) {
  if (s == "talk")     return &A_TALK;
  if (s == "walk")     return &A_WALK;
  if (s == "fly")      return &A_FLY;
  if (s == "stand")    return &A_STAND;
  if (s == "lookback") return &A_LOOKBACK;
  if (s == "listen")   return &A_LISTEN;
  if (s == "nod")      return &A_NOD;
  return &A_IDLE;
}

void applyAnim(const String& s) {
  state = s;
  anim = animFor(s);
  frame = 0;
  shown = 0;
  lastFrame = 0;                    // redraw right away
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

// two layers: far (sky + clouds) behind, near (ground + plants) in front
void drawBackground() {
  const uint16_t* pal = night ? bgPaletteNight : bgPalette;
  const uint8_t* farMap = night ? bgFarNight : bgFar;
  unsigned long twinkle = millis() / 800;
  for (int y = 0; y < LO; y++)
    for (int x = 0; x < LO; x++) {
      int fx = ((x - farOffset) % BG_FAR_W + BG_FAR_W) % BG_FAR_W;
      uint8_t i = pgm_read_byte(&farMap[y * BG_FAR_W + fx]);
      uint16_t c = pal[i];
      if (i == BG_STAR && (twinkle + fx * 7 + y * 3) % 4 == 0) c = pal[BG_SKY];   // stars blink
      int nx = ((x - nearOffset) % BG_NEAR_W + BG_NEAR_W) % BG_NEAR_W;
      uint8_t j = pgm_read_byte(&bgNear[y * BG_NEAR_W + nx]);
      if (j != BG_TRANSPARENT) c = pal[j];
      lo[y * LO + x] = c;
    }
  if (night) {
    for (int my = 0; my < 4; my++)
      for (int mx = 0; mx < 4; mx++)
        if (MOON[my][mx] == '#') lo[(MOON_Y + my) * LO + MOON_X + mx] = MOON_COLOR;
  }
}

void renderDuck() {
  drawBackground();
  drawSprite(anim->frames[shown], DUCK_X, DUCK_Y);
  pushFrame();
}

// ================= speech bubble (OLED) =================
unsigned long bubbleUntil = 0;   // 0 = stays until replaced
bool oledBusy = false;           // a speech bubble is up (timed or sticky): the info screens wait
bool infoRedraw = false;         // force the info screen to redraw on the next pass

void pushLine(String* out, int& n, int maxOut, const String& s) {
  if (n < maxOut) out[n] = s;
  n++;
}

// word-wraps text; returns how many lines it needs
int wrapText(const String& text, int maxChars, String* out, int maxOut) {
  int n = 0, i = 0;
  String line = "";
  while (i <= (int)text.length()) {
    int sp = text.indexOf(' ', i);
    if (sp < 0) sp = text.length();
    String word = text.substring(i, sp);
    i = sp + 1;
    if (word.length() == 0) continue;
    while ((int)word.length() > maxChars) {           // very long word: hard split
      if (line.length()) { pushLine(out, n, maxOut, line); line = ""; }
      pushLine(out, n, maxOut, word.substring(0, maxChars));
      word = word.substring(maxChars);
    }
    if (line.length() == 0) line = word;
    else if ((int)(line.length() + 1 + word.length()) <= maxChars) line += " " + word;
    else { pushLine(out, n, maxOut, line); line = word; }
  }
  if (line.length()) pushLine(out, n, maxOut, line);
  return n;
}

void showBubble(const String& text, unsigned long ms) {
  if (!oledOk) return;
  oled.clearDisplay();
  oled.drawRoundRect(0, 0, 128, 52, 10, SSD1306_WHITE);        // bubble
  oled.fillTriangle(18, 51, 34, 51, 10, 63, SSD1306_WHITE);    // tail

  String lines[6];
  int size, n = 0;
  for (size = 2; size >= 1; size--) {                          // big text if it fits
    n = wrapText(text, 116 / (6 * size), lines, 6);
    if (n <= 44 / (8 * size + 2)) break;
  }
  if (size < 1) size = 1;
  int lineH = 8 * size + 2;
  n = min(n, 44 / lineH);

  oled.setTextSize(size);
  int y = 26 - (n * lineH - 2) / 2;
  for (int i = 0; i < n; i++) {
    int w = lines[i].length() * 6 * size;
    oled.setCursor(64 - w / 2, y + i * lineH);
    oled.print(lines[i]);
  }
  oled.display();
  bubbleUntil = ms ? millis() + ms : 0;
  oledBusy = true;
}

void clearBubble() {
  if (!oledOk) return;
  oled.clearDisplay();
  oled.display();
  bubbleUntil = 0;
  oledBusy = false;
  infoRedraw = true;               // the info screens take the OLED back
}

// ================= buzzer =================
struct Note { uint16_t freq; uint16_t ms; };   // freq 0 = pause, ms 0 = end
const Note BEEP_CHIRP[]    = { {1800, 60}, {0, 40}, {2400, 90}, {0, 0} };
const Note BEEP_YES[]      = { {1500, 70}, {2000, 70}, {2600, 120}, {0, 0} };
const Note BEEP_HMM[]      = { {700, 150}, {620, 150}, {700, 220}, {0, 0} };
const Note BEEP_QUESTION[] = { {1200, 90}, {0, 50}, {1400, 90}, {1900, 170}, {0, 0} };
const Note BEEP_NUDGE[]    = { {1000, 70}, {0, 60}, {1300, 110}, {0, 0} };
const Note BEEP_YAWN[]     = { {900, 200}, {750, 250}, {550, 380}, {0, 0} };
const Note BEEP_WOBBLE[]   = { {600, 70}, {900, 70}, {600, 70}, {900, 70}, {600, 70}, {900, 120}, {0, 0} };
const Note BEEP_ALARM[]    = { {2000, 120}, {0, 80}, {2000, 120}, {0, 80}, {2600, 300}, {0, 0} };
const Note BEEP_FANFARE[]  = { {1047, 110}, {1319, 110}, {1568, 110}, {0, 60}, {1319, 90}, {2093, 320}, {0, 0} };
const Note BEEP_COMMIT[]   = { {1319, 70}, {1568, 70}, {2093, 160}, {0, 0} };

const Note* melody = nullptr;
int noteIdx = 0;
unsigned long noteEnd = 0;

void startNote() {
  const Note& n = melody[noteIdx];
  if (n.ms == 0) { noTone(BUZZER_PIN); melody = nullptr; return; }
  if (n.freq) tone(BUZZER_PIN, n.freq); else noTone(BUZZER_PIN);
  noteEnd = millis() + n.ms;
}

void playBeep(const String& name) {
  if      (name == "chirp")    melody = BEEP_CHIRP;
  else if (name == "yes")      melody = BEEP_YES;
  else if (name == "hmm")      melody = BEEP_HMM;
  else if (name == "question") melody = BEEP_QUESTION;
  else if (name == "nudge")    melody = BEEP_NUDGE;
  else if (name == "yawn")     melody = BEEP_YAWN;
  else if (name == "wobble")   melody = BEEP_WOBBLE;
  else if (name == "alarm")    melody = BEEP_ALARM;
  else if (name == "fanfare")  melody = BEEP_FANFARE;
  else if (name == "commit")   melody = BEEP_COMMIT;
  else return;
  noteIdx = 0;
  startNote();
}

void updateBeep() {
  if (melody && millis() >= noteEnd) { noteIdx++; startNote(); }
}

// ================= focus timer =================
unsigned long focusEnd = 0;      // 0 = no timer running
long lastTimerShown = -1;

void showTimer(long secLeft) {
  if (!oledOk) return;
  char buf[8];
  snprintf(buf, sizeof(buf), "%02ld:%02ld", secLeft / 60, secLeft % 60);
  oled.clearDisplay();
  oled.setTextSize(1);
  oled.setCursor(49, 8);
  oled.print("focus");
  oled.setTextSize(3);
  oled.setCursor(19, 28);         // 5 chars x 18 px = 90 px, centered
  oled.print(buf);
  oled.display();
}

void updateTimer() {
  if (!focusEnd) return;
  if ((long)(millis() - focusEnd) >= 0) {
    focusEnd = 0;
    showBubble("Time's up!", 6000);
    playBeep("alarm");
    return;
  }
  long secLeft = (focusEnd - millis() + 999) / 1000;
  if (!oledBusy && secLeft != lastTimerShown) {          // speech bubbles (timed or sticky) win, countdown comes back after
    lastTimerShown = secLeft;
    showTimer(secLeft);
  }
}

// ================= temperature (DHT22) =================
DHT dht(DHT_PIN, DHT_TYPE);
float tempC = NAN, humidity = NAN;
unsigned long lastDhtRead = 0, lastDhtGood = 0;

void updateDht() {
  unsigned long now = millis();
  if (lastDhtRead && now - lastDhtRead < 5000) return;      // the DHT22 only needs a read every 2 s
  lastDhtRead = now;
  float t = dht.readTemperature();
  float h = dht.readHumidity();
  if (!isnan(t) && !isnan(h)) {                             // a failed read keeps the last good value
    tempC = t;
    humidity = h;
    lastDhtGood = now;
  }
}

bool tempValid() { return lastDhtGood && millis() - lastDhtGood < 30000; }

// ================= Adafruit IO (temperature only) =================
// Runs in its own task, so the HTTPS handshake never freezes the duck's animation.
void aioPublish() {
  if (WiFi.status() != WL_CONNECTED || !tempValid()) return;
  WiFiClientSecure client;
  client.setInsecure();                                     // encrypted, but the server certificate isn't checked
  HTTPClient http;
  http.setConnectTimeout(5000);
  http.setTimeout(5000);
  String url = String("https://io.adafruit.com/api/v2/") + AIO_USER + "/feeds/" + AIO_FEED + "/data";
  if (!http.begin(client, url)) return;
  http.addHeader("X-AIO-Key", AIO_KEY);
  http.addHeader("Content-Type", "application/json");
  int code = http.POST("{\"value\":" + String(tempC, 1) + "}");
  Serial.printf("Adafruit IO: %d\n", code);
  http.end();
}

void aioTask(void*) {
  vTaskDelay(20000 / portTICK_PERIOD_MS);                   // let the first sensor reading arrive
  for (;;) {
    aioPublish();
    vTaskDelay(AIO_INTERVAL_MS / portTICK_PERIOD_MS);
  }
}

// ================= study info (pushed by Spring Boot) =================
long studyTodayBase = 0;          // seconds studied today, as of studyStamp
long studyActiveBase = -1;        // seconds into the running session, -1 = none
unsigned long studyStamp = 0;     // millis() when Spring last told us, 0 = never

bool studyKnown() { return studyStamp && millis() - studyStamp < 300000UL; }   // Spring refreshes every 30 s
long studyElapsed() { return (millis() - studyStamp) / 1000; }
long studyToday()  { return studyTodayBase + (studyActiveBase >= 0 ? studyElapsed() : 0); }
long studyActive() { return studyActiveBase >= 0 ? studyActiveBase + studyElapsed() : -1; }

String fmtStudy(long sec) {
  long m = sec / 60;
  char buf[12];
  if (m < 60) snprintf(buf, sizeof(buf), "%ld min", m);
  else snprintf(buf, sizeof(buf), "%ldh %02ldm", m / 60, m % 60);
  return String(buf);
}

// ================= OLED info screens: clock -> temperature -> study =================
#define INFO_SCREENS   3
#define INFO_SCREEN_MS 5000
uint8_t infoScreen = 0;
unsigned long infoSwitchAt = 0, infoDrawnAt = 0;

bool timeValid() { return time(nullptr) > 1700000000; }    // false until NTP has set the clock

bool infoAvailable(uint8_t s) { return s != 2 || studyKnown(); }

void centerText(const char* s, int size, int y) {
  oled.setTextSize(size);
  int w = strlen(s) * 6 * size;
  oled.setCursor(max(0, 64 - w / 2), y);
  oled.print(s);
}

void drawInfo() {
  oled.clearDisplay();
  char buf[24];
  if (infoScreen == 0) {                                    // clock
    struct tm t;
    if (timeValid() && getLocalTime(&t, 0)) {
      strftime(buf, sizeof(buf), "%H:%M", &t);
      centerText(buf, 4, 12);                               // 5 chars x 24 px = 120 px
      strftime(buf, sizeof(buf), "%a %d %b", &t);
      centerText(buf, 1, 54);
    } else {
      centerText("--:--", 4, 12);
      centerText("no clock yet", 1, 54);
    }
  } else if (infoScreen == 1) {                             // temperature
    centerText("temperature", 1, 4);
    if (tempValid()) {
      snprintf(buf, sizeof(buf), "%.1f", tempC);
      oled.setTextSize(3);
      int w = (strlen(buf) + 2) * 18;                       // digits + degree sign + C
      oled.setCursor(max(0, 64 - w / 2), 20);
      oled.print(buf);
      oled.write(248);                                      // degree sign in the cp437 font (247 is the "≈" sign)
      oled.print("C");
      snprintf(buf, sizeof(buf), "humidity %.0f%%", humidity);
      centerText(buf, 1, 54);
    } else {
      centerText("no sensor", 2, 24);
    }
  } else {                                                  // study time
    centerText("study today", 1, 4);
    centerText(fmtStudy(studyToday()).c_str(), 3, 20);      // up to 7 chars x 18 px = 126 px
    if (studyActive() >= 0) {
      snprintf(buf, sizeof(buf), "session %s", fmtStudy(studyActive()).c_str());
      centerText(buf, 1, 54);
    } else {
      centerText("not studying", 1, 54);
    }
  }
  oled.display();
}

void updateInfo() {
  if (!oledOk || oledBusy || focusEnd) return;              // bubbles and the focus countdown win
  unsigned long now = millis();
  if (now - infoSwitchAt >= INFO_SCREEN_MS) {
    infoSwitchAt = now;
    for (int i = 0; i < INFO_SCREENS; i++) {                // next screen that has something to show
      infoScreen = (infoScreen + 1) % INFO_SCREENS;
      if (infoAvailable(infoScreen)) break;
    }
    infoRedraw = true;
  }
  if (!infoRedraw && now - infoDrawnAt < 1000) return;      // otherwise refresh once a second
  infoRedraw = false;
  infoDrawnAt = now;
  drawInfo();
}

// ================= reporting to Spring Boot =================
// shout "ducky <uptime>" to the whole network every 3 s so Spring can find us
void sendBeacon() {
  udp.beginPacket(WiFi.broadcastIP(), DISCOVERY_PORT);
  udp.print("ducky ");
  udp.print(millis() / 1000);
  udp.endPacket();
}

// whoever sends us commands is Spring, so that's where events go
void rememberServer() {
  serverIP = server.client().remoteIP();
  haveServer = true;
}

// Events go through a queue to their own task: if the laptop is closed, the HTTP timeout
// used to freeze the animation for ~0.8 s on every pick-up.
QueueHandle_t reportQ = nullptr;

void report(const char* event) {             // event must be a string literal (only the pointer is queued)
  if (!haveServer || !reportQ) return;
  xQueueSend(reportQ, &event, 0);            // queue full: drop it, never wait
}

void reportTask(void*) {
  const char* event;
  for (;;) {
    if (xQueueReceive(reportQ, &event, portMAX_DELAY) != pdTRUE) continue;
    if (WiFi.status() != WL_CONNECTED) continue;
    HTTPClient http;
    http.setConnectTimeout(1000);
    http.setTimeout(1000);
    String url = "http://" + serverIP.toString() + ":" + String(SPRING_PORT) + "/api/event/" + event;
    if (http.begin(url)) {
      http.POST("");
      http.end();
    }
  }
}

// ================= pick-up detection (MPU6050) =================
#define MPU_ADDR       0x68
#define ACC_MOVE       0.15f   // g away from resting   -> moving
#define GYRO_MOVE      40.0f   // deg/s                 -> moving
#define ACC_STILL_DELTA 0.03f  // g change between two samples -> still (angle-independent)
#define GYRO_STILL     10.0f   // deg/s                 -> still
#define TRIM_AFTER_MS  10000   // resting this long = slowly re-trim the reference
#define TRIM_ALPHA     0.002f  // how fast (per 20 ms sample, about a 10 s time constant)
#define CAL_MAX_GYRO   30.0f   // deg/s: a voice-triggered recalibration refuses if it moved more than this
#define PICKUP_SAMPLES 5       // 5 x 20 ms of motion = picked up
#define PUTDOWN_MS     1500    // this long still = put down
#define SHAKE_GYRO     200.0f  // deg/s that counts as a shake sample
#define SHAKE_SCORE    6.0f    // how much shaking before it gets dizzy

bool mpuOk = false;
bool pickedUp = false;
String stateBeforePickup = "idle";
float gBias[3] = {0, 0, 0};
float accRest = 1.0f;
float restG[3] = {0, 0, 1};      // gravity direction when sitting normally
float lastA[3] = {0, 0, 1};
float shakeScore = 0;
unsigned long dizzyUntil = 0;
int movingCount = 0;
unsigned long stillSince = 0;
unsigned long restSince = 0;     // not picked up and quiet since...
unsigned long lastImu = 0;
// averages collected while the duck sits still after a pick-up: they become the new "at rest" reference
float stillSumA = 0, stillSumG[3] = {0, 0, 0};
int stillN = 0;

bool mpuBegin() {
  Wire.beginTransmission(MPU_ADDR);
  Wire.write(0x6B);            // power management register
  Wire.write(0);               // wake up
  return Wire.endTransmission() == 0;
}

bool readRaw(float a[3], float g[3]) {
  Wire.beginTransmission(MPU_ADDR);
  Wire.write(0x3B);
  if (Wire.endTransmission(false) != 0) return false;
  if (Wire.requestFrom(MPU_ADDR, 14) != 14) return false;
  int16_t v[7];
  for (int i = 0; i < 7; i++) {
    uint8_t h = Wire.read();
    uint8_t l = Wire.read();
    v[i] = (int16_t)((h << 8) | l);
  }
  for (int i = 0; i < 3; i++) {
    a[i] = v[i] / 16384.0f;      // ±2 g range
    g[i] = v[i + 4] / 131.0f;    // ±250 deg/s range (v[3] is temperature)
  }
  return true;
}

// learns what "sitting still" looks like (about 0.5 s). At boot the duck must be on the desk;
// strict=true (voice command) refuses and keeps the old values if the duck was moving.
bool calibrateImu(bool strict) {
  float a[3], g[3], sumA = 0, sumG[3] = {0, 0, 0}, sumV[3] = {0, 0, 0}, maxGyro = 0;
  int n = 0;
  for (int i = 0; i < 100; i++) {
    if (readRaw(a, g)) {
      sumA += sqrtf(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]);
      for (int k = 0; k < 3; k++) { sumG[k] += g[k]; sumV[k] += a[k]; }
      float gm = sqrtf(g[0] * g[0] + g[1] * g[1] + g[2] * g[2]);   // raw, so it still contains the sensor's own bias (a few deg/s)
      if (gm > maxGyro) maxGyro = gm;
      n++;
    }
    delay(5);
  }
  if (n == 0) { if (!strict) mpuOk = false; return false; }
  if (strict && maxGyro > CAL_MAX_GYRO) return false;              // it was being moved
  accRest = sumA / n;
  for (int k = 0; k < 3; k++) gBias[k] = sumG[k] / n;
  float len = sqrtf(sumV[0] * sumV[0] + sumV[1] * sumV[1] + sumV[2] * sumV[2]);
  if (len > 0) for (int k = 0; k < 3; k++) { restG[k] = sumV[k] / len; lastA[k] = sumV[k] / n; }
  return true;
}

// the voice command / the /calibrate page: treat the way the duck sits right now as "at rest"
void recalibrate() {
  showBubble("Hold still...", 0);
  if (!calibrateImu(true)) {
    showBubble("I moved, try again", 2500);
    playBeep("hmm");
    return;
  }
  movingCount = 0;
  stillSince = 0;
  restSince = 0;
  stillN = 0;
  if (pickedUp) {                              // it was stuck "flying": back to what it was doing
    pickedUp = false;
    applyAnim(stateBeforePickup);
  }
  showBubble("Calibrated!", 2000);
  playBeep("yes");
}

// gravity pointing the opposite way from normal = upside down
bool isFaceDown() {
  float len = sqrtf(lastA[0] * lastA[0] + lastA[1] * lastA[1] + lastA[2] * lastA[2]);
  if (len < 0.1f) return false;
  float dot = (lastA[0] * restG[0] + lastA[1] * restG[1] + lastA[2] * restG[2]) / len;
  return dot < -0.6f;
}

void onPickedUp() {
  stateBeforePickup = state;
  applyAnim("fly");
  showBubble("Wheee!", 2000);
  playBeep("yes");
  report("pickup");
}

void onPutDown() {
  applyAnim(stateBeforePickup);
  report(isFaceDown() ? "facedown" : "putdown");
}

void updateImu() {
  if (!mpuOk || millis() - lastImu < 20) return;
  lastImu = millis();

  float a[3], g[3];
  if (!readRaw(a, g)) return;
  // how much the acceleration changed since the last sample: ~0 whenever the duck is still, at ANY angle
  float accDelta = fabsf(a[0] - lastA[0]) + fabsf(a[1] - lastA[1]) + fabsf(a[2] - lastA[2]);
  for (int k = 0; k < 3; k++) lastA[k] = a[k];
  float accMag = sqrtf(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]);
  float accDev = fabsf(accMag - accRest);
  float gx = g[0] - gBias[0], gy = g[1] - gBias[1], gz = g[2] - gBias[2];
  float gyro = sqrtf(gx * gx + gy * gy + gz * gz);

  // shaking: lots of fast rotation in a short time
  shakeScore = shakeScore * 0.95f + (gyro > SHAKE_GYRO ? 1.0f : 0.0f);
  if (shakeScore > SHAKE_SCORE && millis() > dizzyUntil) {
    dizzyUntil = millis() + 3000;
    showBubble("Whoa, dizzy!", 2500);
    playBeep("wobble");
  }

  bool moving = accDev > ACC_MOVE || gyro > GYRO_MOVE;
  // "still" no longer compares against the magnitude learned at boot: that value is off by up to
  // ~0.1 g at other angles (uncalibrated axis offsets), which kept the duck "flying" after it was
  // put down tilted. Change between samples is the same at every angle.
  bool still  = accDelta < ACC_STILL_DELTA && gyro < GYRO_STILL;
  unsigned long now = millis();

  if (!pickedUp) {
    movingCount = moving ? movingCount + 1 : 0;
    if (movingCount >= PICKUP_SAMPLES) {
      pickedUp = true;
      stillSince = 0;
      restSince = 0;
      onPickedUp();
    }
    // automatic version 2: lying quietly for a while, keep the reference fresh (temperature drift etc.)
    if (still && accDev < ACC_MOVE * 0.8f) {
      if (!restSince) restSince = now;
      else if (now - restSince > TRIM_AFTER_MS) {
        accRest += TRIM_ALPHA * (accMag - accRest);
        for (int k = 0; k < 3; k++) gBias[k] += TRIM_ALPHA * (g[k] - gBias[k]);
      }
    } else {
      restSince = 0;
    }
  } else if (still) {
    if (!stillSince) {                                      // start collecting the new resting values
      stillSince = now;
      stillSumA = 0;
      stillSumG[0] = stillSumG[1] = stillSumG[2] = 0;
      stillN = 0;
    }
    stillSumA += accMag;
    for (int k = 0; k < 3; k++) stillSumG[k] += g[k];
    stillN++;
    if (now - stillSince > PUTDOWN_MS) {
      // automatic version 1: it has been quiet for PUTDOWN_MS, so however it is sitting now is "at rest"
      if (stillN >= 20) {
        accRest = stillSumA / stillN;
        for (int k = 0; k < 3; k++) gBias[k] = stillSumG[k] / stillN;
      }
      pickedUp = false;
      movingCount = 0;
      restSince = 0;
      onPutDown();
    }
  } else {
    stillSince = 0;
  }
}

// ================= web + OTA =================
void handleState() {
  rememberServer();
  if (server.hasArg("anim")) {
    String s = server.arg("anim");
    if (pickedUp) stateBeforePickup = s;   // applied once the duck is put down
    else applyAnim(s);
  }
  server.send(200, "text/plain", "state: " + state);
}

// /say?text=Yup!&beep=chirp&ms=3000   (ms=0 keeps the bubble up)
void handleSay() {
  rememberServer();
  String text = server.arg("text");
  String beep = server.arg("beep");
  unsigned long ms = server.hasArg("ms") ? server.arg("ms").toInt() : 3000;
  if (text.length()) showBubble(text, ms);
  if (beep.length()) playBeep(beep);
  server.send(200, "text/plain", "ok");
}

// /scene?name=night or /scene?name=day
void handleScene() {
  rememberServer();
  night = server.arg("name") == "night";
  lastFrame = 0;                    // redraw right away
  server.send(200, "text/plain", night ? "night" : "day");
}

// /timer?sec=1500 starts a countdown, sec=0 stops it
void handleTimer() {
  rememberServer();
  long sec = server.arg("sec").toInt();
  focusEnd = sec > 0 ? millis() + (unsigned long)sec * 1000UL : 0;
  lastTimerShown = -1;
  if (!focusEnd) infoRedraw = true;                        // countdown gone: the info screens come back
  server.send(200, "text/plain", "ok");
}

// /calibrate: "treat the way I'm sitting right now as at rest" (the voice command and the web page call this)
void handleCalibrate() {
  rememberServer();
  if (!mpuOk) { server.send(503, "text/plain", "no motion sensor"); return; }
  recalibrate();
  server.send(200, "text/plain", "ok");
}

// /studyinfo?today=4500&active=1200   seconds studied today and in the running session (active=-1: none)
void handleStudyInfo() {
  rememberServer();
  studyTodayBase = server.arg("today").toInt();
  studyActiveBase = server.hasArg("active") ? server.arg("active").toInt() : -1;
  studyStamp = millis();
  server.send(200, "text/plain", "ok");
}

void setupOTA() {
  ArduinoOTA.setHostname("ducky");
  ArduinoOTA.setPassword(OTA_PASS);
  ArduinoOTA.onStart([]() { showBubble("Updating...", 0); });
  ArduinoOTA.onProgress([](unsigned int done, unsigned int total) {
    static int last = -1;
    int pct = done * 100 / total;
    if (pct != last && pct % 5 == 0) {
      last = pct;
      showBubble("Updating " + String(pct) + "%", 0);
    }
  });
  ArduinoOTA.onEnd([]() { showBubble("Brb!", 0); });
  ArduinoOTA.onError([](ota_error_t e) { showBubble("Update failed", 0); });
  ArduinoOTA.begin();
}

// the web server and OTA start the first time WiFi is up (they can't start without a network)
bool netStarted = false;

void startNetwork() {
  Serial.print("Connected to ");
  Serial.print(WiFi.SSID());
  Serial.print(", IP: ");
  Serial.println(WiFi.localIP());
  setupOTA();
  server.on("/state", handleState);
  server.on("/say", handleSay);
  server.on("/timer", handleTimer);
  server.on("/scene", handleScene);
  server.on("/calibrate", handleCalibrate);
  server.on("/studyinfo", handleStudyInfo);
  server.begin();
  netStarted = true;
}

void setup() {
  Serial.begin(115200);

  tft.begin(40000000);
  tft.fillScreen(BG);

  Wire.begin(21, 22);
  Wire.setClock(400000);
  oledOk = oled.begin(SSD1306_SWITCHCAPVCC, 0x3C);
  if (!oledOk) Serial.println("OLED not found");
  oled.setRotation(2);              // move to tft.setRotation(2) if you flipped the round one
  oled.setTextColor(SSD1306_WHITE);
  oled.cp437(true);                 // so write(248) draws a degree sign
  dht.begin();
  showBubble("...", 0);

  mpuOk = mpuBegin();
  if (mpuOk) calibrateImu(false);
  else Serial.println("MPU6050 not found");

  WiFi.mode(WIFI_STA);
  for (auto& net : WIFI_NETWORKS) wifiMulti.addAP(net[0], net[1]);
  // try for ~15 s; on an unknown network the duck still boots and animates, and keeps retrying in loop()
  unsigned long wifiStart = millis();
  while (wifiMulti.run() != WL_CONNECTED && millis() - wifiStart < 15000) delay(500);

  configTzTime(TZ_INFO, "pool.ntp.org", "time.google.com");   // clock for the OLED (syncs once online)
  xTaskCreatePinnedToCore(aioTask, "aio", 10240, nullptr, 1, nullptr, 0);
  reportQ = xQueueCreate(8, sizeof(const char*));
  xTaskCreatePinnedToCore(reportTask, "report", 6144, nullptr, 1, nullptr, 0);

  if (WiFi.status() == WL_CONNECTED) {
    startNetwork();
    showBubble("Hi!", 2000);
  } else {
    Serial.println("No known WiFi yet");
    showBubble("No WiFi :(", 4000);
  }
  playBeep("chirp");
}

void loop() {
  if (netStarted) {
    ArduinoOTA.handle();
    server.handleClient();
  }

  bool online = WiFi.status() == WL_CONNECTED;
  // retry quickly once a known network exists; while offline only every 30 s, since each try blocks a few seconds
  if (millis() - lastWifiCheck > (netStarted ? 5000UL : 30000UL)) {
    lastWifiCheck = millis();
    if (!online) online = wifiMulti.run(3000) == WL_CONNECTED;
  }
  if (online && !netStarted) {
    startNetwork();
    showBubble("Online!", 2000);
  }
  if (WiFi.status() == WL_CONNECTED && millis() - lastBeacon > 3000) {
    lastBeacon = millis();
    sendBeacon();
  }
  updateBeep();
  updateImu();
  updateDht();
  updateTimer();
  updateInfo();

  if (bubbleUntil && millis() >= bubbleUntil) clearBubble();

  unsigned long now = millis();
  bool redraw = false;

  if (anim == &A_WALK && now - lastNearScroll >= NEAR_SCROLL_MS) {   // ground moves only while walking
    lastNearScroll = now;
    nearOffset = (nearOffset + 1) % BG_NEAR_W;
    redraw = true;
  }
  if (now - lastFarScroll >= FAR_SCROLL_MS) {
    lastFarScroll = now;
    farOffset = (farOffset + 1) % BG_FAR_W;
    redraw = true;
  }
  if (now - lastFrame >= anim->ms) {
    lastFrame = now;
    shown = frame;
    frame = (frame + 1) % anim->len;
    redraw = true;
  }
  if (redraw) renderDuck();
}