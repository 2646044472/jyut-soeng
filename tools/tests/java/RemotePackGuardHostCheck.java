package dev.local.yuecal.data;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class RemotePackGuardHostCheck {
    record Asset(String id, String canonicalBody) {}

    private record Pack(String version, String generatedAt, List<Asset> entries) {
        static Pack read(Path path) throws Exception {
            var lines = Files.readAllLines(path);
            return new Pack(lines.get(0), lines.get(1), lines.subList(2, lines.size())
                    .stream().map(row -> {
                        var values = row.split("\t", 2);
                        return new Asset(values[0], values[1]);
                    }).toList());
        }

        Pack relabel(String newVersion, String newTime) {
            return new Pack(newVersion, newTime, entries);
        }
    }

    private final Pack builtin;
    private final Map<String, Asset> installed = new LinkedHashMap<>();
    private int writes;

    private RemotePackGuardHostCheck(Pack builtin) {
        this.builtin = builtin;
        builtin.entries.forEach(row -> installed.put(row.id, row));
    }

    private void apply(Pack incoming) throws Exception {
        RemotePackGuard.check(builtin.generatedAt, builtin.entries,
                incoming.generatedAt, incoming.entries, Asset::id);
        installed.clear();
        incoming.entries.forEach(row -> installed.put(row.id, row));
        writes++;
    }

    private void rejected(Pack incoming) throws Exception {
        var prior = Map.copyOf(installed);
        int priorWrites = writes;
        try {
            apply(incoming);
            throw new AssertionError("unexpected acceptance of " + incoming.version);
        } catch (RemotePackGuard.Rejected expected) {
            if (!prior.equals(installed) || writes != priorWrites) {
                throw new AssertionError("rejection mutated the installed library");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var current = Pack.read(Path.of(args[0]));
        var old = Pack.read(Path.of(args[1]));
        var retaggedOld = Pack.read(Path.of(args[2]));
        var test = new RemotePackGuardHostCheck(current);
        if (current.entries.size() != 5000 || old.entries.size() != 5000) {
            throw new AssertionError("fixture is not the release-sized library");
        }
        test.rejected(old);
        test.rejected(old.relabel("2030.11.29.1300", "2030-11-29T13:00:00Z"));
        test.rejected(retaggedOld);
        test.rejected(current.relabel("malformed", "2026.not-a-time"));

        var sentinel = "sentence-bank-long_health_services_11-0012";
        var missing = current.entries.stream().filter(e -> !e.id.equals(sentinel)).toList();
        test.rejected(new Pack("missing-story", current.generatedAt, missing));
        var resurrect = new ArrayList<>(current.entries);
        resurrect.add(new Asset("sentence-bank-archived-duplicate", "old story"));
        test.rejected(new Pack("archive-resurrection", current.generatedAt, resurrect));
        var duplicates = new ArrayList<>(current.entries);
        duplicates.add(current.entries.get(0));
        test.rejected(new Pack("duplicate-id", current.generatedAt, duplicates));

        // Valid vocabulary change with no story change. Repeating it must be allowed.
        var expectedStories = current.entries.stream().filter(e -> e.id.startsWith("sentence-bank-")).toList();
        var word = current.entries.stream().filter(e -> !e.id.startsWith("sentence-bank-")).findFirst().orElseThrow();
        var changed = new Asset(word.id, word.canonicalBody + " [vocabulary update]");
        var validRows = current.entries.stream().map(e -> e.id.equals(changed.id) ? changed : e).toList();
        var valid = new Pack("2026.11.30.0000", "2026-11-30T00:00:00Z", validRows);
        test.apply(current);
        test.apply(valid);
        test.rejected(old.relabel("2031.11.29.1300", "2031-11-29T13:00:00Z"));
        test.apply(valid);
        if (!changed.equals(test.installed.get(changed.id)) || test.writes != 3
                || expectedStories.size() != 2000
                || !expectedStories.stream().allMatch(e -> e.equals(test.installed.get(e.id)))) {
            throw new AssertionError("retry or story preservation failed");
        }
        System.out.println("RemotePackGuard: 11 checks passed on 5,000-entry fixtures (older, relabelled, forged priority, malformed, missing, revived archive, duplicate, current, legitimate newer, rejected retry, successful retry).");
    }
}
