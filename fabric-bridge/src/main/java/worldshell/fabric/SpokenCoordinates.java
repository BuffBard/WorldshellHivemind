package worldshell.fabric;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

record SpokenCoordinates(int x, int y, int z) {
    private static final List<String> SMALL = List.of(
            "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
            "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen");
    private static final List<String> TENS = List.of(
            "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety");
    private static final Pattern AXES = Pattern.compile("(?:x|ex) (.+) (?:y|why) (.+) (?:z|zee|zed) (.+)");

    static SpokenCoordinates parse(String transcript) {
        String text = transcript.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        if (!text.startsWith("coordinates ")) {
            return null;
        }
        String values = text.substring("coordinates ".length());
        var axes = AXES.matcher(values);
        if (axes.matches()) {
            return coordinates(axes.group(1), axes.group(2), axes.group(3));
        }
        String[] separated = values.split(" (?:next|comma) ", -1);
        if (separated.length != 1) {
            return separated.length == 3 ? coordinates(separated[0], separated[1], separated[2]) : null;
        }

        List<String> words = List.of(values.split(" "));
        if (words.size() > 30) {
            return null;
        }
        SpokenCoordinates result = null;
        for (int i = 1; i < words.size() - 1; i++) {
            for (int j = i + 1; j < words.size(); j++) {
                var candidate = coordinates(String.join(" ", words.subList(0, i)),
                        String.join(" ", words.subList(i, j)), String.join(" ", words.subList(j, words.size())));
                if (candidate != null) {
                    if (result != null && !result.equals(candidate)) {
                        return null;
                    }
                    result = candidate;
                }
            }
        }
        return result;
    }

    private static SpokenCoordinates coordinates(String x, String y, String z) {
        Integer first = number(x), second = number(y), third = number(z);
        return first == null || second == null || third == null ? null : new SpokenCoordinates(first, second, third);
    }

    private static Integer number(String text) {
        if (text.matches("-?\\d{1,9}")) {
            return Integer.parseInt(text);
        }
        boolean negative = text.startsWith("negative ") || text.startsWith("minus ");
        String unsigned = negative ? text.substring(text.indexOf(' ') + 1) : text;
        int total = 0;
        int start = 0;
        int lastScale = 1_000_000_000;
        String[] words = unsigned.split(" ");
        for (int i = 0; i < words.length; i++) {
            int scale = switch (words[i]) {
                case "million" -> 1_000_000;
                case "thousand" -> 1_000;
                default -> 0;
            };
            if (scale == 0) {
                continue;
            }
            int group = smallNumber(words, start, i);
            if (group <= 0 || scale >= lastScale) {
                return null;
            }
            total += group * scale;
            lastScale = scale;
            start = i + 1;
        }
        if (total > 0 && start < words.length && words[start].equals("and")) {
            start++;
            if (start == words.length) {
                return null;
            }
        }
        if (start < words.length || total == 0) {
            int group = smallNumber(words, start, words.length);
            if (group < 0 || (group == 0 && total != 0)) {
                return null;
            }
            total += group;
        }
        return negative ? -total : total;
    }

    private static int smallNumber(String[] words, int start, int end) {
        if (start == end) {
            return -1;
        }
        int hundreds = 0;
        if (start + 1 < end && words[start + 1].equals("hundred")) {
            int unit = SMALL.indexOf(words[start]);
            if (unit <= 0 || unit > 9) {
                return -1;
            }
            hundreds = unit * 100;
            start += 2;
            if (start == end) {
                return hundreds;
            }
            if (words[start].equals("and") && ++start == end) {
                return -1;
            }
        }
        int simple = SMALL.indexOf(words[start]);
        if (end - start == 1 && simple >= 0) {
            return hundreds > 0 && simple == 0 ? -1 : hundreds + simple;
        }
        int tens = TENS.indexOf(words[start]);
        if (tens < 0 || end - start > 2) {
            return -1;
        }
        int value = (tens + 2) * 10;
        if (end - start == 2) {
            int unit = SMALL.indexOf(words[start + 1]);
            if (unit <= 0 || unit > 9) {
                return -1;
            }
            value += unit;
        }
        return hundreds + value;
    }
}
