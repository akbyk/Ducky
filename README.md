# 🦆 Ducky

<p align="center">
  <img src="docs/duck-walk.gif" width="240" alt="The duck walking on the round display">
  &nbsp;&nbsp;
  <img src="docs/oled-screens.gif" width="404" alt="The OLED cycling through clock, temperature, study time and a commit cheer">
</p>
Sometimes we all need to speak to ourselves to understand our own code so why not have a little friend to accompany us? Ducky is the perfect electronics project to be with you! It listens to you, cheers on you and keeps track on your studying!  
<p></p>

**Tech stack:** an ESP32 running Arduino C++ firmware (FreeRTOS tasks, SPI and I2C displays and sensors, over-the-air updates) talks over WiFi to a Java 21 / Spring Boot app that does offline speech recognition with Vosk and serves a REST API and web dashboard. The two find each other automatically with UDP discovery, and the project integrates Adafruit IO (IoT temperature feed), the Todoist API and git hooks.

---

## What it can do

**Listening companion**
- Wakes up when you call it, then listens while you explain your problem: it plays a listening animation while you talk and sometimes nods when you pause.
- After about 5 s of silence it nudges you ("Go on...", "And?", "Then what?"). After about 10 s it stands and waits.
- If you talk for over a minute without stopping, it starts pacing with you ("Walk with me...").
- While asleep it fidgets on its own every few minutes.

**Motion (MPU6050)**
- Pick it up and it flies ("Wheee!"). Put it down and it goes back to what it was doing.
- Picked up while asleep: it asks "You need me?" once you set it down.
- Face down: muted, ignores everything until you flip it back up.
- Shake it: it gets dizzy.
- Recalibrates itself whenever it's set down at a new angle, plus a voice command in case it ever gets stuck flying.

**Cheers**
- Commits: "Commit! <your message>". Pushes: "Pushed to GitHub!" (via git hooks, instant).
- Todoist: cheers when you check off a task.

**Study tracker**
- Start and stop study sessions by voice or from the web page.
- Keeps a history (last 7 days chart on the web page) and survives app restarts.
- 25-minute focus timer with a countdown on the OLED.

**Info screen (OLED)**
- Cycles every 5 s: clock → temperature and humidity → study time today.
- Speech bubbles and the focus countdown take over when needed.

**Temperature (DHT22 + Adafruit IO)**
- Publishes the room temperature to an Adafruit IO feed every 2 minutes.
- Reads the feed back to answer "what's the average temperature today".

**Other**
- Day and night backgrounds (stars blink at night).
- Finds the Spring app automatically on any WiFi, with no IP addresses to type.
- Boots and animates even on an unknown network, and connects when a known one appears.
- Over-the-air firmware updates.

---

## Voice commands

Say the wake phrase first. Commands marked *anytime* also work while the duck is asleep.

| Say | What happens |
|---|---|
| "okay are you listening" / "hey are you listening" | Wakes up and listens *(anytime)* |
| "good morning duck" | Day background and wakes up *(anytime)* |
| "calibrate the duck" / "reset the duck" | Treats the way it's sitting now as "at rest" *(anytime)* |
| "do you get it" | Answers: "Hmm...", "Yes!" or asks for more explanation |
| "thanks duck" / "thank you duck" | Says goodbye and goes back to sleep |
| "good night duck" | Night background and goes to sleep |
| "what time is it" | Tells the time |
| "flip a coin" | Heads or tails |
| "roll a dice" / "roll the dice" | 1 to 6 |
| "focus time" | Starts a 25-minute focus timer |
| "stop the timer" | Stops it |
| "let's study together" | Starts a study session |
| "i'm done studying" | Ends it and tells you how long it was |
| "how much did we study today" | Today's total |
| "what is the average temperature today" | Today's average from Adafruit IO |

To add a phrase: add it to `VoicePhrases.ALL`, write an `isSomething()` check, and handle it in `DuckBrain.onPhrase()`.

---

## How it works

```
 laptop mic ──► Spring Boot app (Vosk speech recognition, brain, study tracker)
                   │  ▲
     HTTP commands │  │ pickup / putdown / facedown events
                   ▼  │
                 ESP32 duck ──► round display (duck), OLED (info), buzzer
                   │  ▲
                   │  └── MPU6050 (motion), DHT22 (temperature)
                   └────► Adafruit IO (temperature feed) ◄── Spring reads today's average

 git hooks ──► Spring app ──► duck cheers        Todoist API ──► Spring app ──► duck cheers
```

Speech recognition runs on the laptop (offline, with Vosk), so only short commands travel over WiFi.

---

## Build your own

<p align="center"><img src="docs/breadboard.jpg" width="600" alt="Ducky wired up on a breadboard"></p>

### Parts

| Part | Notes |
|---|---|
| ESP32 dev board (30-pin) | |
| GC9A01 1.28" round display (240x240, SPI) | The duck |
| SSD1306 0.96" OLED (128x64, I2C) | Speech bubbles and info screens |
| MPU6050 (GY-521) | Pick-up and face-down detection |
| DHT22 | Temperature and humidity. A bare 4-pin sensor needs a 10k pull-up |
| Passive buzzer | Must be passive: the code plays notes with `tone()` |
| USB power bank or 5V supply | |
| A microphone on your computer | The app listens through it |

### Wiring

Every module runs on **3.3V**. Connect all GNDs together.

