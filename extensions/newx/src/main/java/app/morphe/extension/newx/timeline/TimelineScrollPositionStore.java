package app.morphe.extension.newx.timeline;

import android.app.Application;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;

import androidx.annotation.Nullable;

import app.morphe.extension.newx.settings.NewXLogger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.crimera.settings.SettingsRegistry;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class TimelineScrollPositionStore {
    private static final String PREFERENCES_NAME = "piko_newx_timeline_positions";
    private static final String RESTORE_TIMELINE_POSITION_SETTING =
            "newx.timeline.restore_position";
    private static final String RESTORE_PROFILE_POSITION_SETTING =
            "newx.profile.restore_position";
    private static final String INDEX_SUFFIX = ".index";
    private static final String OFFSET_SUFFIX = ".offset";
    private static final String ENTRY_ID_SUFFIX = ".entry_id";
    private static final String SORT_INDEX_SUFFIX = ".sort_index";
    private static final String ITEM_INDEX_SUFFIX = ".item_index";
    private static final String PROFILE_KEY_PREFIX = "profile.";
    private static final String TIMELINE_KEY_PREFIX = "timeline.";
    static final long FLUSH_DELAY_MS = 600L;
    private static final Object SAVE_LOCK = new Object();
    private static final Runnable FLUSH_RUNNABLE = TimelineScrollPositionStore::flushPendingWrites;
    private static volatile SharedPreferences cachedPreferences;
    private static volatile long lastAccountId;
    private static SharedPreferences activePreferences;
    private static final HashMap<String, EntryState> inMemoryEntries = new HashMap<>();
    private static final HashMap<String, PendingWrite> dirtyWrites = new HashMap<>();
    private static boolean flushScheduled;
    private static boolean lifecycleFlushRegistered;
    private static volatile ScheduledExecutorService defaultFlushExecutor;
    private static volatile FlushScheduler flushScheduler = TimelineScrollPositionStore::scheduleOnExecutor;
    private static String stagedEntryId;
    private static long stagedSortIndex;
    private static boolean hasAnchorSearch;
    private static int anchorSearchListSize;
    private static long anchorSearchSortIndex;
    private static boolean anchorSearchExact;
    private static final ConcurrentHashMap<String, PendingAnchor> pendingAnchors =
            new ConcurrentHashMap<>();

    interface FlushScheduler {
        void schedule(Runnable task, long delayMs);
    }

    private static final class EntryState {
        boolean hasPosition;
        int index;
        int offset;
        boolean hasAnchorState;
        @Nullable String entryId;
        long sortIndex;
        int itemIndex;
    }

    private static final class PendingWrite {
        boolean positionDirty;
        int index;
        int offset;
        boolean anchorDirty;
        @Nullable String entryId;
        long sortIndex;
        int itemIndex;
    }

    private TimelineScrollPositionStore() {
    }

    /** Cheap admission check before the injected bridge builds a native resume anchor. */
    public static boolean shouldSaveAnchor(@Nullable Enum<?> timeline, long accountId) {
        if (timeline == null || accountId <= 0) return false;
        String name = timeline.name();
        try {
            if (isHomeTimeline(name) || isPerIdTimeline(name)) {
                return SettingsRegistry.getBooleanOrDefault(RESTORE_TIMELINE_POSITION_SETTING, true);
            }
            return name.startsWith("USER_PROFILE_")
                    && SettingsRegistry.getBooleanOrDefault(RESTORE_PROFILE_POSITION_SETTING, false);
        } catch (RuntimeException ignored) {
            // This is only an optimization. Leave error handling to the existing save path.
            return true;
        }
    }

    /** A composition with no custom restore pending needs no repository or account lookups. */
    public static boolean hasPendingAnchor() {
        return !pendingAnchors.isEmpty();
    }

    @Nullable
    public static int[] restore(Enum<?> timeline, @Nullable String profileId) {
        long accountId = lastAccountId;
        if (accountId <= 0) return null;
        // Refresh has no account in scope, so only restore after a scoped hook established one.
        return restoreInternal(timeline, profileId, accountId, false);
    }

    @Nullable
    public static int[] restore(
            Enum<?> timeline,
            @Nullable String profileId,
            long accountId
    ) {
        return restoreInternal(timeline, profileId, accountId, true);
    }

    @Nullable
    private static int[] restoreInternal(
            Enum<?> timeline,
            @Nullable String profileId,
            long accountId,
            boolean armAnchor
    ) {
        String timelineName = timeline == null ? null : timeline.name();
        if (accountId <= 0) {
            if (NewXLogger.isLoggingEnabled()) {
                NewXLogger.logger("NewX restore miss timeline=" + timelineName + " account=" + accountId
                        + " reason=no-account");
            }
            return null;
        }
        lastAccountId = accountId;

        try {
            boolean restoreTimelinePosition = SettingsRegistry.getBooleanOrDefault(
                    RESTORE_TIMELINE_POSITION_SETTING,
                    true
            );
            boolean restoreProfilePosition = SettingsRegistry.getBooleanOrDefault(
                    RESTORE_PROFILE_POSITION_SETTING,
                    false
            );
            String key = accountStorageKey(
                    accountId,
                    timelineName,
                    profileId,
                    restoreTimelinePosition,
                    restoreProfilePosition
            );
            if (NewXLogger.isLoggingEnabled()) {
                NewXLogger.logger("NewX restore timeline=" + timelineName + " profileId=" + profileId
                        + " account=" + accountId
                        + " key=" + key + " restoreTimeline=" + restoreTimelinePosition
                        + " restoreProfile=" + restoreProfilePosition);
            }
            if (key == null) return null;

            SharedPreferences preferences = preferences();
            if (preferences == null) {
                if (armAnchor) pendingAnchors.remove(key);
                if (NewXLogger.isLoggingEnabled()) {
                    NewXLogger.logger("NewX restore miss timeline=" + timelineName + " account=" + accountId
                            + " reason=no-preferences");
                }
                return null;
            }

            // Check the in-memory write-back cache first so tab switches or refreshes immediately
            // see positions buffered ahead of the debounced SharedPreferences flush.
            int index = -1;
            int offset = 0;
            boolean hasMemoryPosition = false;
            boolean hasMemoryAnchor = false;
            String memoryEntryId = null;
            long memorySortIndex = 0L;
            int memoryItemIndex = 0;
            synchronized (SAVE_LOCK) {
                if (preferences == activePreferences) {
                    EntryState cached = inMemoryEntries.get(key);
                    if (cached != null) {
                        if (cached.hasPosition) {
                            hasMemoryPosition = true;
                            index = cached.index;
                            offset = cached.offset;
                        }
                        if (cached.hasAnchorState) {
                            hasMemoryAnchor = true;
                            memoryEntryId = cached.entryId;
                            memorySortIndex = cached.sortIndex;
                            memoryItemIndex = cached.itemIndex;
                        }
                    }
                }
            }

            if (!hasMemoryPosition) {
                // Saved positions are never negative, so -1 doubles as the missing-entry
                // sentinel. One fewer prefs lookup and key concat than contains() + getInt().
                String indexKey = key + INDEX_SUFFIX;
                index = preferences.getInt(indexKey, -1);
                if (index < 0) {
                    if (armAnchor) pendingAnchors.remove(key);
                    if (NewXLogger.isLoggingEnabled()) {
                        NewXLogger.logger("NewX restore miss timeline=" + timelineName + " account=" + accountId
                                + " key=" + key
                                + " reason=no-entry");
                    }
                    return null;
                }
                offset = preferences.getInt(key + OFFSET_SUFFIX, 0);
            }

            if (armAnchor) {
                String entryId = hasMemoryAnchor
                        ? memoryEntryId
                        : preferences.getString(key + ENTRY_ID_SUFFIX, null);
                if (entryId == null) {
                    pendingAnchors.remove(key);
                } else {
                    long sortIndex = hasMemoryAnchor
                            ? memorySortIndex
                            : preferences.getLong(key + SORT_INDEX_SUFFIX, 0L);
                    int itemIndex = hasMemoryAnchor
                            ? memoryItemIndex
                            : preferences.getInt(key + ITEM_INDEX_SUFFIX, 0);
                    pendingAnchors.put(key, new PendingAnchor(
                            entryId,
                            sortIndex,
                            itemIndex,
                            index,
                            offset
                    ));
                }
            }
            if (NewXLogger.isLoggingEnabled()) {
                NewXLogger.logger("NewX restore hit timeline=" + timelineName + " account=" + accountId
                        + " key=" + key
                        + " index=" + index + " offset=" + offset);
            }
            return new int[]{index, offset};
        } catch (Exception exception) {
            NewXLogger.printException(() -> "Failed to restore NewX timeline position account=" + accountId,
                    exception);
            return null;
        }
    }

    public static void saveAnchor(
            Enum<?> timeline,
            @Nullable String profileId,
            long accountId,
            @Nullable String entryId,
            long sortIndex,
            int itemIndex
    ) {
        String timelineName = timeline == null ? null : timeline.name();
        if (accountId <= 0) return;
        lastAccountId = accountId;
        // X's resume factory can return cursor gaps and prompts; they move or vanish on reload, so
        // relocating to them lands on an unrelated post. Clear the anchor and keep the index restore.
        if (!isPostAnchor(entryId)) entryId = null;

        try {
            String key = accountStorageKeyFor(timelineName, profileId, accountId);
            if (key == null) return;

            SharedPreferences preferences = preferences();
            if (preferences == null) return;

            boolean shouldSchedule = false;
            synchronized (SAVE_LOCK) {
                resetCacheIfPreferencesChangedLocked(preferences);
                EntryState state = inMemoryEntries.get(key);
                if (state != null && state.hasAnchorState
                        && equal(entryId, state.entryId)
                        && sortIndex == state.sortIndex && itemIndex == state.itemIndex) {
                    return;
                }
                if (state == null) {
                    state = new EntryState();
                    inMemoryEntries.put(key, state);
                }
                state.hasAnchorState = true;
                state.entryId = entryId;
                state.sortIndex = sortIndex;
                state.itemIndex = itemIndex;

                PendingWrite pending = dirtyWrites.get(key);
                if (pending == null) {
                    pending = new PendingWrite();
                    dirtyWrites.put(key, pending);
                }
                pending.anchorDirty = true;
                pending.entryId = entryId;
                pending.sortIndex = sortIndex;
                pending.itemIndex = itemIndex;

                if (!flushScheduled) {
                    flushScheduled = true;
                    shouldSchedule = true;
                }
            }
            if (shouldSchedule) {
                scheduleFlush();
            }

            if (NewXLogger.isLoggingEnabled()) {
                String detail = entryId == null
                        ? "reason=no-anchor"
                        : "entryId=" + entryId + " sortIndex=" + sortIndex + " itemIndex=" + itemIndex;
                NewXLogger.logger("NewX save-anchor timeline=" + timelineName + " account=" + accountId
                        + " key=" + key + " " + detail);
            }
        } catch (Exception exception) {
            NewXLogger.printException(() -> "Failed to save NewX timeline anchor account=" + accountId,
                    exception);
        }
    }

    @Nullable
    public static String pendingAnchorEntryId(
            Enum<?> timeline,
            @Nullable String profileId,
            long accountId
    ) {
        String key = pendingAnchorKey(timeline, profileId, accountId);
        if (key == null) return null;
        PendingAnchor pending = pendingAnchors.get(key);
        return pending == null ? null : pending.entryId;
    }

    public static long pendingAnchorSortIndex(
            Enum<?> timeline,
            @Nullable String profileId,
            long accountId
    ) {
        String key = pendingAnchorKey(timeline, profileId, accountId);
        if (key == null) return 0L;
        PendingAnchor pending = pendingAnchors.get(key);
        return pending == null ? 0L : pending.sortIndex;
    }

    /**
     * Records the restore hook's list search right before {@link #consumeAnchor}: the loaded item
     * count, the matched row's current sort index, and whether entry id and sort index both matched.
     */
    public static void recordAnchorSearch(int listSize, long foundSortIndex, boolean exact) {
        anchorSearchListSize = listSize;
        anchorSearchSortIndex = foundSortIndex;
        anchorSearchExact = exact;
        hasAnchorSearch = true;
    }

    @Nullable
    public static int[] consumeAnchor(
            Enum<?> timeline,
            @Nullable String profileId,
            long accountId,
            int foundItemIndex
    ) {
        String timelineName = timeline == null ? null : timeline.name();
        String key = pendingAnchorKey(timeline, profileId, accountId);
        if (key == null) return null;
        boolean searched = hasAnchorSearch;
        hasAnchorSearch = false;
        PendingAnchor pending = pendingAnchors.remove(key);
        if (pending == null) return null;

        boolean loggingEnabled = NewXLogger.isLoggingEnabled();
        if (foundItemIndex < 0) {
            if (loggingEnabled) {
                NewXLogger.logger("NewX anchor timeline=" + timelineName + " account=" + accountId
                        + " found=" + foundItemIndex + " savedItem=" + pending.itemIndex
                        + " savedIndex=" + pending.savedIndex
                        + " items=" + (searched ? anchorSearchListSize : -1)
                        + " entryId=" + pending.entryId + " reason=post-gone -> top");
            }
            return new int[]{0, 0};
        }

        // An entry-id-only match carries the row's current sort index; the scroll key needs it.
        long sortIndex = searched ? anchorSearchSortIndex : pending.sortIndex;
        stagedEntryId = pending.entryId;
        stagedSortIndex = sortIndex;
        if (loggingEnabled) {
            String match = !searched || anchorSearchExact
                    ? "exact"
                    : "entry-id sortIndex=" + pending.sortIndex + "->" + sortIndex;
            NewXLogger.logger("NewX anchor timeline=" + timelineName + " account=" + accountId
                    + " found=" + foundItemIndex + " savedItem=" + pending.itemIndex
                    + " items=" + (searched ? anchorSearchListSize : -1) + " match=" + match
                    + " -> relocate-by-key entryId=" + pending.entryId);
        }
        // Returning the restored position makes X call requestScrollToItem, which forces the remeasure
        // that applies the staged key (written right after that call).
        return new int[]{pending.savedIndex, pending.savedOffset};
    }

    @Nullable
    public static String takeStagedAnchorEntryId() {
        String entryId = stagedEntryId;
        stagedEntryId = null;
        return entryId;
    }

    public static long stagedAnchorSortIndex() {
        return stagedSortIndex;
    }

    @Nullable
    private static String pendingAnchorKey(
            Enum<?> timeline,
            @Nullable String profileId,
            long accountId
    ) {
        if (accountId <= 0) return null;
        try {
            return accountStorageKeyFor(timeline == null ? null : timeline.name(), profileId, accountId);
        } catch (Exception exception) {
            NewXLogger.printException(() -> "Failed to resolve NewX timeline anchor account=" + accountId,
                    exception);
            return null;
        }
    }

    /** URT post entries: plain posts and conversation modules. Promoted posts, cursors and prompts are excluded. */
    static boolean isPostAnchor(@Nullable String entryId) {
        if (entryId == null || entryId.startsWith("promoted-")) return false;
        return entryId.startsWith("tweet-") || entryId.contains("conversation-");
    }

    @Nullable
    private static String accountStorageKeyFor(
            @Nullable String timelineName,
            @Nullable String profileId,
            long accountId
    ) {
        boolean restoreTimelinePosition = SettingsRegistry.getBooleanOrDefault(
                RESTORE_TIMELINE_POSITION_SETTING,
                true
        );
        boolean restoreProfilePosition = SettingsRegistry.getBooleanOrDefault(
                RESTORE_PROFILE_POSITION_SETTING,
                false
        );
        return accountStorageKey(
                accountId,
                timelineName,
                profileId,
                restoreTimelinePosition,
                restoreProfilePosition
        );
    }

    private static boolean equal(@Nullable String first, @Nullable String second) {
        return first == null ? second == null : first.equals(second);
    }

    private static final class PendingAnchor {
        private final String entryId;
        private final long sortIndex;
        private final int itemIndex;
        private final int savedIndex;
        private final int savedOffset;

        private PendingAnchor(
                String entryId,
                long sortIndex,
                int itemIndex,
                int savedIndex,
                int savedOffset
        ) {
            this.entryId = entryId;
            this.sortIndex = sortIndex;
            this.itemIndex = itemIndex;
            this.savedIndex = savedIndex;
            this.savedOffset = savedOffset;
        }
    }

    /** Saves an already decoded position without allocating or reflectively parsing a holder. */
    public static void save(
            Enum<?> timeline,
            @Nullable String profileId,
            long accountId,
            int index,
            int offset
    ) {
        String timelineName = timeline == null ? null : timeline.name();
        if (accountId <= 0) {
            if (NewXLogger.isLoggingEnabled()) {
                NewXLogger.logger("NewX save skip timeline=" + timelineName + " account=" + accountId
                        + " reason=no-account");
            }
            return;
        }
        lastAccountId = accountId;

        if (index < 0 || offset < 0) {
            if (NewXLogger.isLoggingEnabled()) {
                NewXLogger.logger("NewX save skip timeline=" + timelineName + " account=" + accountId
                        + " reason=negative-position");
            }
            return;
        }

        try {
            boolean restoreTimelinePosition = SettingsRegistry.getBooleanOrDefault(
                    RESTORE_TIMELINE_POSITION_SETTING,
                    true
            );
            boolean restoreProfilePosition = SettingsRegistry.getBooleanOrDefault(
                    RESTORE_PROFILE_POSITION_SETTING,
                    false
            );
            String key = accountStorageKey(
                    accountId,
                    timelineName,
                    profileId,
                    restoreTimelinePosition,
                    restoreProfilePosition
            );
            if (key == null) return;

            SharedPreferences preferences = preferences();
            if (preferences == null) return;

            boolean shouldSchedule = false;
            synchronized (SAVE_LOCK) {
                resetCacheIfPreferencesChangedLocked(preferences);
                EntryState state = inMemoryEntries.get(key);
                if (state != null && state.hasPosition
                        && state.index == index && state.offset == offset) {
                    return;
                }
                if (state == null) {
                    state = new EntryState();
                    inMemoryEntries.put(key, state);
                }
                state.hasPosition = true;
                state.index = index;
                state.offset = offset;

                PendingWrite pending = dirtyWrites.get(key);
                if (pending == null) {
                    pending = new PendingWrite();
                    dirtyWrites.put(key, pending);
                }
                pending.positionDirty = true;
                pending.index = index;
                pending.offset = offset;

                if (!flushScheduled) {
                    flushScheduled = true;
                    shouldSchedule = true;
                }
            }
            if (shouldSchedule) {
                scheduleFlush();
            }

            if (NewXLogger.isLoggingEnabled()) {
                NewXLogger.logger("NewX save timeline=" + timelineName + " account=" + accountId + " key=" + key
                        + " index=" + index + " offset=" + offset);
            }
        } catch (Exception exception) {
            NewXLogger.printException(() -> "Failed to save NewX timeline position account=" + accountId,
                    exception);
        }
    }

    /**
     * Returns whether X's process-local position map should be trusted for this timeline type.
     *
     * <p>X keys the map by timeline type only, so per-profile timelines must use the persistent
     * store instead. The same holds for per-id timelines (lists, topics, communities) while their
     * persistent restore is enabled: two pinned lists would otherwise share one LIST_POSTS slot.
     * Every other type must keep its native holder: deleting it breaks in-session back navigation
     * (for example CONVERSATION threads) because the persistent store has no entry to replace it
     * with, and X then rebuilds the list at index 0.
     */
    public static boolean useInMemoryPosition(Enum<?> timeline) {
        String timelineName = timeline == null ? null : timeline.name();
        // Only per-id types depend on the toggle, so other timelines skip the settings read.
        boolean restoreTimelinePosition = timelineName != null && isPerIdTimeline(timelineName)
                && SettingsRegistry.getBooleanOrDefault(RESTORE_TIMELINE_POSITION_SETTING, true);
        boolean useInMemory = useInMemoryPosition(timelineName, restoreTimelinePosition);
        if (NewXLogger.isLoggingEnabled()) {
            NewXLogger.logger("NewX in-memory timeline=" + timelineName + " useInMemory=" + useInMemory);
        }
        return useInMemory;
    }

    static boolean useInMemoryPosition(@Nullable String timelineName, boolean restoreTimelinePosition) {
        if (timelineName == null || timelineName.startsWith("USER_PROFILE_")) return false;
        return !(restoreTimelinePosition && isPerIdTimeline(timelineName));
    }

    static String storageKey(
            @Nullable String timelineName,
            @Nullable String profileId,
            boolean restoreTimelinePosition,
            boolean restoreProfilePosition
    ) {
        if (timelineName == null) return null;
        if (isHomeTimeline(timelineName)) {
            return restoreTimelinePosition ? timelineName : null;
        }
        if (isPerIdTimeline(timelineName)) {
            // X builds these identities as the type name plus the list/topic/community id, so a
            // bare type name means no id was available and every timeline of the type would
            // collide on one key.
            if (!restoreTimelinePosition || profileId == null) return null;
            String identity = profileId.trim();
            if (identity.isEmpty() || identity.equals(timelineName)) return null;
            return TIMELINE_KEY_PREFIX + identity;
        }
        if (!restoreProfilePosition || !timelineName.startsWith("USER_PROFILE_")) return null;
        if (profileId == null) return null;
        String trimmedProfileId = profileId.trim();
        if (trimmedProfileId.isEmpty()) return null;
        return PROFILE_KEY_PREFIX + timelineName + "." + trimmedProfileId;
    }

    @Nullable
    static String accountStorageKey(
            long accountId,
            @Nullable String timelineName,
            @Nullable String profileId,
            boolean restoreTimelinePosition,
            boolean restoreProfilePosition
    ) {
        if (accountId <= 0) return null;
        String key = storageKey(
                timelineName,
                profileId,
                restoreTimelinePosition,
                restoreProfilePosition
        );
        if (key == null) return null;
        return "account." + accountId + "." + key;
    }

    private static boolean isHomeTimeline(String timelineName) {
        return "FOR_YOU".equals(timelineName) || "FOLLOWING".equals(timelineName)
                || "RANKED_FOLLOWING".equals(timelineName);
    }

    /** Timelines that can be pinned as home tabs, each keyed by its own list/topic/community id. */
    private static boolean isPerIdTimeline(String timelineName) {
        return "LIST_POSTS".equals(timelineName) || "TOPIC".equals(timelineName)
                || "COMMUNITY_DETAIL_POSTS".equals(timelineName);
    }

    /**
     * Flushes any debounced position and anchor updates to {@link SharedPreferences} in a single
     * {@code Editor.apply()} batch. Called by the coalesced flush timer and on UI backgrounding.
     */
    public static void flushPendingWrites() {
        synchronized (SAVE_LOCK) {
            flushScheduled = false;
            if (activePreferences == null || dirtyWrites.isEmpty()) return;
            try {
                SharedPreferences.Editor editor = activePreferences.edit();
                for (Map.Entry<String, PendingWrite> entry : dirtyWrites.entrySet()) {
                    String key = entry.getKey();
                    PendingWrite write = entry.getValue();
                    if (write.positionDirty) {
                        editor.putInt(key + INDEX_SUFFIX, write.index)
                                .putInt(key + OFFSET_SUFFIX, write.offset);
                    }
                    if (write.anchorDirty) {
                        if (write.entryId == null) {
                            editor.remove(key + ENTRY_ID_SUFFIX)
                                    .remove(key + SORT_INDEX_SUFFIX)
                                    .remove(key + ITEM_INDEX_SUFFIX);
                        } else {
                            editor.putString(key + ENTRY_ID_SUFFIX, write.entryId)
                                    .putLong(key + SORT_INDEX_SUFFIX, write.sortIndex)
                                    .putInt(key + ITEM_INDEX_SUFFIX, write.itemIndex);
                        }
                    }
                }
                dirtyWrites.clear();
                editor.apply();
            } catch (Exception exception) {
                NewXLogger.printException(() -> "Failed to flush NewX timeline positions", exception);
            }
        }
    }

    private static void resetCacheIfPreferencesChangedLocked(SharedPreferences preferences) {
        if (activePreferences != preferences) {
            activePreferences = preferences;
            inMemoryEntries.clear();
            dirtyWrites.clear();
            flushScheduled = false;
        }
    }

    private static void scheduleFlush() {
        try {
            flushScheduler.schedule(FLUSH_RUNNABLE, FLUSH_DELAY_MS);
        } catch (RuntimeException exception) {
            // Fall back to synchronous flush if the scheduler rejects the task.
            flushPendingWrites();
        }
    }

    private static void scheduleOnExecutor(Runnable task, long delayMs) {
        ScheduledExecutorService executor = defaultFlushExecutor;
        if (executor == null) {
            synchronized (TimelineScrollPositionStore.class) {
                executor = defaultFlushExecutor;
                if (executor == null) {
                    executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
                        Thread thread = new Thread(runnable, "piko-scroll-flush");
                        thread.setDaemon(true);
                        return thread;
                    });
                    defaultFlushExecutor = executor;
                }
            }
        }
        executor.schedule(task, delayMs, TimeUnit.MILLISECONDS);
    }

    private static void registerLifecycleFlush(Context context) {
        if (lifecycleFlushRegistered) return;
        Context appContext = context.getApplicationContext();
        if (!(appContext instanceof Application application)) return;
        lifecycleFlushRegistered = true;
        application.registerComponentCallbacks(new ComponentCallbacks2() {
            @Override
            public void onTrimMemory(int level) {
                if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
                    flushPendingWrites();
                }
            }

            @Override
            public void onConfigurationChanged(Configuration newConfig) {
            }

            @Override
            public void onLowMemory() {
                flushPendingWrites();
            }
        });
    }

    static void setPreferencesForTest(@Nullable SharedPreferences preferences) {
        synchronized (SAVE_LOCK) {
            cachedPreferences = preferences;
            activePreferences = null;
            inMemoryEntries.clear();
            dirtyWrites.clear();
            flushScheduled = false;
            pendingAnchors.clear();
            lastAccountId = 0L;
        }
    }

    static void setFlushSchedulerForTest(@Nullable FlushScheduler scheduler) {
        flushScheduler = scheduler != null
                ? scheduler
                : TimelineScrollPositionStore::scheduleOnExecutor;
    }

    @Nullable
    private static SharedPreferences preferences() {
        SharedPreferences cached = cachedPreferences;
        if (cached != null) return cached;

        Context context = Utils.getContext();
        if (context == null) return null;

        synchronized (TimelineScrollPositionStore.class) {
            cached = cachedPreferences;
            if (cached != null) return cached;
            registerLifecycleFlush(context);
            cached = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE);
            cachedPreferences = cached;
            return cached;
        }
    }
}
