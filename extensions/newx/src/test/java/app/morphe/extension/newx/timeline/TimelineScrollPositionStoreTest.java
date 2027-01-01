package app.morphe.extension.newx.timeline;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;

import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

public final class TimelineScrollPositionStoreTest {
    @After
    public void resetStore() {
        TimelineScrollPositionStore.setFlushSchedulerForTest(null);
        TimelineScrollPositionStore.setPreferencesForTest(null);
    }
    private enum TimelineType {
        FOR_YOU,
        FOLLOWING,
        RANKED_FOLLOWING,
        CONVERSATION,
        USER_PROFILE_POSTS_ONLY,
    }

    @Test
    public void homeKeysAreAllowedForForYouFollowingAndRankedFollowing() {
        assertEquals(
                "FOR_YOU",
                TimelineScrollPositionStore.storageKey("FOR_YOU", null, true, false)
        );
        assertEquals(
                "FOLLOWING",
                TimelineScrollPositionStore.storageKey("FOLLOWING", null, true, false)
        );
        assertEquals(
                "RANKED_FOLLOWING",
                TimelineScrollPositionStore.storageKey("RANKED_FOLLOWING", null, true, false)
        );
        assertNull(
                TimelineScrollPositionStore.storageKey("FOR_YOU", null, false, false)
        );
    }

    @Test
    public void inMemoryPositionsAreAllowedForEveryTimelineExceptProfiles() {
        assertTrue(TimelineScrollPositionStore.useInMemoryPosition(TimelineType.FOR_YOU));
        assertTrue(TimelineScrollPositionStore.useInMemoryPosition(TimelineType.FOLLOWING));
        assertTrue(TimelineScrollPositionStore.useInMemoryPosition(TimelineType.RANKED_FOLLOWING));
        // Conversation threads have no persistent key, so the native holder must survive.
        assertTrue(TimelineScrollPositionStore.useInMemoryPosition(TimelineType.CONVERSATION));
        assertFalse(TimelineScrollPositionStore.useInMemoryPosition(TimelineType.USER_PROFILE_POSTS_ONLY));
        // X shares one in-memory slot across all lists, so restored lists must bypass it; with
        // restore off the native holder is the only in-session position and must survive.
        assertFalse(TimelineScrollPositionStore.useInMemoryPosition("LIST_POSTS", true));
        assertTrue(TimelineScrollPositionStore.useInMemoryPosition("LIST_POSTS", false));
    }

    @Test
    public void perIdTimelineKeysRequireTheTimelineToggleAndAnId() {
        assertEquals(
                "timeline.LIST_POSTS123",
                TimelineScrollPositionStore.storageKey("LIST_POSTS", " LIST_POSTS123 ", true, false)
        );
        assertEquals(
                "timeline.TOPIC456",
                TimelineScrollPositionStore.storageKey("TOPIC", "TOPIC456", true, false)
        );
        assertNull(
                TimelineScrollPositionStore.storageKey("LIST_POSTS", "LIST_POSTS123", false, true)
        );
        // A bare type name carries no id and would make every list share one position.
        assertNull(
                TimelineScrollPositionStore.storageKey("LIST_POSTS", "LIST_POSTS", true, false)
        );
        assertNull(TimelineScrollPositionStore.storageKey("LIST_POSTS", null, true, false));
    }

    @Test
    public void profileKeysRequireTheProfileToggleAndProfileId() {
        assertNull(
                TimelineScrollPositionStore.storageKey(
                        "USER_PROFILE_POSTS_ONLY",
                        "42",
                        true,
                        false
                )
        );
        assertEquals(
                "profile.USER_PROFILE_POSTS_ONLY.42",
                TimelineScrollPositionStore.storageKey(
                        "USER_PROFILE_POSTS_ONLY",
                        " 42 ",
                        true,
                        true
                )
        );
        assertNull(
                TimelineScrollPositionStore.storageKey(
                        "USER_PROFILE_POSTS_ONLY",
                        " ",
                        true,
                        true
                )
        );
    }

