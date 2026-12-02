package app.morphe.extension.newx.misc;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

import app.morphe.extension.crimera.settings.SettingsRegistry;
import app.morphe.extension.newx.settings.NewXLogger;

/**
 * Filters hidden tabs out of the NewX Explore GraphQL {@code UrpPageFragment} before it is mapped
 * into {@code UrpTimeline} pages.
 *
 * <p>Filtered pages are rebuilt as new immutable copies so Apollo's cached response keeps every
 * original server tab intact if the user later restores a hidden tab.
 */
public final class ExploreTabFilter {
    static final String SETTING_ID = "newx.explore.hidden_tabs";

    private ExploreTabFilter() {
    }

    /**
     * Hook entry point invoked right after unpacking {@code ExploreQuery.Data.explore_page} into
     * its {@code UrpPageFragment}.
     */
    public static Object filterExplorePage(Object urpPageFragment) {
        if (urpPageFragment == null) return null;

        try {
            if (!SettingsRegistry.isLoaded()) {
                SettingsRegistry.load();
            }
            Set<String> hiddenTabs =
                    SettingsRegistry.getStringSetOrDefault(SETTING_ID, Collections.emptySet());
            if (hiddenTabs == null || hiddenTabs.isEmpty()) {
                return urpPageFragment;
            }

            Object pageBody = getPageBody(urpPageFragment);
            if (pageBody == null) return urpPageFragment;

            Object segmentedTimelines = getOnSegmentedTimelines(pageBody);
            if (segmentedTimelines == null) return urpPageFragment;

            List<?> timelines = getTimelinesList(segmentedTimelines);
            if (timelines == null || timelines.isEmpty()) return urpPageFragment;

            ArrayList<Object> filtered =
                    filterTimelines(
                            timelines,
                            hiddenTabs,
                            ExploreTabFilter::getTimelineId,
                            ExploreTabFilter::getTimelineScribeSection);
            if (filtered == null) {
                return urpPageFragment;
            }

            Object newSegmented = copyOnSegmentedTimelines(segmentedTimelines, filtered);
            if (newSegmented == null) return urpPageFragment;

            Object newPageBody =
                    copyPageBody(
                            pageBody,
                            getPageBodyTypename(pageBody),
                            getPageBodyOnTimeline(pageBody),
                            newSegmented);
            if (newPageBody == null) return urpPageFragment;

            Object rebuilt = copyUrpPageFragment(urpPageFragment, newPageBody);
            return rebuilt != null ? rebuilt : urpPageFragment;
        } catch (Exception exception) {
            NewXLogger.printException(() -> "Failed to customize NewX explore tabs", exception);
            return urpPageFragment;
        }
    }

    /**
     * Package-private so tests can exercise tab filtering without the app or settings store.
     *
     * @return a new non-empty {@link ArrayList} when at least one tab was removed, or {@code null}
     *     when the tab list should be left unchanged.
     */
    static ArrayList<Object> filterTimelines(
            List<?> timelines,
            Set<String> hiddenTabs,
            Function<Object, String> idOf,
            Function<Object, String> scribeSectionOf
    ) {
        if (timelines == null || timelines.isEmpty() || hiddenTabs == null || hiddenTabs.isEmpty()) {
            return null;
        }
        Set<String> normalizedHidden = normalizeHiddenTabs(hiddenTabs);
        if (normalizedHidden.isEmpty()) {
            return null;
        }

        ArrayList<Object> filtered = new ArrayList<>(timelines.size());
        boolean removedAny = false;
        for (Object timeline : timelines) {
            if (timeline != null && isHidden(timeline, normalizedHidden, idOf, scribeSectionOf)) {
                removedAny = true;
                continue;
            }
            filtered.add(timeline);
        }

        if (!removedAny) {
            return null;
        }
        if (filtered.isEmpty()) {
            // Hiding every tab would blank Explore or trip Decompose Pages selectedIndex checks.
            if (timelines.size() == 1) {
                return null;
            }
            filtered.add(timelines.get(0));
        }
        return filtered;
    }

    private static Set<String> normalizeHiddenTabs(Set<String> hiddenTabs) {
        Set<String> normalized = new HashSet<>(hiddenTabs.size());
        for (String entry : hiddenTabs) {
            String key = normalizeKey(entry);
            if (key != null) {
                normalized.add(key);
            }
        }
        return normalized;
    }

    private static boolean isHidden(
            Object timeline,
            Set<String> normalizedHidden,
            Function<Object, String> idOf,
            Function<Object, String> scribeSectionOf
    ) {
        String id = normalizeKey(idOf.apply(timeline));
        if (id != null && normalizedHidden.contains(id)) {
            return true;
        }
        String section = normalizeKey(scribeSectionOf.apply(timeline));
        return section != null && normalizedHidden.contains(section);
    }

    private static String normalizeKey(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed.toLowerCase(Locale.ROOT);
    }

    private static String getTimelineScribeSection(Object timeline) {
        Object scribeConfig = getTimelineScribeConfig(timeline);
        return scribeConfig == null ? null : getScribeConfigSection(scribeConfig);
    }

    // Patch-injected bridges below replace the placeholder bodies with resolved field/constructor
    // operations on NewX's GraphQL UrpPageFragment models, avoiding runtime reflection.

    private static Object getPageBody(Object urpPageFragment) {
        return null;
    }

    private static String getPageBodyTypename(Object pageBody) {
        return null;
    }

    private static Object getPageBodyOnTimeline(Object pageBody) {
        return null;
    }

    private static Object getOnSegmentedTimelines(Object pageBody) {
        return null;
    }

    private static List<?> getTimelinesList(Object onSegmentedTimelines) {
        return null;
    }

    private static String getTimelineId(Object timeline) {
        return null;
    }

    private static Object getTimelineScribeConfig(Object timeline) {
        return null;
    }

    private static String getScribeConfigSection(Object scribeConfig) {
        return null;
    }

    private static Object copyOnSegmentedTimelines(
            Object original,
            ArrayList<Object> timelines
    ) {
        return null;
    }

    private static Object copyPageBody(
            Object original,
            String typename,
            Object onTimeline,
            Object onSegmentedTimelines
    ) {
        return null;
    }

    private static Object copyUrpPageFragment(
            Object original,
            Object pageBody
    ) {
        return null;
    }
}
