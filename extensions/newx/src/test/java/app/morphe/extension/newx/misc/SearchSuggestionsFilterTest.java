package app.morphe.extension.newx.misc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

public final class SearchSuggestionsFilterTest {
    @Test
    public void filterTypeaheadsHidesSelectedCategoriesAndKeepsUnknown() {
        List<FakeTypeahead> items = Arrays.asList(
                new FakeTypeahead("User", "@alice"),
                new FakeTypeahead("Suggestion", "kotlin"),
                new FakeTypeahead("Cashtag", "$NVDA"),
                new FakeTypeahead(null, "future-item")
        );

        List<?> result = SearchSuggestionsFilter.filterTypeaheads(
                items,
                Set.of(SearchSuggestionsFilter.CATEGORY_USER, SearchSuggestionsFilter.CATEGORY_CASHTAG),
                item -> ((FakeTypeahead) item).category
        );

        assertEquals(2, result.size());
        assertSame(items.get(1), result.get(0));
        assertSame(items.get(3), result.get(1));
    }

    @Test
    public void filterTypeaheadsReturnsOriginalListReferenceWhenUnchanged() {
        List<FakeTypeahead> items = Arrays.asList(
                new FakeTypeahead("User", "@alice"),
                new FakeTypeahead("Suggestion", "android")
        );

        List<?> unchangedEmpty = SearchSuggestionsFilter.filterTypeaheads(
                items,
                Collections.emptySet(),
                item -> ((FakeTypeahead) item).category
        );
        List<?> unchangedOther = SearchSuggestionsFilter.filterTypeaheads(
                items,
                Set.of(SearchSuggestionsFilter.CATEGORY_CASHTAG),
                item -> ((FakeTypeahead) item).category
        );

        assertSame(items, unchangedEmpty);
        assertSame(items, unchangedOther);
    }

    @Test
    public void filterTypeaheadsCanHideAllKnownSuggestions() {
        List<FakeTypeahead> items = Arrays.asList(
                new FakeTypeahead("User", "@alice"),
                new FakeTypeahead("Suggestion", "news")
        );

        List<?> result = SearchSuggestionsFilter.filterTypeaheads(
                items,
                Set.of(SearchSuggestionsFilter.CATEGORY_USER, SearchSuggestionsFilter.CATEGORY_SUGGESTION),
                item -> ((FakeTypeahead) item).category
        );

        assertTrue(result.isEmpty());
    }

    @Test
    public void filterRecentSearchesClearsOnlyHiddenSections() {
        FakeRecentData original = new FakeRecentData(
                Arrays.asList("user1", "user2"),
                Arrays.asList("query1", "query2")
        );

        FakeRecentData noUsers = (FakeRecentData) SearchSuggestionsFilter.filterRecentSearches(
                original,
                Set.of(SearchSuggestionsFilter.CATEGORY_RECENT_USERS),
                data -> ((FakeRecentData) data).users,
                data -> ((FakeRecentData) data).queries,
                FakeRecentData::new
        );
        assertNotSame(original, noUsers);
        assertTrue(noUsers.users.isEmpty());
        assertSame(original.queries, noUsers.queries);

        FakeRecentData noQueries = (FakeRecentData) SearchSuggestionsFilter.filterRecentSearches(
                original,
                Set.of(SearchSuggestionsFilter.CATEGORY_RECENT_QUERIES),
                data -> ((FakeRecentData) data).users,
                data -> ((FakeRecentData) data).queries,
                FakeRecentData::new
        );
        assertNotSame(original, noQueries);
        assertSame(original.users, noQueries.users);
        assertTrue(noQueries.queries.isEmpty());

        FakeRecentData neither = (FakeRecentData) SearchSuggestionsFilter.filterRecentSearches(
                original,
                Set.of(SearchSuggestionsFilter.CATEGORY_RECENT_USERS, SearchSuggestionsFilter.CATEGORY_RECENT_QUERIES),
                data -> ((FakeRecentData) data).users,
                data -> ((FakeRecentData) data).queries,
                FakeRecentData::new
        );
        assertTrue(neither.users.isEmpty());
        assertTrue(neither.queries.isEmpty());
    }

    @Test
    public void filterRecentSearchesReturnsSameInstanceWhenAlreadyEmptyOrNotHidden() {
        FakeRecentData empty = new FakeRecentData(Collections.emptyList(), Collections.emptyList());
        FakeRecentData populated = new FakeRecentData(List.of("u1"), List.of("q1"));

        assertSame(empty, SearchSuggestionsFilter.filterRecentSearches(
                empty,
                Set.of(SearchSuggestionsFilter.CATEGORY_RECENT_USERS, SearchSuggestionsFilter.CATEGORY_RECENT_QUERIES),
                data -> ((FakeRecentData) data).users,
                data -> ((FakeRecentData) data).queries,
                FakeRecentData::new
        ));
        assertSame(populated, SearchSuggestionsFilter.filterRecentSearches(
                populated,
                Set.of(SearchSuggestionsFilter.CATEGORY_USER),
                data -> ((FakeRecentData) data).users,
                data -> ((FakeRecentData) data).queries,
                FakeRecentData::new
        ));
        assertNull(SearchSuggestionsFilter.filterRecentSearches(
                null,
                Set.of(SearchSuggestionsFilter.CATEGORY_RECENT_USERS),
                data -> Collections.emptyList(),
                data -> Collections.emptyList(),
                FakeRecentData::new
        ));
    }

    private static final class FakeTypeahead {
        final String category;
        final String label;

        FakeTypeahead(String category, String label) {
            this.category = category;
            this.label = label;
        }
    }

    private static final class FakeRecentData {
        final List<?> users;
        final List<?> queries;

        FakeRecentData(List<?> users, List<?> queries) {
            this.users = users;
            this.queries = queries;
        }
    }
}
