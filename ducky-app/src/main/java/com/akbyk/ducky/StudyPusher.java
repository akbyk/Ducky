package com.akbyk.ducky;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Sends the study numbers to the duck's OLED: every 30 s, when the duck shows up,
 * and right after a study session starts or stops (call push()).
 * The duck keeps counting the running session on its own between updates.
 */
@Component
public class StudyPusher {

    private static final Logger log = LoggerFactory.getLogger(StudyPusher.class);

    private final DuckService duck;
    private final StudyTracker study;
    private final ScheduledExecutorService loop = Executors.newSingleThreadScheduledExecutor();

    public StudyPusher(DuckService duck, StudyTracker study) {
        this.duck = duck;
        this.study = study;
    }

    @PostConstruct
    void start() {
        loop.scheduleAtFixedRate(this::pushNow, 5, 30, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        loop.shutdownNow();
    }

    @EventListener
    public void onDuckFound(DuckEvents.DuckFound e) {
        push();
    }

    /** Send the numbers soon, without blocking the caller. */
    public void push() {
        loop.execute(this::pushNow);
    }

    private void pushNow() {
        try {
            long active = study.isActive() ? study.activeSeconds() : -1;
            duck.studyInfo(study.todaySeconds(), active);
        } catch (Exception ex) {
            log.debug("Couldn't send study info to the duck: {}", ex.getMessage());   // duck off or not found yet
        }
    }
}
