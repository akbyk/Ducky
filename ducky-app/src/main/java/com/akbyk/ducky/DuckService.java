package com.akbyk.ducky;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.Set;

@Service
public class DuckService {

    public static final Set<String> ANIMS =
            Set.of("idle", "stand", "talk", "walk", "fly", "lookback", "listen", "nod");

    private final RestClient client;
    private volatile String duckUrl;            // found automatically by DuckFinder
    private volatile String state = "idle";

    public DuckService(@Value("${duck.url:}") String fixedUrl) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);   // don't hang if the duck is off
        factory.setReadTimeout(2000);
        this.client = RestClient.builder().requestFactory(factory).build();
        this.duckUrl = fixedUrl.isBlank() ? null : fixedUrl;
    }

    /** @return true if this is a new address */
    public boolean setDuckUrl(String url) {
        boolean changed = !url.equals(duckUrl);
        duckUrl = url;
        return changed;
    }

    public String getDuckUrl() {
        return duckUrl;
    }

    private String base() {
        String url = duckUrl;
        if (url == null) throw new IllegalStateException("Duck not found yet");
        return url;
    }

    public synchronized void setState(String anim) {
        if (!ANIMS.contains(anim)) {
            throw new IllegalArgumentException("Unknown animation: " + anim);
        }
        client.get().uri(base() + "/state?anim={a}", anim).retrieve().toBodilessEntity();
        state = anim;
    }

    public void say(String text, String beep, int ms) {
        client.get().uri(base() + "/say?text={t}&beep={b}&ms={m}", text, beep, ms)
                .retrieve().toBodilessEntity();
    }

    // starts the focus countdown on the OLED, 0 stops it
    public void timer(int seconds) {
        client.get().uri(base() + "/timer?sec={s}", seconds).retrieve().toBodilessEntity();
    }

    // "night" or "day" background
    public void scene(String name) {
        client.get().uri(base() + "/scene?name={n}", name).retrieve().toBodilessEntity();
    }

    // "treat the way you're sitting now as at rest" (fixes a duck stuck in the flying animation)
    public void calibrate() {
        client.get().uri(base() + "/calibrate").retrieve().toBodilessEntity();
    }

    // study numbers for the OLED's study screen; activeSeconds < 0 = no session running
    public void studyInfo(long todaySeconds, long activeSeconds) {
        client.get().uri(base() + "/studyinfo?today={t}&active={a}", todaySeconds, activeSeconds)
                .retrieve().toBodilessEntity();
    }

    public String getState() {
        return state;
    }
}