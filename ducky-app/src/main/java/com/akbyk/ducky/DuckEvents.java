package com.akbyk.ducky;

public final class DuckEvents {
    private DuckEvents() {}

    public record SpeechStarted() {}
    public record SpeechEnded() {}
    public record PhraseHeard(String text) {}
    public record Motion(String what) {}        // from the ESP32: pickup, putdown, facedown
    public record DuckFound(String url) {}      // the duck showed up (new network or restarted)
    public record TaskCompleted(String content, int count) {}   // checked off in Todoist
    public record GitActivity(boolean push, String repo, String message) {}   // from the git hooks: a commit or a push
}