package com.akbyk.ducky;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Checks Todoist every few seconds for tasks you just checked off,
 * so the duck can cheer. Needs todoist.token, best kept in local.properties (gitignored).
 */
@Component
public class TodoistWatcher {

    private static final Logger log = LoggerFactory.getLogger(TodoistWatcher.class);
    private static final ParameterizedTypeReference<Map<String, Object>> JSON = new ParameterizedTypeReference<>() {};

    private record Done(String key, String content) {}

    private final String token;
    private final int pollSeconds;
    private final ApplicationEventPublisher events;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private RestClient client;

    private final Set<String> seen = new LinkedHashSet<>();
    private Instant lastCheck;
    private boolean primed;              // first check only learns what's already done
    private boolean useActivityLog = true;

    public TodoistWatcher(@Value("${todoist.token:}") String token,
                          @Value("${todoist.poll-seconds:30}") int pollSeconds,
                          ApplicationEventPublisher events) {
        this.token = token.trim();
        this.pollSeconds = pollSeconds;
        this.events = events;
    }

    @PostConstruct
    void start() {
        if (token.isEmpty()) {
            log.info("Todoist cheering is off (no todoist.token set)");
            return;
        }
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(10000);
        client = RestClient.builder()
                .baseUrl("https://api.todoist.com/api/v1")
                .defaultHeader("Authorization", "Bearer " + token)
                .requestFactory(factory)
                .build();
        timer.scheduleWithFixedDelay(this::safePoll, 2, pollSeconds, TimeUnit.SECONDS);
        log.info("Watching Todoist every {} s", pollSeconds);
    }

    @PreDestroy
    void stop() {
        timer.shutdownNow();
    }

    private void safePoll() {
        try {
            poll();
        } catch (HttpClientErrorException.Unauthorized e) {
            log.warn("Todoist says the token is wrong, check todoist.token");
        } catch (Exception e) {
            log.warn("Todoist check failed: {}", e.getMessage());
        }
    }

    private void poll() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        // overlap the window a little so nothing slips between two checks
        Instant from = lastCheck == null ? now.minus(1, ChronoUnit.HOURS) : lastCheck.minus(2, ChronoUnit.MINUTES);

        List<Done> found;
        if (useActivityLog) {
            try {
                found = fromActivityLog(from);
            } catch (HttpClientErrorException.Forbidden | HttpClientErrorException.NotFound
                     | HttpClientErrorException.BadRequest e) {
                log.info("Activity log not available ({}), using completed tasks instead", e.getStatusCode());
                useActivityLog = false;
                found = fromCompletedTasks(from, now);
            }
        } else {
            found = fromCompletedTasks(from, now);
        }

        List<Done> fresh = new ArrayList<>();
        for (Done d : found) {
            if (seen.add(d.key())) fresh.add(d);
        }
        while (seen.size() > 500) seen.remove(seen.iterator().next());   // keep memory small
        lastCheck = now;

        if (!primed) {             // don't cheer for things finished before the app started
            primed = true;
            return;
        }
        if (!fresh.isEmpty()) {
            log.info("Todoist: {} task(s) done, first: {}", fresh.size(), fresh.get(0).content());
            events.publishEvent(new DuckEvents.TaskCompleted(fresh.get(0).content(), fresh.size()));
        }
    }

    // every check-off, including each occurrence of a recurring task
    @SuppressWarnings("unchecked")
    private List<Done> fromActivityLog(Instant from) {
        Map<String, Object> body = client.get()
                .uri("/activities?object_event_types={t}&date_from={f}&limit=50", "item:completed", from.toString())
                .retrieve().body(JSON);
        List<Done> out = new ArrayList<>();
        if (body == null || !(body.get("results") instanceof List<?> results)) return out;
        for (Object o : results) {
            Map<String, Object> ev = (Map<String, Object>) o;
            String content = "";
            if (ev.get("extra_data") instanceof Map<?, ?> extra && extra.get("content") != null) {
                content = extra.get("content").toString();
            }
            out.add(new Done("a" + ev.get("id"), content));
        }
        return out;
    }

    // fallback: tasks completed in the window
    @SuppressWarnings("unchecked")
    private List<Done> fromCompletedTasks(Instant from, Instant until) {
        Map<String, Object> body = client.get()
                .uri("/tasks/completed/by_completion_date?since={s}&until={u}&limit=50",
                        from.toString(), until.plus(1, ChronoUnit.MINUTES).toString())
                .retrieve().body(JSON);
        List<Done> out = new ArrayList<>();
        if (body == null || !(body.get("items") instanceof List<?> items)) return out;
        for (Object o : items) {
            Map<String, Object> t = (Map<String, Object>) o;
            out.add(new Done("t" + t.get("id") + "@" + t.get("completed_at"), String.valueOf(t.get("content"))));
        }
        return out;
    }
}