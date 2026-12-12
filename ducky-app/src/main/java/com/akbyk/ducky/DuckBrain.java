package com.akbyk.ducky;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.text.Normalizer;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Component
public class DuckBrain {

    private static final Logger log = LoggerFactory.getLogger(DuckBrain.class);

    private enum Mode { ASLEEP, LISTENING }

    private record Reply(String text, String beep) {}

    private record Fidget(String anim, long ms) {}

    // ---------- things the duck says ----------

    private static final Reply WAKE_REPLY        = new Reply("Yup!", "chirp");
    private static final Reply LATE_REPLY        = new Reply("It's late...", "yawn");
    private static final Reply PICKUP_WAKE_REPLY = new Reply("You need me?", "question");
    private static final Reply GOODNIGHT_REPLY   = new Reply("Goodnight!", "yawn");
    private static final Reply TIMER_STOP_REPLY  = new Reply("Timer stopped", "hmm");
    private static final Reply MORNING_REPLY     = new Reply("Good morning!", "chirp");

    private static final List<Reply> GET_IT_REPLIES = List.of(
            new Reply("Hmm...", "hmm"),
            new Reply("Yes!", "yes"),
            new Reply("A little more explanation please...", "question")
    );

    // said when you pause for a while mid-explanation
    private static final List<Reply> NUDGE_REPLIES = List.of(
            new Reply("Go on...", "nudge"),
            new Reply("And?", "nudge"),
            new Reply("Mhm?", "nudge"),
            new Reply("Then what?", "nudge"),
            new Reply("Keep going!", "nudge")
    );

    // said when it starts wandering around
    private static final List<Reply> WALK_REPLIES = List.of(
            new Reply("Walk with me...", "chirp"),
            new Reply("Pacing helps!", "chirp"),
            new Reply("Let's walk it out", "chirp"),
            new Reply("Waddle time", "chirp"),
            new Reply("Thinking stroll!", "chirp")
    );

    private static final List<Reply> THANKS_REPLIES = List.of(
            new Reply("Anytime!", "yes"),
            new Reply("Happy to help!", "yes"),
            new Reply("Quack anytime!", "yes")
    );

    // little things it does on its own while asleep
    private static final List<Fidget> FIDGETS = List.of(
            new Fidget("lookback", 2000),
            new Fidget("walk", 3000),
            new Fidget("stand", 2400)
    );

    private static final long NOD_MS = 720;   // 4 frames x 180 ms on the ESP32

    // ---------- settings ----------

    private final DuckService duck;
    private final StudyTracker study;
    private final StudyPusher studyPusher;
    private final TemperatureService temperature;
    private final String listenAnim;
    private final long walkAfterMs, nudgeAfterMs, quietAfterMs, sleepMs, reactMs;
    private final long fidgetMinMs, fidgetMaxMs;
    private final double nodChance;
    private final int focusMinutes;
    private final ScheduledExecutorService loop = Executors.newSingleThreadScheduledExecutor();
    private final Random random = new Random();

    // ---------- state (only touched on the loop thread) ----------

    private Mode mode = Mode.ASLEEP;
    private boolean muted;           // face down: ignores everything until flipped back
    private boolean greetOnPutdown;  // picked up while asleep: say hi once it's set down
    private boolean speaking;
    private long lastSpeechEnd;
    private long talkStart;          // 0 = you're quiet
    private boolean nudged;          // already said "go on" during this pause
    private boolean wandering;
    private boolean walkingNow;
    private long nextWanderSwitch;
    private long nextFidget;
    private long reactingUntil;      // 0 = no one-shot animation playing
    private boolean night;           // night background after "good night duck"

