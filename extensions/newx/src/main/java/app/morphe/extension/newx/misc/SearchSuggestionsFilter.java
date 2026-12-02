package app.morphe.extension.newx.misc;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

import app.morphe.extension.crimera.settings.SettingsRegistry;
import app.morphe.extension.newx.settings.NewXLogger;

/**
 * Filters hidden suggestion categories from NewX's {@code SearchQueryState} without mutating
 * locally stored recent search history.
 */
public final class SearchSuggestionsFilter {
    static final String SETTING_ID = "newx.search.hidden_suggestions";
    static final String CATEGORY_USER = "User";
    static final String CATEGORY_SUGGESTION = "Suggestion";
    static final String CATEGORY_CASHTAG = "Cashtag";
    static final String CATEGORY_RECENT_USERS = "RecentUsers";
    static final String CATEGORY_RECENT_QUERIES = "RecentQueries";

    private SearchSuggestionsFilter() {
    }

    /** Hook entry point: filters live typeahead suggestions (users, topics/queries, cashtags). */
    public static List<?> filterTypeaheads(List<?> typeaheads) {
        if (typeaheads == null || typeaheads.isEmpty()) return typeaheads;

        try {
            Set<String> hiddenCategories = hiddenCategories();
            return filterTypeaheads(typeaheads, hiddenCategories, SearchSuggestionsFilter::classifyTypeahead);
        } catch (Exception exception) {
            NewXLogger.printException(() -> "Failed to customize NewX search typeahead suggestions", exception);
            return typeaheads;
        }
    }

    /** Hook entry point: filters recent search users and recent search queries in memory. */
    public static Object filterRecentSearches(Object recentSearchData) {
        if (recentSearchData == null) return null;

        try {
            Set<String> hiddenCategories = hiddenCategories();
            return filterRecentSearches(
                    recentSearchData,
                    hiddenCategories,
                    SearchSuggestionsFilter::getRecentUsers,
                    SearchSuggestionsFilter::getRecentQueries,
                    SearchSuggestionsFilter::createRecentSearchData
            );
        } catch (Exception exception) {
            NewXLogger.printException(() -> "Failed to customize NewX recent search suggestions", exception);
            return recentSearchData;
        }
    }

    /** Package-private so tests can drive typeahead classification without the app. */
    static List<?> filterTypeaheads(
            List<?> typeaheads,
            Set<String> hiddenCategories,
            Function<Object, String> classifier
    ) {
        if (typeaheads == null || typeaheads.isEmpty() ||
                hiddenCategories == null || hiddenCategories.isEmpty()) {
            return typeaheads;
        }

        List<Object> filtered = null;
        int index = 0;
        for (Object item : typeaheads) {
            String category = item == null ? null : classifier.apply(item);
            if (category != null && hiddenCategories.contains(category)) {
                if (filtered == null) {
                    filtered = new ArrayList<>(typeaheads.size());
                    filtered.addAll(typeaheads.subList(0, index));
                }
            } else if (filtered != null) {
                filtered.add(item);
            }
            index++;
        }
        return filtered == null ? typeaheads : filtered;
    }

    /** Package-private so tests can drive recent-search filtering without the app. */
    static Object filterRecentSearches(
            Object recentSearchData,
            Set<String> hiddenCategories,
            Function<Object, List<?>> usersGetter,
            Function<Object, List<?>> queriesGetter,
            BiFunction<List<?>, List<?>, Object> factory
    ) {
        if (recentSearchData == null || hiddenCategories == null || hiddenCategories.isEmpty()) {
            return recentSearchData;
        }

        boolean hideUsers = hiddenCategories.contains(CATEGORY_RECENT_USERS);
        boolean hideQueries = hiddenCategories.contains(CATEGORY_RECENT_QUERIES);
        if (!hideUsers && !hideQueries) return recentSearchData;

        List<?> users = usersGetter.apply(recentSearchData);
        List<?> queries = queriesGetter.apply(recentSearchData);
        if (users == null || queries == null) return recentSearchData;

        boolean clearUsers = hideUsers && !users.isEmpty();
        boolean clearQueries = hideQueries && !queries.isEmpty();
        if (!clearUsers && !clearQueries) return recentSearchData;

        Object filtered = factory.apply(
                clearUsers ? Collections.emptyList() : users,
                clearQueries ? Collections.emptyList() : queries
        );
        return filtered == null ? recentSearchData : filtered;
    }

    private static Set<String> hiddenCategories() {
        if (!SettingsRegistry.isLoaded()) {
            SettingsRegistry.load();
        }
        return SettingsRegistry.getStringSetOrDefault(SETTING_ID, Collections.emptySet());
    }

    private static String classifyTypeahead(Object item) {
        if (isUserTypeahead(item)) return CATEGORY_USER;
        if (isSuggestionTypeahead(item)) return CATEGORY_SUGGESTION;
        if (isCashtagTypeahead(item)) return CATEGORY_CASHTAG;
        return null;
    }

    /** Patch-replaced instance-of bridge for {@code SearchTypeahead.User}. */
    private static boolean isUserTypeahead(Object item) {
        return false;
    }

    /** Patch-replaced instance-of bridge for {@code SearchTypeahead.Suggestion}. */
    private static boolean isSuggestionTypeahead(Object item) {
        return false;
    }

    /** Patch-replaced instance-of bridge for {@code SearchTypeahead.Cashtag}. */
    private static boolean isCashtagTypeahead(Object item) {
        return false;
    }

    /** Patch-replaced field-read bridge for {@code RecentSearchData.users}. */
    private static List<?> getRecentUsers(Object recentSearchData) {
        return null;
    }

    /** Patch-replaced field-read bridge for {@code RecentSearchData.queries}. */
    private static List<?> getRecentQueries(Object recentSearchData) {
        return null;
    }

    /** Patch-replaced constructor bridge for {@code RecentSearchData(List, List)}. */
    private static Object createRecentSearchData(List<?> users, List<?> queries) {
        return null;
    }
}
