package app.morphe.extension.newx.misc;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import app.morphe.extension.crimera.settings.SettingsRegistry;
import app.morphe.extension.newx.settings.NewXLogger;

/**
 * Filters hidden tabs out of the NewX search results pager before it builds its Decompose pages.
 *
 * <p>The patched caller feeds the returned array back into NewX's persistent-list factory so the
 * pager keeps the exact immutable-list implementation expected downstream.
 */
public final class SearchTabFilter {
    static final String SETTING_ID = "newx.search.hidden_tabs";

    private SearchTabFilter() {
    }

    /** Hook entry point: filters the search results tab list and returns its elements as an array. */
    public static Object[] filterToArray(List<?> tabs) {
        if (tabs == null || tabs.isEmpty()) return new Object[0];

        try {
            if (!SettingsRegistry.isLoaded()) {
                SettingsRegistry.load();
            }
            Set<String> hiddenTabs =
                    SettingsRegistry.getStringSetOrDefault(SETTING_ID, Collections.emptySet());
            return filterToArray(tabs, hiddenTabs, SearchTabFilter::getSearchTypeName);
        } catch (Exception exception) {
            NewXLogger.printException(() -> "Failed to customize NewX search tabs", exception);
            return tabs.toArray();
        }
    }

    /** Package-private so tests can exercise tab filtering without the app or settings store. */
    static Object[] filterToArray(
            List<?> tabs,
            Set<String> hiddenTabs,
            Function<Object, String> searchTypeNameOf
    ) {
        if (tabs == null || tabs.isEmpty()) return new Object[0];
        if (hiddenTabs == null || hiddenTabs.isEmpty()) return tabs.toArray();

        List<Object> filtered = new ArrayList<>(tabs.size());
        for (Object tab : tabs) {
            String searchTypeName = tab == null ? null : searchTypeNameOf.apply(tab);
            if (searchTypeName != null && hiddenTabs.contains(searchTypeName)) {
                continue;
            }
            filtered.add(tab);
        }

        if (filtered.isEmpty()) {
            // Hiding every available tab would crash or blank the search pager; keep the first tab.
            filtered.add(tabs.get(0));
        }
        return filtered.toArray();
    }

    /**
     * Returns the {@code SearchType} enum constant name for one {@code SearchTab} item. The
     * placeholder body is replaced at patch time with the resolved field read, avoiding reflection.
     */
    private static String getSearchTypeName(Object tab) {
        return null;
    }
}
