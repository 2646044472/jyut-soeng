package dev.local.yuecal.data;

import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/** The signed APK is the authority for the finalized story library, not a feed timestamp. */
public final class RemotePackGuard {
    private static final String STORY_ID_PREFIX = "sentence-bank-";

    private RemotePackGuard() {}

    public static final class Rejected extends IOException {
        Rejected(String message) {
            super(message);
        }
    }

    public static <Entry> void check(
            String bundledGeneratedAt,
            List<Entry> bundled,
            String remoteGeneratedAt,
            List<Entry> remote,
            Function<Entry, String> idOf) throws Rejected {
        try {
            if (Instant.parse(remoteGeneratedAt).isBefore(Instant.parse(bundledGeneratedAt))) {
                throw new Rejected("GitHub 内容包早于当前应用；已保留本机内容。");
            }
        } catch (DateTimeParseException e) {
            throw new Rejected("GitHub 内容包缺少有效时间；已保留本机内容。");
        }

        Map<String, Entry> protectedStories = new HashMap<>();
        for (Entry entry : bundled) {
            String id = idOf.apply(entry);
            if (id.startsWith(STORY_ID_PREFIX)) {
                protectedStories.put(id, entry);
            }
        }

        Set<String> seen = new HashSet<>();
        Set<String> remoteStoryIds = new HashSet<>();
        for (Entry entry : remote) {
            String id = idOf.apply(entry);
            if (id.trim().isEmpty() || !seen.add(id)) {
                throw new Rejected("GitHub 内容包存在空白或重复的条目编号；已保留本机内容。");
            }
            // Protect by stable ID, not a remote-supplied type, priority flag, or version label.
            if (id.startsWith(STORY_ID_PREFIX)) {
                if (!Objects.equals(protectedStories.get(id), entry)) {
                    throw storyPackMismatch();
                }
                remoteStoryIds.add(id);
            }
        }

        if (!remoteStoryIds.equals(protectedStories.keySet())) {
            throw storyPackMismatch();
        }
    }

    private static Rejected storyPackMismatch() {
        return new Rejected("GitHub 内容包的故事与当前应用不同；已保留本机内容。故事更新需要新版应用。");
    }
}
