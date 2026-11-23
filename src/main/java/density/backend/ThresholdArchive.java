package density.backend;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Retains the original CSV thresholds and precise member thresholds captured in Runner. */
final class ThresholdArchive {
    private static final List<String> SCALES = Arrays.asList("raw", "cumulative", "logistic", "cloglog");
    private static final Pattern THRESHOLD_COLUMN = Pattern.compile("(.+) (raw|cumulative|logistic|cloglog) threshold", Pattern.CASE_INSENSITIVE);
    private static final Pattern RULE_SEPARATOR = Pattern.compile("[^a-z0-9]+");
    private static final Pattern RULE_EDGES = Pattern.compile("^_|_$");

    private ThresholdArchive() {}

    static List<Object> capture(Path results, String resultsHash, String species,
                                Map<String,String> members, Map<String,Object> observations) throws IOException {
        Map<String,Map<String,Object>> entries = new TreeMap<String,Map<String,Object>>();
        for (Map.Entry<String,String> member : members.entrySet()) {
            Object observation = observations.get(member.getKey());
            if (observation == null) continue;
            List<?> rules = (List<?>) Json.object(observation).get("rules");
            for (Object ruleObject : rules) {
                Map<String,Object> rule = Json.object(ruleObject);
                for (String scale : SCALES) {
                    if (!rule.containsKey(scale)) continue;
                    String label = (String) rule.get("label");
                    String decimal = (String) rule.get(scale);
                    Map<String,Object> threshold = entry(entries, label, scale, member.getValue());
                    threshold.put("native", JobStore.map("origin", "Runner.writeThresholds", "model", member.getKey(),
                        "decimal", decimal, "value", number(decimal)));
                }
            }
        }

        if (resultsHash != null) {
            ResultsRow average = null;
            ResultsRow fallback = null;
            try (BufferedReader reader = Files.newBufferedReader(results, StandardCharsets.UTF_8)) {
                List<String> header = null;
                String line;
                int row = 0;
                while ((line = reader.readLine()) != null) {
                    row++;
                    if (row == 1 && line.startsWith("\uFEFF")) line = line.substring(1);
                    if (line.trim().isEmpty()) continue;
                    List<String> fields = csvFields(line);
                    if (fields.contains("Species") && (header == null || fields.contains("Training AUC"))) {
                        header = fields;
                        continue;
                    }
                    if (header == null || fields.size() != header.size()) continue;
                    String name = fields.get(header.indexOf("Species"));
                    if (name.equals(species + " (average)")) {
                        if (average == null) average = new ResultsRow(header, fields, row);
                    } else if (members.containsKey(name)) {
                        ResultsRow result = new ResultsRow(header, fields, row);
                        if (fallback == null) fallback = result;
                        result.capture(entries, members.get(name), resultsHash);
                    }
                }
            }
            ResultsRow speciesThresholds = average == null && members.size() == 1 ? fallback : average;
            if (speciesThresholds != null) speciesThresholds.capture(entries, null, resultsHash);
        }

        for (Map<String,Object> threshold : entries.values()) {
            Object source = effectiveSource(threshold);
            threshold.put("value", source == null ? null : Json.object(source).get("value"));
        }
        return new ArrayList<Object>(entries.values());
    }

    static Double find(List<?> entries, String rule, String scope, String scale, String member, String requiredAverageRow) {
        String wanted = normalizedRule(rule);
        String wantedScale = scale.toLowerCase(Locale.ROOT);
        for (Object value : entries) {
            Map<String,Object> record = Json.object(value);
            if (!scope.equals(record.get("scope")) || !wantedScale.equals(record.get("scale"))
                    || !Objects.equals(member, record.get("memberId"))) continue;
            Object stored = record.get("rule");
            if (!(stored instanceof String) || (!wanted.equals(stored) && !wanted.equals(normalizedRule((String) stored)))) continue;
            Object source = effectiveSource(record);
            if (source == null) return null;
            Map<String,Object> provenance = Json.object(source);
            if (requiredAverageRow != null && !isAverageRow(entries, provenance, requiredAverageRow)) return null;
            Object number = provenance.get("value");
            if (!(number instanceof Number)) return null;
            double parsed = ((Number) number).doubleValue();
            return Double.isFinite(parsed) && parsed >= 0 ? parsed : null;
        }
        return null;
    }