    public DuckBrain(DuckService duck,
                     StudyTracker study,
                     StudyPusher studyPusher,
                     TemperatureService temperature,
                     @Value("${duck.listen-anim:listen}") String listenAnim,
                     @Value("${brain.walk-after-ms:60000}") long walkAfterMs,
                     @Value("${brain.nudge-after-ms:3800}") long nudgeAfterMs,
                     @Value("${brain.quiet-after-ms:8800}") long quietAfterMs,
                     @Value("${brain.sleep-ms:0}") long sleepMs,
                     @Value("${brain.react-ms:1500}") long reactMs,
                     @Value("${brain.nod-chance:0.6}") double nodChance,
                     @Value("${brain.fidget-min-ms:180000}") long fidgetMinMs,
                     @Value("${brain.fidget-max-ms:480000}") long fidgetMaxMs,
                     @Value("${brain.focus-minutes:25}") int focusMinutes) {
        this.duck = duck;
        this.study = study;
        this.studyPusher = studyPusher;
        this.temperature = temperature;
        this.listenAnim = listenAnim;
        this.walkAfterMs = walkAfterMs;
        this.nudgeAfterMs = nudgeAfterMs;
        this.quietAfterMs = quietAfterMs;
        this.sleepMs = sleepMs;
        this.reactMs = reactMs;
        this.nodChance = nodChance;
        this.fidgetMinMs = fidgetMinMs;
        this.fidgetMaxMs = fidgetMaxMs;
        this.focusMinutes = focusMinutes;
    }

