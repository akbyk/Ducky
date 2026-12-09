package com.akbyk.ducky;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientException;

import java.util.Map;

@RestController
@RequestMapping("/api")
public class DuckController {

    private final DuckService duck;

    public DuckController(DuckService duck) {
        this.duck = duck;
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
        } catch (RestClientException e) {
            return ResponseEntity.status(503).body(Map.of("error", "Duck not reachable"));
        }
    }
}