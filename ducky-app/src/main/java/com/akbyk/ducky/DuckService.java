package com.akbyk.ducky;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.Set;

@Service
public class DuckService {

    public static final Set<String> ANIMS = Set.of("idle", "stand", "talk", "walk", "fly", "lookback");

    private final RestClient client;
    private volatile String state = "idle";

    public DuckService(@Value("${duck.url}") String duckUrl) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);   // don't hang if the duck is off
        factory.setReadTimeout(2000);
        this.client = RestClient.builder().baseUrl(duckUrl).requestFactory(factory).build();
    }

    public synchronized void setState(String anim) {
        if (!ANIMS.contains(anim)) {
            throw new IllegalArgumentException("Unknown animation: " + anim);
        }
        client.get().uri("/state?anim={a}", anim).retrieve().toBodilessEntity();
        state = anim;
    }

    public String getState() {
        return state;
    }
}