    @Test
    public void accountStorageKeysAreScopedAndRequireAnAccountAndInnerKey() {
        assertEquals(
                "account.101.FOLLOWING",
                TimelineScrollPositionStore.accountStorageKey(101, "FOLLOWING", null, true, false)
        );
        assertEquals(
                "account.202.FOLLOWING",
                TimelineScrollPositionStore.accountStorageKey(202, "FOLLOWING", null, true, false)
        );
        assertNull(
                TimelineScrollPositionStore.accountStorageKey(0, "FOLLOWING", null, true, false)
        );
        assertNull(
                TimelineScrollPositionStore.accountStorageKey(-1, "FOLLOWING", null, true, false)
        );
        assertNull(
                TimelineScrollPositionStore.accountStorageKey(101, "FOR_YOU", null, false, false)
        );
        assertEquals(
                "account.101.timeline.LIST_POSTS123",
                TimelineScrollPositionStore.accountStorageKey(
                        101,
                        "LIST_POSTS",
                        "LIST_POSTS123",
                        true,
                        false
                )
        );
    }

    /** Device run (issue #93): a cursor-gap anchor moved on reload and the restore landed on another post. */
    @Test
    public void onlyPostEntriesAreAnchors() {
        assertTrue(TimelineScrollPositionStore.isPostAnchor("tweet-2111445910299488679"));
        assertTrue(TimelineScrollPositionStore.isPostAnchor("home-conversation-2111444960834879958"));
        assertFalse(TimelineScrollPositionStore.isPostAnchor("cursor-gap-2111451911403077525"));
        assertFalse(TimelineScrollPositionStore.isPostAnchor("flip-prompt-message-suspended-prompt"));
        assertFalse(TimelineScrollPositionStore.isPostAnchor("promoted-tweet-2111445910299488679"));
        assertFalse(TimelineScrollPositionStore.isPostAnchor(null));
    }

    @Test
    public void rapidSavesCoalesceIntoSingleApplyWhileRestoreReadsLatestInMemory() {
        InMemoryPreferences prefs = new InMemoryPreferences();
        List<Runnable> scheduled = new ArrayList<>();
        TimelineScrollPositionStore.setPreferencesForTest(prefs);
        TimelineScrollPositionStore.setFlushSchedulerForTest((task, delayMs) -> {
            assertEquals(TimelineScrollPositionStore.FLUSH_DELAY_MS, delayMs);
            scheduled.add(task);
        });

        for (int i = 0; i < 50; i++) {
            TimelineScrollPositionStore.save(TimelineType.FOR_YOU, null, 101L, i, i * 10);
            TimelineScrollPositionStore.saveAnchor(
                    TimelineType.FOR_YOU,
                    null,
                    101L,
                    "tweet-" + (1000 + i),
                    2000L + i,
                    i
            );
        }

        // All 100 updates must coalesce into a single pending flush without touching SharedPreferences yet.
        assertEquals(1, scheduled.size());
        assertEquals(0, prefs.applyCount.get());

        // Restore must immediately observe the latest buffered position and anchor before flush runs.
        assertArrayEquals(
                new int[]{49, 490},
                TimelineScrollPositionStore.restore(TimelineType.FOR_YOU, null, 101L)
        );
        assertEquals(
                "tweet-1049",
                TimelineScrollPositionStore.pendingAnchorEntryId(TimelineType.FOR_YOU, null, 101L)
        );
        assertEquals(
                2049L,
                TimelineScrollPositionStore.pendingAnchorSortIndex(TimelineType.FOR_YOU, null, 101L)
        );

        // Running the single scheduled flush commits both position and anchor in one apply().
        scheduled.remove(0).run();
        assertEquals(1, prefs.applyCount.get());
        assertEquals(49, prefs.getInt("account.101.FOR_YOU.index", -1));
        assertEquals(490, prefs.getInt("account.101.FOR_YOU.offset", -1));
        assertEquals("tweet-1049", prefs.getString("account.101.FOR_YOU.entry_id", null));
        assertEquals(2049L, prefs.getLong("account.101.FOR_YOU.sort_index", -1L));
        assertEquals(49, prefs.getInt("account.101.FOR_YOU.item_index", -1));

        // Redundant flush with no new edits must not call apply() again.
        TimelineScrollPositionStore.flushPendingWrites();
        assertEquals(1, prefs.applyCount.get());
    }

