package com.akbyk.ducky;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientException;

import java.net.InetAddress;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api")
public class DuckController {

    private static final Set<String> MOTIONS = Set.of("pickup", "putdown", "facedown");

    private final DuckService duck;
    private final MicListener mic;
    private final ApplicationEventPublisher events;
    private final StudyTracker study;
    private final StudyPusher studyPusher;
    private final TemperatureService temperature;

    public DuckController(DuckService duck, MicListener mic, ApplicationEventPublisher events,
                          StudyTracker study, StudyPusher studyPusher, TemperatureService temperature) {
        this.duck = duck;
        this.mic = mic;
        this.events = events;
        this.study = study;
        this.studyPusher = studyPusher;
        this.temperature = temperature;
    }

    // called by the git hooks in git-hooks/ after every commit (kind=commit) and before every push (kind=push).
    // Only this computer may call it, so nobody else on the WiFi can make the duck cheer.
    @PostMapping("/git")
    public ResponseEntity<Void> git(@RequestParam(defaultValue = "commit") String kind,
                                    @RequestParam(defaultValue = "") String repo,
                                    @RequestParam(defaultValue = "") String message,
                                    HttpServletRequest request) {
        if (!isLocal(request)) return ResponseEntity.status(403).build();
        events.publishEvent(new DuckEvents.GitActivity("push".equals(kind), repo, message));
        return ResponseEntity.ok().build();
    }

    private static boolean isLocal(HttpServletRequest request) {
        try {
            return InetAddress.getByName(request.getRemoteAddr()).isLoopbackAddress();
        } catch (Exception e) {
            return false;
        }
    }

    // same as saying "calibrate the duck": the duck treats how it's sitting now as at rest
    @PostMapping("/calibrate")
    public ResponseEntity<Map<String, String>> calibrate() {
        try {
            duck.calibrate();
            return ResponseEntity.ok(Map.of("status", "calibrating"));
        } catch (IllegalStateException | RestClientException e) {
            return ResponseEntity.status(503).body(Map.of("error", "Duck not reachable"));
        }
    }

    // today's temperature numbers, worked out from the Adafruit IO feed
    @GetMapping("/temperature")
    public ResponseEntity<Map<String, Object>> temperature() {
        if (!temperature.configured()) {
            return ResponseEntity.status(503).body(Map.of("error", "adafruit.user / adafruit.key not set"));
        }
        try {
            return temperature.today()
                    .map(s -> ResponseEntity.ok(Map.<String, Object>of(
                            "average", round1(s.average()),
                            "min", round1(s.min()),
                            "max", round1(s.max()),
                            "latest", round1(s.latest()),
                            "count", s.count())))
                    .orElseGet(() -> ResponseEntity.ok(Map.<String, Object>of("count", 0)));
        } catch (RuntimeException e) {
            return ResponseEntity.status(502).body(Map.of("error", "Adafruit IO not reachable"));
        }
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    @GetMapping("/state")
    public Map<String, String> getState() {
        return Map.of("state", duck.getState());
    }

    @PostMapping("/state/{anim}")
    public ResponseEntity<Map<String, String>> setState(@PathVariable String anim) {
        try {
            duck.setState(anim);
            return ResponseEntity.ok(Map.of("state", anim));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(503).body(Map.of("error", "Duck not found yet"));
        } catch (RestClientException e) {
            return ResponseEntity.status(503).body(Map.of("error", "Duck not reachable"));
        }
    }

    @GetMapping("/mic")
    public Map<String, Object> mic() {
        return Map.of(
                "level", mic.getLevel(),
                "speaking", mic.isSpeaking(),
                "threshold", mic.getThreshold()
        );
    }

    // the ESP32 calls this when it's picked up, put down or laid face down
    @PostMapping("/event/{what}")
    public ResponseEntity<Void> event(@PathVariable String what) {
        if (!MOTIONS.contains(what)) {
            return ResponseEntity.badRequest().build();
        }
        events.publishEvent(new DuckEvents.Motion(what));
        return ResponseEntity.ok().build();
    }

    // ---------- study widget ----------

    @GetMapping("/study")
    public Map<String, Object> study() {
        List<Map<String, Object>> days = study.lastDays(7).stream()
                .map(d -> Map.<String, Object>of("date", d.date().toString(), "minutes", d.minutes()))
                .toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("active", study.isActive());
        out.put("activeMinutes", study.activeSeconds() / 60);
        out.put("todayMinutes", study.todaySeconds() / 60);
        out.put("days", days);
        return out;
    }

    @PostMapping("/study/start")
    public Map<String, Object> startStudy() {
        study.start();
        studyPusher.push();
        return study();
    }

    @PostMapping("/study/stop")
    public Map<String, Object> stopStudy() {
        study.stop();
        studyPusher.push();
        return study();
    }
}