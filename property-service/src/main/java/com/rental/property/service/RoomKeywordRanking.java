package com.rental.property.service;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import com.rental.property.dto.response.RoomSearchRow;

final class RoomKeywordRanking {
    record Match(UUID roomId, int score, boolean exactCode) {}
    static final Comparator<Match> ORDER = Comparator.comparing(Match::exactCode).reversed()
            .thenComparing(Comparator.comparingInt(Match::score).reversed())
            .thenComparing(match -> match.roomId().toString());

    private static final Pattern MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern SEPARATORS = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Set<String> COMMON_WORDS = Set.of(
            "phong", "tro", "co", "toi", "can", "tim", "muon", "cho", "va", "voi", "o", "gan", "thue", "mot", "la", "khong");

    private final String phrase;
    private final String[] tokens;

    RoomKeywordRanking(String query) {
        phrase = normalize(query);
        var terms = Arrays.stream(phrase.split(" ")).filter(word -> !word.isEmpty()).distinct().toList();
        var specific = terms.stream().filter(word -> !COMMON_WORDS.contains(word)).toList();
        tokens = (specific.isEmpty() ? terms : specific).toArray(String[]::new);
    }

    Match match(RoomSearchRow room) {
        if (tokens.length == 0) return null;
        String code = normalize(room.code());
        boolean exact = phrase.equals(code);
        int score = fieldScore(code, 32, 8)
                + fieldScore(normalize(room.title()), 24, 6)
                + fieldScore(normalize(room.propertyName()), 16, 4)
                + fieldScore(normalize(room.address()), 12, 3)
                + fieldScore(normalize(room.description()), 8, 2);
        return score > 0 ? new Match(room.roomId(), score, exact) : null;
    }

    private int fieldScore(String field, int phraseWeight, int tokenWeight) {
        if (field.isEmpty()) return 0;
        String bounded = " " + field + " ";
        int score = bounded.contains(" " + phrase + " ") ? phraseWeight : 0;
        for (String token : tokens) {
            if (bounded.contains(" " + token + " ")) score += tokenWeight;
        }
        return score;
    }

    static String normalize(String value) {
        if (value == null) return "";
        String decomposed = Normalizer.normalize(value.toLowerCase(Locale.ROOT), Normalizer.Form.NFKD);
        return SEPARATORS.matcher(MARKS.matcher(decomposed).replaceAll("").replace('đ', 'd'))
                .replaceAll(" ").strip();
    }
}
