package com.rental.property.service;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.regex.Pattern;

final class RoomAmenities {
    enum State { PRESENT, ABSENT, UNKNOWN }

    enum Feature {
        AC("may lanh|dieu hoa|may dieu hoa", "may lanh dieu hoa"),
        KITCHEN("bep(?: mini| rieng| chung)?|cho nau an|khu nau an", "bep nau an"),
        PRIVATE_WC("(?:wc|nha ve sinh|phong tam|toilet) (?:khep kin|rieng)",
                "wc nha ve sinh phong tam toilet", "(?:wc|nha ve sinh|phong tam|toilet) (?:dung )?chung"),
        BALCONY("ban cong", "ban cong"),
        WINDOW("cua so", "cua so"),
        FURNITURE("noi that", "noi that"),
        LOFT("gac(?: lung| go)?|tang lung", "gac tang lung"),
        PARKING("cho (?:de |giu |do |gui |cat )?xe(?: may)?|(?:bai|ham|san) (?:de |giu |do |gui )?xe(?: may)?|(?:giu|gui|do) xe(?: may)?", "de giu do gui cat xe"),
        POOL("ho boi|be boi", "ho boi be boi");

        final Pattern names;
        final Pattern shared;
        final String keywords;

        Feature(String names, String keywords) {
            this(names, keywords, null);
        }

        Feature(String names, String keywords, String shared) {
            this.names = words(names);
            this.shared = shared == null ? null : words(shared);
            this.keywords = keywords;
        }
    }

    record Requirements(Map<Feature, State> values, boolean conflict) {
        String keywordAliases() {
            return values.keySet().stream().sorted().map(feature -> feature.keywords)
                    .collect(java.util.stream.Collectors.joining(" "));
        }

        boolean accepts(String title, String description) {
            if (values.isEmpty()) return true;
            var evidence = new EnumMap<Feature, EnumSet<State>>(Feature.class);
            collect(title, evidence, values.keySet(), false);
            collect(description, evidence, values.keySet(), false);
            return values.entrySet().stream().allMatch(entry ->
                    resolve(evidence.get(entry.getKey())) == entry.getValue());
        }
    }

    private static final Pattern CLAUSE = Pattern.compile("[\\r\\n.!?;,:/]+|\\b(?:nhung|tuy nhien|nen phong)\\b");
    private static final Pattern ALTERNATIVE = words("hoac");
    private static final Pattern CUE = words(
            "(?<optional>khong (?:can|dung|yeu cau|bat buoc)(?: phai)?(?: co)?|uu tien(?: (?:phong )?co)?|"
                    + "thich(?: (?:phong )?co)?|neu(?: co)?|mong(?: co)?)"
                    + "|(?<uncertain>chua ro(?: co)?|co the(?: (?:lap|trang bi|bo sung|co))?|"
                    + "du kien(?: (?:lap|co))?|theo yeu cau|dang cho(?: lap)?)"
                    + "|(?<negative>khong (?:co san|co|duoc trang bi|trang bi|lap dat|lap|kem)|chua (?:co|lap)|thieu)"
                    + "|(?<near>gan|canh|doi dien|nhin ra|huong ra|cach)"
                    + "|(?<required>(?:bat buoc|yeu cau|can)(?: co)?)"
                    + "|(?<positive>co san|co|trang bi|lap dat|lap|kem)");
    private static final Pattern BARE_NO = Pattern.compile("\\bkhong\\s*$");
    private static final Pattern NON_ASSERTION_AFTER = Pattern.compile(
            "^\\s*(?:cach \\d|o gan\\b|gan khu\\b|cang tot\\b|thi tot\\b|la diem cong\\b|"
                    + "theo yeu cau\\b|neu can\\b|co the lap\\b|du kien\\b|chua ro\\b|khong bat buoc\\b)");

    private RoomAmenities() {}

    static Requirements requirements(String text) {
        var evidence = new EnumMap<Feature, EnumSet<State>>(Feature.class);
        collect(text, evidence, EnumSet.allOf(Feature.class), true);
        var values = new EnumMap<Feature, State>(Feature.class);
        boolean conflict = false;
        for (var entry : evidence.entrySet()) {
            State state = resolve(entry.getValue());
            if (state == State.UNKNOWN) conflict = true;
            else values.put(entry.getKey(), state);
        }
        return new Requirements(Map.copyOf(values), conflict);
    }

    static String withoutKnownPhrases(String text) {
        for (Feature feature : Feature.values()) {
            text = feature.names.matcher(text).replaceAll(" ");
            if (feature.shared != null) text = feature.shared.matcher(text).replaceAll(" ");
        }
        return CUE.matcher(text).replaceAll(" ").strip();
    }

    private static State resolve(EnumSet<State> evidence) {
        return evidence == null || evidence.size() != 1 ? State.UNKNOWN : evidence.iterator().next();
    }

    private static void collect(String text, Map<Feature, EnumSet<State>> evidence,
                                Iterable<Feature> features, boolean query) {
        if (text == null || text.isBlank()) return;
        for (String raw : CLAUSE.split(RoomQueryParser.fold(text.replaceAll("[\\r\\n]+", "; ")))) {
            String clause = RoomKeywordRanking.normalize(raw);
            if (clause.isEmpty() || ALTERNATIVE.matcher(clause).find()) continue;
            for (Feature feature : features) {
                collect(clause, feature.names, feature, evidence, false, query);
                if (feature.shared != null) collect(clause, feature.shared, feature, evidence, true, query);
            }
        }
    }

    private static void collect(String clause, Pattern names, Feature feature,
                                Map<Feature, EnumSet<State>> evidence, boolean shared, boolean query) {
        var mention = names.matcher(clause);
        while (mention.find()) {
            State state = context(clause, mention.start(), mention.end(), query);
            if (shared && state != State.UNKNOWN) state = state == State.PRESENT ? State.ABSENT : State.UNKNOWN;
            if (state != State.UNKNOWN) {
                evidence.computeIfAbsent(feature, ignored -> EnumSet.noneOf(State.class)).add(state);
            }
        }
    }

    private static State context(String clause, int start, int end, boolean query) {
        String prefix = clause.substring(Math.max(0, start - 96), start);
        String suffix = clause.substring(end, Math.min(clause.length(), end + 60));
        if (NON_ASSERTION_AFTER.matcher(suffix).find()) return State.UNKNOWN;
        if (BARE_NO.matcher(prefix).find()) return State.ABSENT;
        var cue = CUE.matcher(prefix);
        State state = State.PRESENT;
        boolean optional = false;
        while (cue.find()) {
            if (cue.group("optional") != null) optional = true;
            if (cue.group("required") != null) optional = false;
            if (cue.group("negative") != null) state = State.ABSENT;
            else if (cue.group("positive") != null || cue.group("required") != null) state = State.PRESENT;
            else state = State.UNKNOWN;
        }
        if (optional) return State.UNKNOWN;
        // A suggestion about a room is not inventory evidence either.
        if (!query && prefix.endsWith("nen ")) return State.UNKNOWN;
        return state;
    }

    private static Pattern words(String alternatives) {
        return Pattern.compile("\\b(?:" + alternatives + ")\\b");
    }
}
