package com.akbyk.ducky;

import java.util.List;
import java.util.stream.Collectors;

public final class VoicePhrases {
    private VoicePhrases() {}

    // Everything Vosk listens for. Add new phrases here.
    public static final List<String> ALL = List.of(
            "okay are you listening",
            "hey are you listening",
            "do you get it",
            "thanks duck",
            "thank you duck",
            "good night duck",
            "good morning duck",
            "what time is it",
            "flip a coin",
            "roll a dice",
            "roll the dice",
            "let's study together",
            "study together",
            "i'm done studying",
            "done studying",
            "how much did we study today",
            "focus time",
            "stop the timer",
            "calibrate the duck",
            "reset the duck",
            "what is the average temperature today",
            "average temperature today"
    );

    public static boolean isWake(String t) {
        return t.contains("okay are you listening") || t.contains("hey are you listening");
    }
    public static boolean isGetIt(String t)     { return t.contains("get it"); }
    public static boolean isThanks(String t)    { return t.contains("thanks duck") || t.contains("thank you duck"); }
    public static boolean isGoodnight(String t) { return t.contains("good night"); }
    public static boolean isGoodMorning(String t) { return t.contains("good morning"); }
    public static boolean isTime(String t)        { return t.contains("what time"); }
    public static boolean isCoin(String t)        { return t.contains("flip a coin"); }
    public static boolean isDice(String t)        { return t.contains("roll a dice") || t.contains("roll the dice"); }
    public static boolean isStudyStart(String t)  { return t.contains("study together"); }
    public static boolean isStudyStop(String t)   { return t.contains("done studying"); }
    public static boolean isStudyToday(String t)  { return t.contains("study today"); }
    public static boolean isFocus(String t)     { return t.contains("focus time"); }
    public static boolean isStopTimer(String t) { return t.contains("stop the timer"); }
    // "reset the duck" is the fallback in case Vosk's small model doesn't know the word "calibrate"
    public static boolean isCalibrate(String t) { return t.contains("calibrate") || t.contains("reset the duck"); }
    public static boolean isAverageTemp(String t) { return t.contains("average temperature"); }

    public static String grammarJson() {
        return ALL.stream()
                .map(p -> "\"" + p + "\"")
                .collect(Collectors.joining(",", "[", ",\"[unk]\"]"));
    }
}