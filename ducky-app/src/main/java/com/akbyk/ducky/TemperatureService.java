package com.akbyk.ducky;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Reads the duck's temperature feed back from Adafruit IO and works out today's numbers.
 * The ESP32 publishes one reading every 2 minutes, so a day is about 720 points,
 * which fits in one request (Adafruit IO returns at most 1000 per call).
 */
@Service
public class TemperatureService {

    private static final ZoneId ZONE = ZoneId.systemDefault();

    /** All values in °C. latest is the newest reading of today. */
    public record Stats(double average, double min, double max, double latest, int count) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Point(String value) {}      // Adafruit IO sends the value as a string

    private final RestClient client;
    private final String user;
    private final String key;
    private final String feed;

    public TemperatureService(@Value("${adafruit.user:}") String user,
                              @Value("${adafruit.key:}") String key,
                              @Value("${adafruit.feed:temperature}") String feed) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(5000);
        this.client = RestClient.builder().requestFactory(factory).build();
        this.user = user;
        this.key = key;
        this.feed = feed;
    }

    public boolean configured() {
        return !user.isBlank() && !key.isBlank();
    }

    /**
     * Today's readings (since local midnight).
     * @return empty if nothing was published yet today
     * @throws RuntimeException if Adafruit IO can't be reached or the key is wrong
     */
    public Optional<Stats> today() {
        if (!configured()) throw new IllegalStateException("adafruit.user / adafruit.key are not set");

        String since = LocalDate.now(ZONE).atStartOfDay(ZONE).toInstant().toString();   // e.g. 2026-12-11T21:00:00Z
        List<Point> points = client.get()
                .uri("https://io.adafruit.com/api/v2/{u}/feeds/{f}/data?start_time={s}&limit=1000", user, feed, since)
                .header("X-AIO-Key", key)
                .retrieve()
                .body(new ParameterizedTypeReference<List<Point>>() {});

        // newest first, so the first usable value is the latest reading
        List<Double> values = new ArrayList<>();
        if (points != null) {
            for (Point p : points) {
                try {
                    values.add(Double.parseDouble(p.value().trim()));
                } catch (Exception ignored) {
                    // not a number: skip it
                }
            }
        }
        if (values.isEmpty()) return Optional.empty();

        double sum = 0, min = Double.MAX_VALUE, max = -Double.MAX_VALUE;
        for (double v : values) {
            sum += v;
            min = Math.min(min, v);
            max = Math.max(max, v);
        }
        return Optional.of(new Stats(sum / values.size(), min, max, values.get(0), values.size()));
    }
}
