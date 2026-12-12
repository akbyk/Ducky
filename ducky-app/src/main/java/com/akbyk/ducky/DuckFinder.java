package com.akbyk.ducky;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.nio.charset.StandardCharsets;

/**
 * Listens for the duck's "ducky <uptime>" broadcasts, so it works on any network
 * without typing IP addresses anywhere.
 */
@Component
public class DuckFinder {

    private static final Logger log = LoggerFactory.getLogger(DuckFinder.class);

    private final DuckService duck;
    private final ApplicationEventPublisher events;
    private final int port;

    private DatagramSocket socket;
    private long lastUptime = -1;

    public DuckFinder(DuckService duck, ApplicationEventPublisher events,
                      @Value("${duck.discovery-port:4210}") int port) {
        this.duck = duck;
        this.events = events;
        this.port = port;
    }

    @PostConstruct
    void start() {
        Thread t = new Thread(this::run, "duck-finder");
        t.setDaemon(true);
        t.start();
    }

    @PreDestroy
    void stop() {
        if (socket != null) socket.close();
    }

    private void run() {
        try (DatagramSocket s = new DatagramSocket(port)) {
            socket = s;
            log.info("Looking for the duck on UDP port {}", port);
            byte[] buf = new byte[64];
            while (!s.isClosed()) {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                s.receive(packet);
                String msg = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.US_ASCII).trim();
                if (!msg.startsWith("ducky")) continue;

                long uptime = parseUptime(msg);
                String url = "http://" + packet.getAddress().getHostAddress();
                boolean moved = duck.setDuckUrl(url);
                boolean rebooted = uptime >= 0 && uptime < lastUptime;
                lastUptime = uptime;

                if (moved || rebooted) {
                    log.info("Found the duck at {}{}", url, rebooted ? " (it restarted)" : "");
                    events.publishEvent(new DuckEvents.DuckFound(url));
                }
            }
        } catch (Exception e) {
            if (socket == null || !socket.isClosed()) {
                log.error("Duck finder stopped: {}", e.getMessage());
            }
        }
    }

    private static long parseUptime(String msg) {
        try {
            return Long.parseLong(msg.substring("ducky".length()).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}