package com.logichh.capturezones;

import java.util.regex.Pattern;

final class BattleRules {
    private static final Pattern DURATION = Pattern.compile("(?i)([0-9]+)([hms])");

    static int seconds(String text) {
        var matcher = DURATION.matcher(text.trim());
        long seconds = 0;
        int end = 0;
        while (matcher.find()) {
            if (matcher.start() != end) throw new IllegalArgumentException("Invalid duration " + text);
            int factor = switch (Character.toLowerCase(matcher.group(2).charAt(0))) {
                case 'h' -> 3600;
                case 'm' -> 60;
                default -> 1;
            };
            seconds += (long) Integer.parseInt(matcher.group(1)) * factor;
            if (seconds > Integer.MAX_VALUE) throw new IllegalArgumentException("Duration too large");
            end = matcher.end();
        }
        if (end == 0 || end != text.trim().length()) throw new IllegalArgumentException("Invalid duration " + text);
        return (int) seconds;
    }

    static int contested(String policy, int progress, int decay, boolean present) {
        return switch (policy) {
            case "RESET" -> 0;
            case "DECAY" -> Math.max(0, progress - Math.max(1, decay));
            case "CONTINUE" -> present ? progress + 1 : progress;
            default -> progress;
        };
    }

    static long share(long cents, int players, int index) {
        return cents / players + (index < cents % players ? 1 : 0);
    }
}