    @PostConstruct
    void start() {
        loop.execute(() -> {
            resetDuck();
            scheduleFidget();
        });
        loop.scheduleAtFixedRate(this::safeTick, 500, 250, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        loop.shutdownNow();
    }

    // ---------- events from the mic ----------

    @EventListener
    public void onSpeechStarted(DuckEvents.SpeechStarted e) {
        loop.execute(() -> {
            speaking = true;
            if (mode != Mode.LISTENING) return;     // asleep: talking is ignored
            nudged = false;
            if (talkStart == 0) {
                talkStart = now();
                setAnim(baseAnim());
            }
        });
    }

    @EventListener
    public void onSpeechEnded(DuckEvents.SpeechEnded e) {
        loop.execute(() -> {
            speaking = false;
            lastSpeechEnd = now();
            // short pause: sometimes nod along, like "mhm"
            if (mode == Mode.LISTENING && talkStart > 0 && reactingUntil == 0
                    && random.nextDouble() < nodChance) {
                play("nod", NOD_MS);
            }
        });
    }

    @EventListener
    public void onPhrase(DuckEvents.PhraseHeard e) {
        String text = e.text().toLowerCase();
        loop.execute(() -> {
            if (muted) return;
            if (VoicePhrases.isWake(text)) {
                wake(isLate() ? LATE_REPLY : WAKE_REPLY, true);
                return;
            }
            if (VoicePhrases.isGoodMorning(text)) {   // works asleep or awake
                setScene(false);
                wake(MORNING_REPLY, true);
                return;
            }
            if (VoicePhrases.isCalibrate(text)) {     // works asleep or awake: it's the "I'm stuck flying" escape hatch
                calibrateDuck();
                return;
            }
            if (mode != Mode.LISTENING) return;     // everything below only works while awake

            if (VoicePhrases.isGetIt(text))          react(pick(GET_IT_REPLIES));
            else if (VoicePhrases.isThanks(text))    goToSleep(pick(THANKS_REPLIES));
            else if (VoicePhrases.isGoodnight(text)) {
                setScene(true);
                goToSleep(GOODNIGHT_REPLY);
            }
            else if (VoicePhrases.isFocus(text))     startFocus();
            else if (VoicePhrases.isStopTimer(text)) stopFocus();
            else if (VoicePhrases.isTime(text))      tellTime();
            else if (VoicePhrases.isCoin(text))      flipCoin();
            else if (VoicePhrases.isDice(text))      rollDice();
            else if (VoicePhrases.isStudyStart(text)) startStudy();
            else if (VoicePhrases.isStudyStop(text))  stopStudy();
            else if (VoicePhrases.isStudyToday(text)) studyToday();
            else if (VoicePhrases.isAverageTemp(text)) averageTemperature();
            // new phrases: add an else-if here
        });
    }

    // ---------- events from the ESP32's motion sensor ----------

    @EventListener
    public void onMotion(DuckEvents.Motion e) {
        loop.execute(() -> {
            switch (e.what()) {
                case "pickup" -> {
                    if (mode == Mode.ASLEEP && !muted) greetOnPutdown = true;
                }
                case "putdown" -> {
                    if (muted) {
                        muted = false;                       // flipped back up: listens for the wake phrase again
                        log.info("Duck unmuted");
                    } else if (greetOnPutdown) {
                        greetOnPutdown = false;
                        wake(isLate() ? LATE_REPLY : PICKUP_WAKE_REPLY, false);
                    }
                }
                case "facedown" -> mute();
                default -> { }
            }
        });
    }

    // ---------- Todoist: you checked something off ----------

    @EventListener
    public void onTaskCompleted(DuckEvents.TaskCompleted e) {
        loop.execute(() -> {
            if (muted) return;
            String text = e.count() > 1
                    ? e.count() + " tasks done!"
                    : "Done! " + oledSafe(e.content(), 34);
            play("fly", 2000);
            say(text, "fanfare", 4500);
        });
    }

    // ---------- git: you committed or pushed ----------

    // commits are gathered for a few seconds, so an amend + commit or a quick series cheers once
    private static final long GIT_GATHER_MS = 3000;
    private int pendingCommits;
    private String pendingCommitMsg = "";
    private boolean pendingPush;
    private boolean gitFlushScheduled;

    @EventListener
    public void onGit(DuckEvents.GitActivity e) {
        loop.execute(() -> {
            if (e.push()) {
                pendingPush = true;
            } else {
                pendingCommits++;
                pendingCommitMsg = e.message();
            }
            if (!gitFlushScheduled) {
                gitFlushScheduled = true;
                loop.schedule(this::gitCheer, GIT_GATHER_MS, TimeUnit.MILLISECONDS);
            }
        });
    }

    private void gitCheer() {
        try {
            gitCheerNow();
        } catch (Exception ex) {
            gitFlushScheduled = false;                // never get stuck "scheduled" after an error
            log.warn("Git cheer failed: {}", ex.getMessage());
        }
    }

    private void gitCheerNow() {
        int commits = pendingCommits;
        boolean push = pendingPush;
        String msg = oledSafe(pendingCommitMsg, 28);
        pendingCommits = 0;
        pendingPush = false;
        gitFlushScheduled = false;
        if (muted) return;

        String text;
        if (commits == 0)      text = "Pushed to GitHub!";
        else if (commits == 1) text = msg.isEmpty() ? "Commit!" : "Commit! " + msg;
        else                   text = commits + " commits!";
        if (commits > 0 && push) text += " Pushed!";

        play("fly", push ? 2500 : 1500);
        say(text, push ? "fanfare" : "commit", 4000);
    }

    // the OLED font is plain ASCII: turn "Çalış" into "Calis" and cut long names
    private static String oledSafe(String s, int max) {
        String t = s.replace("ı", "i").replace("İ", "I");
        t = Normalizer.normalize(t, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        t = t.replaceAll("[^\\x20-\\x7E]", "").replaceAll("\\s+", " ").trim();
        if (t.isEmpty()) return "";
        return t.length() <= max ? t : t.substring(0, max - 3) + "...";
    }

    // ---------- the duck appeared (new network, or it restarted) ----------

    @EventListener
    public void onDuckFound(DuckEvents.DuckFound e) {
        loop.execute(() -> {
            reactingUntil = 0;
            forceAnim(baseAnim());     // its screen restarted, so resend what it should be showing
            if (night) setScene(true);
        });
    }

    // ---------- behaviour ----------

    private void wake(Reply reply, boolean justSpoke) {
        mode = Mode.LISTENING;
        talkStart = justSpoke ? now() : 0;   // woken by voice: starts attentive; by pickup: just standing
        lastSpeechEnd = now();
        nudged = false;
        wandering = false;
        greetOnPutdown = false;
        react(reply);
        log.info("Duck is listening");
    }

    // says goodbye, then idles (the reply plays first, then baseAnim() is "idle")
    private void goToSleep(Reply reply) {
        mode = Mode.ASLEEP;
        talkStart = 0;
        wandering = false;
        react(reply);
        scheduleFidget();
        log.info("Duck went to sleep");
    }

    // silence timeout (only if brain.sleep-ms > 0)
    private void sleep() {
        mode = Mode.ASLEEP;
        talkStart = 0;
        wandering = false;
        reactingUntil = 0;
        setAnim("idle");
        say("Zzz...", "none", 2500);
        scheduleFidget();
        log.info("Duck went back to sleep");
    }

    private void mute() {
        muted = true;
        greetOnPutdown = false;
        mode = Mode.ASLEEP;
        talkStart = 0;
        wandering = false;
        reactingUntil = 0;
        setAnim("idle");
        log.info("Duck muted (face down)");
    }

    private void startFocus() {
        try {
            duck.timer(focusMinutes * 60);
            react(new Reply("Focus mode! " + focusMinutes + " min", "chirp"));
        } catch (Exception ex) {
            log.warn("Couldn't reach duck: {}", ex.getMessage());
        }
    }

    private void stopFocus() {
        try {
            duck.timer(0);
            react(TIMER_STOP_REPLY);
        } catch (Exception ex) {
            log.warn("Couldn't reach duck: {}", ex.getMessage());
        }
    }

    // ---------- little helpers: time, coin, dice ----------

    private void tellTime() {
        String now = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"));
        react(new Reply("It's " + now, "chirp"));
    }

    private void flipCoin() {
        react(new Reply("Flipping...", "wobble"));
        String side = random.nextBoolean() ? "Heads!" : "Tails!";
        loop.schedule(() -> react(new Reply(side, "yes")), 1500, TimeUnit.MILLISECONDS);
    }

    private void rollDice() {
        react(new Reply("Rolling...", "wobble"));
        int n = 1 + random.nextInt(6);
        loop.schedule(() -> react(new Reply("You got " + n + "!", "yes")), 1500, TimeUnit.MILLISECONDS);
    }

    // ---------- study tracker ----------

    private void startStudy() {
        if (study.start()) react(new Reply("Let's do this!", "chirp"));
        else react(new Reply("Already on it! " + StudyTracker.format(study.activeSeconds()), "hmm"));
        studyPusher.push();                       // the OLED's study screen follows right away
    }

    private void stopStudy() {
        long sec = study.stop();
        if (sec < 0) react(new Reply("We weren't studying?", "question"));
        else react(new Reply("Nice! " + StudyTracker.format(sec), "yes"));
        studyPusher.push();
    }

    // ---------- recalibrating the motion sensor ----------

    // the duck shows its own "Hold still..." / "Calibrated!" bubble, so Spring only sends the order
    private void calibrateDuck() {
        try {
            duck.calibrate();
            log.info("Asked the duck to recalibrate");
        } catch (Exception ex) {
            log.warn("Couldn't reach duck: {}", ex.getMessage());
        }
    }

    // ---------- temperature (from Adafruit IO) ----------

    private void averageTemperature() {
        if (!temperature.configured()) {
            react(new Reply("No Adafruit key yet", "hmm"));
            return;
        }
        // the web request runs off the brain thread; the answer comes back onto it
        CompletableFuture
                .supplyAsync(() -> {
                    try {
                        return temperature.today();
                    } catch (Exception ex) {
                        log.warn("Adafruit IO failed: {}", ex.getMessage());
                        return null;
                    }
                })
                .thenAccept(result -> loop.execute(() -> {
                    if (result == null) react(new Reply("Can't reach Adafruit", "hmm"));
                    else if (result.isEmpty()) react(new Reply("No temps yet today", "hmm"));
                    else react(new Reply(String.format(Locale.ROOT, "Avg today: %.1f C",
                            result.get().average()), "yes"));
                }));
    }

    private void studyToday() {
        long sec = study.todaySeconds();
        if (sec < 60) react(new Reply("No study yet today", "hmm"));
        else react(new Reply("Today: " + StudyTracker.format(sec), "yes"));
    }

    // talk animation + speech bubble + beep
    private void react(Reply r) {
        play("talk", reactMs);
        say(r.text(), r.beep(), 4000);
    }

    // play a one-shot animation, then tick() returns to the normal one
    private void play(String anim, long ms) {
        reactingUntil = now() + ms;
        send(anim);
    }

    private void tick() {
        long now = now();

        if (reactingUntil > 0 && now >= reactingUntil) {
            reactingUntil = 0;
            setAnim(baseAnim());
        }
        if (mode != Mode.LISTENING) {
            maybeFidget(now);
            return;
        }

        long silence = speaking ? 0 : now - lastSpeechEnd;

        if (sleepMs > 0 && silence > sleepMs) {                       // optional full sleep
            sleep();
            return;
        }
        if (talkStart > 0 && !nudged && reactingUntil == 0 && silence > nudgeAfterMs) {
            nudged = true;                                            // "go on..."
            react(pick(NUDGE_REPLIES));
        }
        if (talkStart > 0 && silence > quietAfterMs) {                // you went quiet: stand, keep listening
            talkStart = 0;
            wandering = false;
            setAnim(baseAnim());
            return;
        }
        if (talkStart > 0 && !wandering && now - talkStart > walkAfterMs) {
            wandering = true;
            walkingNow = true;
            nextWanderSwitch = now + reactMs + rand(4000, 9000);
            react(pick(WALK_REPLIES));
        }
        if (wandering && now >= nextWanderSwitch) {
            walkingNow = !walkingNow;
            nextWanderSwitch = now + (walkingNow ? rand(4000, 9000) : rand(2000, 4000));
            setAnim(baseAnim());
        }
    }

    private void maybeFidget(long now) {
        if (muted || reactingUntil > 0 || now < nextFidget) return;
        Fidget f = pick(FIDGETS);
        play(f.anim(), f.ms());
        scheduleFidget();
    }

    private void scheduleFidget() {
        nextFidget = now() + rand(fidgetMinMs, fidgetMaxMs);
    }

    private String baseAnim() {
        if (mode == Mode.ASLEEP) return "idle";        // not listening
        if (talkStart == 0) return "stand";            // listening, you're quiet
        if (wandering) return walkingNow ? "walk" : "stand";
        return listenAnim;                             // listening, you're talking
    }

    private static boolean isLate() {
        int hour = LocalTime.now().getHour();
        return hour < 5;                               // midnight to 5 am
    }

    // ---------- talking to the ESP32 ----------

    // the ESP32 keeps its last animation across app restarts, so start from a known state
    private void resetDuck() {
        try {
            duck.setState("idle");
        } catch (Exception ex) {
            log.warn("Couldn't reach duck: {}", ex.getMessage());
        }
    }

    private void forceAnim(String anim) {
        try {
            duck.setState(anim);
        } catch (Exception ex) {
            log.warn("Couldn't reach duck: {}", ex.getMessage());
        }
    }

    private void setScene(boolean toNight) {
        night = toNight;
        try {
            duck.scene(toNight ? "night" : "day");
        } catch (Exception ex) {
            log.warn("Couldn't reach duck: {}", ex.getMessage());
        }
    }

    // normal animation changes wait until a one-shot animation has finished
    private void setAnim(String anim) {
        if (reactingUntil > 0) return;
        send(anim);
    }

    private void send(String anim) {
        if (anim.equals(duck.getState())) return;
        try {
            duck.setState(anim);
        } catch (Exception ex) {
            log.warn("Couldn't reach duck: {}", ex.getMessage());
        }
    }

    private void say(String text, String beep, int ms) {
        try {
            duck.say(text, beep, ms);
        } catch (Exception ex) {
            log.warn("Couldn't reach duck: {}", ex.getMessage());
        }
    }

    private void safeTick() {
        try {
            tick();
        } catch (Exception ex) {
            log.error("Brain tick failed", ex);
        }
    }

    private <T> T pick(List<T> items) {
        return items.get(random.nextInt(items.size()));
    }

    private long rand(long min, long max) {
        return min + (long) (random.nextDouble() * (max - min));
    }

    private static long now() {
        return System.currentTimeMillis();
    }
}