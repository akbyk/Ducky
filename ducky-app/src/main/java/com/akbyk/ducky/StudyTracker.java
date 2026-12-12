package com.akbyk.ducky;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Keeps track of study sessions.
 * Finished sessions go into study-log.csv (start,end,seconds), and a running one
 * is kept in study-active.txt so it survives an app restart.
 */
@Service
public class StudyTracker {

    private static final Logger log = LoggerFactory.getLogger(StudyTracker.class);
    private static final ZoneId ZONE = ZoneId.systemDefault();

    public record Day(LocalDate date, long minutes) {}

    private final Path logFile;
    private final Path activeFile;
    private final Map<LocalDate, Long> secondsByDay = new TreeMap<>();
    private Instant activeSince;     // null = not studying

    public StudyTracker(@Value("${study.dir:.}") String dir) {
        this.logFile = Path.of(dir, "study-log.csv");
        this.activeFile = Path.of(dir, "study-active.txt");
        load();
    }

    private void load() {
        try {
            if (Files.exists(logFile)) {
                for (String line : Files.readAllLines(logFile)) {
                    String[] p = line.split(",");
                    if (p.length < 3) continue;
                    try {                                   // one broken line no longer loses the whole history
                        addSplit(Instant.parse(p[0].trim()), Instant.parse(p[1].trim()));
                    } catch (Exception e) {
                        log.warn("Skipping bad study log line: {}", line);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Couldn't read study log: {}", e.getMessage());
        }
        try {
            if (Files.exists(activeFile)) {
                activeSince = Instant.parse(Files.readString(activeFile).trim());
                log.info("Continuing study session from {}", activeSince);
            }
        } catch (Exception e) {
            log.warn("Couldn't read the running study session: {}", e.getMessage());
        }
    }

    // a session that runs past midnight counts on both days, not all on the day it started
    private void addSplit(Instant start, Instant end) {
        Instant cur = start;
        while (cur.isBefore(end)) {
            LocalDate day = cur.atZone(ZONE).toLocalDate();
            Instant midnight = day.plusDays(1).atStartOfDay(ZONE).toInstant();
            Instant stop = end.isBefore(midnight) ? end : midnight;
            secondsByDay.merge(day, Duration.between(cur, stop).getSeconds(), Long::sum);
            cur = stop;
        }
    }

    /** @return false if a session is already running */
    public synchronized boolean start() {
        if (activeSince != null) return false;
        activeSince = Instant.now();
        try {
            Files.writeString(activeFile, activeSince.toString());
        } catch (IOException e) {
            log.warn("Couldn't save study session: {}", e.getMessage());
        }
        return true;
    }

    /** @return the session length in seconds, or -1 if nothing was running */
    public synchronized long stop() {
        if (activeSince == null) return -1;
        Instant end = Instant.now();
        long seconds = Duration.between(activeSince, end).getSeconds();
        try {
            Files.writeString(logFile, activeSince + "," + end + "," + seconds + System.lineSeparator(),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            Files.deleteIfExists(activeFile);
        } catch (IOException e) {
            log.warn("Couldn't save study session: {}", e.getMessage());
        }
        addSplit(activeSince, end);
        activeSince = null;
        return seconds;
    }

    public synchronized boolean isActive() {
        return activeSince != null;
    }

    public synchronized long activeSeconds() {
        return activeSince == null ? 0 : Duration.between(activeSince, Instant.now()).getSeconds();
    }

    public synchronized long todaySeconds() {
        LocalDate today = LocalDate.now(ZONE);
        long total = secondsByDay.getOrDefault(today, 0L);
        if (activeSince != null) {                  // only the part of the running session that's after midnight
            Instant todayStart = today.atStartOfDay(ZONE).toInstant();
            Instant from = activeSince.isAfter(todayStart) ? activeSince : todayStart;
            total += Math.max(0, Duration.between(from, Instant.now()).getSeconds());
        }
        return total;
    }

    /** The last n days, oldest first, including the running session. */
    public synchronized List<Day> lastDays(int n) {
        LocalDate today = LocalDate.now(ZONE);
        List<Day> days = new ArrayList<>();
        for (int i = n - 1; i >= 0; i--) {
            LocalDate d = today.minusDays(i);
            long sec = d.equals(today) ? todaySeconds() : secondsByDay.getOrDefault(d, 0L);
            days.add(new Day(d, sec / 60));
        }
        return days;
    }

    /** "47 min" or "1h 20m" */
    public static String format(long seconds) {
        long min = seconds / 60;
        if (min < 60) return min + " min";
        return (min / 60) + "h " + (min % 60) + "m";
    }
}