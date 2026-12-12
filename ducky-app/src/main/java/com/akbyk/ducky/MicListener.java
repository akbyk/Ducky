package com.akbyk.ducky;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.vosk.LibVosk;
import org.vosk.LogLevel;
import org.vosk.Model;
import org.vosk.Recognizer;

import javax.sound.sampled.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class MicListener {

    private static final Logger log = LoggerFactory.getLogger(MicListener.class);
    private static final int CHUNK_MS = 50;
    private static final Pattern TEXT = Pattern.compile("\"text\"\\s*:\\s*\"([^\"]*)\"");

    private final ApplicationEventPublisher events;
    private final double threshold;
    private final int startMs;
    private final int silenceMs;
    private final String modelPath;

    private volatile double level;
    private volatile boolean speaking;
    private volatile boolean running = true;

    public MicListener(ApplicationEventPublisher events,
                       @Value("${mic.threshold:0.02}") double threshold,
                       @Value("${mic.start-ms:150}") int startMs,
                       @Value("${mic.silence-ms:1200}") int silenceMs,
                       @Value("${vosk.model-path}") String modelPath) {
        this.events = events;
        this.threshold = threshold;
        this.startMs = startMs;
        this.silenceMs = silenceMs;
        this.modelPath = modelPath;
    }

    @PostConstruct
    void start() {
        Thread t = new Thread(this::run, "mic-listener");
        t.setDaemon(true);
        t.start();
    }

    @PreDestroy
    void stop() {
        running = false;
    }

    private void run() {
        Recognizer rec = loadRecognizer();
        AudioFormat fmt = new AudioFormat(16000f, 16, 1, true, false);

        try (TargetDataLine line = AudioSystem.getTargetDataLine(fmt)) {
            line.open(fmt);
            line.start();
            log.info("Mic listening");

            byte[] buf = new byte[16000 * 2 * CHUNK_MS / 1000];
            int loudMs = 0, quietMs = 0;

            while (running) {
                int n = line.read(buf, 0, buf.length);
                if (n <= 0) continue;

                level = rms(buf, n);
                if (level > threshold) { loudMs += CHUNK_MS; quietMs = 0; }
                else                   { quietMs += CHUNK_MS; loudMs = 0; }

                if (!speaking && loudMs >= startMs) {
                    speaking = true;
                    events.publishEvent(new DuckEvents.SpeechStarted());
                } else if (speaking && quietMs >= silenceMs) {
                    speaking = false;
                    events.publishEvent(new DuckEvents.SpeechEnded());
                }

                if (rec != null && rec.acceptWaveForm(buf, n)) {
                    handleResult(rec.getResult());
                }
            }
            line.stop();
        } catch (LineUnavailableException | IllegalArgumentException e) {
            log.error("No microphone available: {}", e.getMessage());
        }
    }

    private Recognizer loadRecognizer() {
        try {
            LibVosk.setLogLevel(LogLevel.WARNINGS);
            Model model = new Model(modelPath);
            Recognizer rec = new Recognizer(model, 16000f, VoicePhrases.grammarJson());
            log.info("Speech recognition ready");
            return rec;
        } catch (Exception | UnsatisfiedLinkError e) {
            log.error("Speech recognition off, couldn't load model '{}': {}", modelPath, e.getMessage());
            return null;
        }
    }

    private void handleResult(String json) {
        Matcher m = TEXT.matcher(json);
        if (!m.find()) return;
        String text = m.group(1).replace("[unk]", "").trim().replaceAll("\\s+", " ");
        if (text.isEmpty()) return;
        log.info("Heard: {}", text);
        events.publishEvent(new DuckEvents.PhraseHeard(text));
    }

    private static double rms(byte[] b, int n) {
        long sum = 0;
        for (int i = 0; i + 1 < n; i += 2) {
            int s = (short) ((b[i] & 0xFF) | (b[i + 1] << 8));
            sum += (long) s * s;
        }
        return Math.sqrt((double) sum / (n / 2)) / 32768.0;
    }

    public double getLevel()     { return level; }
    public boolean isSpeaking()  { return speaking; }
    public double getThreshold() { return threshold; }
}