    @Test
    public void clearingAnchorUpdatesInMemoryStateAndRemovesPersistedAnchorOnFlush() {
        InMemoryPreferences prefs = new InMemoryPreferences();
        List<Runnable> scheduled = new ArrayList<>();
        TimelineScrollPositionStore.setPreferencesForTest(prefs);
        TimelineScrollPositionStore.setFlushSchedulerForTest((task, delayMs) -> scheduled.add(task));

        TimelineScrollPositionStore.save(TimelineType.FOLLOWING, null, 202L, 12, 34);
        TimelineScrollPositionStore.saveAnchor(
                TimelineType.FOLLOWING,
                null,
                202L,
                "tweet-999",
                555L,
                12
        );
        scheduled.remove(0).run();
        assertEquals("tweet-999", prefs.getString("account.202.FOLLOWING.entry_id", null));

        // A cursor-gap anchor clears the anchor both in memory and (after flush) in prefs.
        TimelineScrollPositionStore.saveAnchor(
                TimelineType.FOLLOWING,
                null,
                202L,
                "cursor-gap-123",
                600L,
                13
        );
        assertArrayEquals(
                new int[]{12, 34},
                TimelineScrollPositionStore.restore(TimelineType.FOLLOWING, null, 202L)
        );
        assertNull(TimelineScrollPositionStore.pendingAnchorEntryId(TimelineType.FOLLOWING, null, 202L));

        scheduled.remove(0).run();
        assertNull(prefs.getString("account.202.FOLLOWING.entry_id", null));
        assertEquals(2, prefs.applyCount.get());
    }

    private static final class InMemoryPreferences implements SharedPreferences {
        private final Map<String, Object> values = new HashMap<>();
        private final AtomicInteger applyCount = new AtomicInteger();

        @Override
        public Map<String, ?> getAll() {
            return new HashMap<>(values);
        }

        @Override
        public String getString(String key, String defValue) {
            Object v = values.get(key);
            return v instanceof String ? (String) v : defValue;
        }

        @Override
        public Set<String> getStringSet(String key, Set<String> defValues) {
            return defValues;
        }

        @Override
        public int getInt(String key, int defValue) {
            Object v = values.get(key);
            return v instanceof Integer ? (Integer) v : defValue;
        }

        @Override
        public long getLong(String key, long defValue) {
            Object v = values.get(key);
            return v instanceof Long ? (Long) v : defValue;
        }

        @Override
        public float getFloat(String key, float defValue) {
            Object v = values.get(key);
            return v instanceof Float ? (Float) v : defValue;
        }

        @Override
        public boolean getBoolean(String key, boolean defValue) {
            Object v = values.get(key);
            return v instanceof Boolean ? (Boolean) v : defValue;
        }

        @Override
        public boolean contains(String key) {
            return values.containsKey(key);
        }

        @Override
        public Editor edit() {
            return new Editor() {
                private final Map<String, Object> staged = new HashMap<>();
                private final List<String> removed = new ArrayList<>();
                private boolean cleared;

                @Override
                public Editor putString(String key, String value) {
                    staged.put(key, value);
                    return this;
                }

                @Override
                public Editor putStringSet(String key, Set<String> valuesSet) {
                    staged.put(key, valuesSet);
                    return this;
                }

                @Override
                public Editor putInt(String key, int value) {
                    staged.put(key, value);
                    return this;
                }

                @Override
                public Editor putLong(String key, long value) {
                    staged.put(key, value);
                    return this;
                }

                @Override
                public Editor putFloat(String key, float value) {
                    staged.put(key, value);
                    return this;
                }

                @Override
                public Editor putBoolean(String key, boolean value) {
                    staged.put(key, value);
                    return this;
                }

                @Override
                public Editor remove(String key) {
                    removed.add(key);
                    staged.remove(key);
                    return this;
                }

                @Override
                public Editor clear() {
                    cleared = true;
                    staged.clear();
                    return this;
                }

                @Override
                public boolean commit() {
                    apply();
                    return true;
                }

                @Override
                public void apply() {
                    applyCount.incrementAndGet();
                    if (cleared) values.clear();
                    for (String k : removed) values.remove(k);
                    values.putAll(staged);
                }
            };
        }

        @Override
        public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        }

        @Override
        public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        }
    }
}