    private static Object effectiveSource(Map<String,Object> record) {
        Object source = record.get("csv");
        // Original MaxEnt stores raw member thresholds in its training observations.
        if (source == null && "member".equals(record.get("scope")) && "raw".equals(record.get("scale")))
            source = record.get("native");
        return source;
    }

    private static boolean isAverageRow(List<?> entries, Map<String,Object> csv, String expectedName) {
        if (csv.containsKey("species")) return expectedName.equals(csv.get("species"));
        // Earlier v2 archives omitted the row's species name and could copy a fold into the average entry.
        Object row = csv.get("row");
        if (row == null) return false;
        for (Object item : entries) {
            Map<String,Object> entry = Json.object(item);
            if (!"member".equals(entry.get("scope")) || entry.get("csv") == null) continue;
            Map<String,Object> member = Json.object(entry.get("csv"));
            if (row.equals(member.get("row")) && Objects.equals(csv.get("sha256"), member.get("sha256"))) return false;
        }
        return true;
    }

    private static Map<String,Object> entry(Map<String,Map<String,Object>> entries, String label, String scale, String member) {
        String rule = normalizedRule(label);
        String scope = member == null ? "species-average" : "member";
        String key = scope + "/" + (member == null ? "" : member) + "/" + rule + "/" + scale;
        return entries.computeIfAbsent(key, ignored -> JobStore.map("rule", rule, "label", label, "scope", scope,
            "memberId", member, "scale", scale));
    }

    static String normalizedRule(String label) {
        String normalized = RULE_EDGES.matcher(RULE_SEPARATOR.matcher(label.toLowerCase(Locale.ROOT)).replaceAll("_")).replaceAll("");
        switch (normalized) {
        case "p10":
        case "10pct":
        case "training_presence_p10":
            return "10_percentile_training_presence";
        case "maxss":
        case "max_sens_spec":
            return "maximum_training_sensitivity_plus_specificity";
        case "mtp":
        case "min_presence":
            return "minimum_training_presence";
        case "eqss":
        case "equal_sens_spec":
            return "equal_training_sensitivity_and_specificity";
        default:
            return normalized;
        }
    }

    private static Double number(String value) {
        try {
            double parsed = Double.parseDouble(value);
            return Double.isFinite(parsed) && parsed >= 0 ? parsed : null;
        } catch (NumberFormatException unavailable) {
            return null;
        }
    }

    // MaxEnt emits one logical record per line, with quoted headings containing commas.
    private static List<String> csvFields(String line) {
        List<String> fields = new ArrayList<String>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char character = line.charAt(i);
            if (character == '"') {
                if (quoted && i+1 < line.length() && line.charAt(i+1) == '"') {
                    field.append('"');
                    i++;
                } else quoted = !quoted;
            } else if (character == ',' && !quoted) {
                fields.add(field.toString());
                field.setLength(0);
            } else field.append(character);
        }
        if (quoted) return Collections.emptyList();
        fields.add(field.toString());
        return fields;
    }

    private static final class ResultsRow {
        private final List<String> header;
        private final List<String> values;
        private final int row;
        private final String species;

        private ResultsRow(List<String> header, List<String> values, int row) {
            this.header = header;
            this.values = values;
            this.row = row;
            species = values.get(header.indexOf("Species"));
        }

        private void capture(Map<String,Map<String,Object>> entries, String member, String hash) {
            for (int column = 0; column < header.size(); column++) {
                String name = header.get(column);
                Matcher matcher = THRESHOLD_COLUMN.matcher(name);
                if (!matcher.matches()) continue;
                String decimal = values.get(column);
                Map<String,Object> threshold = entry(entries, matcher.group(1), matcher.group(2).toLowerCase(Locale.ROOT), member);
                if (!threshold.containsKey("csv")) {
                    threshold.put("csv", JobStore.map("file", "diagnostics/maxentResults.csv", "sha256", hash,
                        "row", row, "species", species, "column", name, "decimal", decimal, "value", number(decimal)));
                }
            }
        }
    }
}