| Module | Pin | ESP32 |
|---|---|---|
| GC9A01 | VCC / GND | 3.3V / GND |
| | SCL (SCK) | GPIO 18 |
| | SDA (MOSI) | GPIO 23 |
| | CS | GPIO 5 |
| | DC | GPIO 16 |
| | RST | GPIO 17 |
| | BLK (if present) | 3.3V or unconnected |
| SSD1306 OLED | VCC / GND | 3.3V / GND |
| | SDA | GPIO 21 |
| | SCL | GPIO 22 |
| MPU6050 | VCC / GND | 3.3V / GND |
| | SDA | GPIO 21 (shared with the OLED) |
| | SCL | GPIO 22 (shared with the OLED) |
| DHT22 | VCC / GND | 3.3V / GND |
| | DATA | GPIO 4 (10k to 3.3V for a bare sensor) |
| Buzzer | + / − | GPIO 25 / GND |

Keep the DHT22 away from the ESP32: the board warms up and skews the reading.

### 1. Adafruit IO

1. Create a free account at [io.adafruit.com](https://io.adafruit.com).
2. Create a feed with the key `temperature`.
3. Click the yellow key icon to see your username and key. You need them in the next two steps.

### 2. Firmware (ESP32)

1. Install the ESP32 board package in the Arduino IDE.
2. Install these libraries from the Library Manager:
   - Adafruit GFX Library
   - Adafruit SSD1306
   - Adafruit GC9A01A
   - DHT sensor library (by Adafruit) + Adafruit Unified Sensor
3. Create `ducky_ino/secrets.h` (it is gitignored):
   ```cpp
   #pragma once
   const char* WIFI_NETWORKS[][2] = {
     {"home-wifi", "password"},
     {"phone-hotspot", "password"},   // add as many as you like; it joins the strongest
   };
   const char* OTA_PASS = "choose-an-ota-password";
   ```
4. Create `ducky_ino/aio_secrets.h` (also gitignored):
   ```cpp
   #pragma once
   #define AIO_USER "your-adafruit-username"
   #define AIO_KEY  "your-adafruit-io-key"
   ```
5. Flash `ducky_ino/ducky_ino.ino`. **Keep the duck still on the desk while it boots**: that's when it learns what "at rest" looks like.

Later updates can go over WiFi: the duck shows up as a network port called `ducky` in the Arduino IDE.

### 3. Spring Boot app

Needs Java 21.

1. Download [vosk-model-small-en-us-0.15](https://alphacephei.com/vosk/models) and unzip it into `ducky-app/models/`, so you get `ducky-app/models/vosk-model-small-en-us-0.15/`.
2. Create `ducky-app/local.properties` (gitignored):
   ```properties
   adafruit.user=your-adafruit-username
   adafruit.key=your-adafruit-io-key
   # optional: cheer when you complete Todoist tasks
   todoist.token=your-todoist-api-token
   ```
3. Start it **from the `ducky-app` folder** (the model, the study log and `local.properties` are found relative to it):
   ```
   cd ducky-app
   ./mvnw spring-boot:run        # Windows: mvnw.cmd spring-boot:run
   ```
4. Open [http://localhost:8080](http://localhost:8080). The duck finds the app on its own within a few seconds, as long as both are on the same network.

### 4. Commit cheer (optional)

Point git at the hooks in this repo once, from any folder:

```
git config --global core.hooksPath "/path/to/ducky/git-hooks"
```

Now every commit and push in any repo makes the duck cheer (while the app is running). Without `--global`, inside one repo, it works only for that repo. Note that a global hooks path replaces each repo's own `.git/hooks` folder; these hooks still run a repo's own `post-commit` and `pre-push`.

---

## Web API

| Endpoint | What it does |
|---|---|
| `GET /api/state`, `POST /api/state/{anim}` | Current animation / set one: idle, stand, listen, nod, talk, walk, fly, lookback |
| `GET /api/study`, `POST /api/study/start`, `POST /api/study/stop` | Study tracker |
| `GET /api/temperature` | Today's average, min, max and latest temperature (from Adafruit IO) |
| `POST /api/calibrate` | Same as the voice command |
| `GET /api/mic` | Mic level, for tuning `mic.threshold` |
| `POST /api/git` | Used by the git hooks (only accepted from this computer) |

---

## Credits

- **Duck sprites:** ["Pixel Duck" by Brysia](https://brysiaa.itch.io/pixel-duck-18x19px). The lean / lean_blink frames are my edits of the original base frame. Included in this repo [with the artist's permission](https://itch.io/post/18193441) — if you build your own, please support Brysia by getting the pack.
- **Background:** ["Platformer Art: Pixel" by Kenney](https://kenney.nl/assets/platformer-art-pixel) (CC0).
- **Speech recognition:** [Vosk](https://alphacephei.com/vosk/) with the vosk-model-small-en-us-0.15 model.

---

## Troubleshooting

- **Stuck flying:** say "calibrate the duck", or set it down and leave it still for 2 seconds.
- **"No WiFi :(" on the OLED:** none of the networks in `secrets.h` is in range. It keeps retrying every 30 s.
- **Duck randomly turns off on a power bank:** the power bank's auto shut-off. Try its low-current or always-on mode.
- **Random restarts ("Brownout detector was triggered"):** use a shorter, thicker USB cable.
- **The duck doesn't hear you:** check the mic level on the web page, then adjust `mic.threshold` in `application.properties`.
- **Temperature screen says "no sensor":** check the DHT22 wiring and its pull-up resistor.
