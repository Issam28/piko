package app.morphe.extension.newx.misc;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

public final class SearchTabFilterTest {
    @Test
    public void filterToArrayHidesSelectedTabsAndPreservesOrder() {
        List<String> tabs = Arrays.asList("Top", "Latest", "People", "Media", "Lists");

        Object[] result = SearchTabFilter.filterToArray(
                tabs,
                Set.of("Top", "Lists"),
                Object::toString
        );

        assertArrayEquals(new Object[]{"Latest", "People", "Media"}, result);
    }

    @Test
    public void filterToArrayPreservesFirstTabWhenAllTabsAreHidden() {
        List<String> tabs = Arrays.asList("Top", "Latest", "People");

        Object[] result = SearchTabFilter.filterToArray(
                tabs,
                Set.of("Top", "Latest", "People"),
                Object::toString
        );

        assertArrayEquals(new Object[]{"Top"}, result);
    }

    @Test
    public void filterToArrayKeepsUnknownTabItems() {
        List<String> tabs = Arrays.asList("Top", "UnknownFutureTab", "Lists");

        Object[] result = SearchTabFilter.filterToArray(
                tabs,
                Set.of("Top", "Lists"),
                item -> "UnknownFutureTab".equals(item) ? null : item.toString()
        );

        assertArrayEquals(new Object[]{"UnknownFutureTab"}, result);
    }

    @Test
    public void filterToArrayReturnsAllElementsWhenNothingIsHidden() {
        List<String> tabs = Arrays.asList("Top", "Latest");

        Object[] result = SearchTabFilter.filterToArray(
                tabs,
                Collections.emptySet(),
                Object::toString
        );

        assertArrayEquals(new Object[]{"Top", "Latest"}, result);
    }

    @Test
    public void filterToArrayHandlesNullAndEmptyInput() {
        assertEquals(0, SearchTabFilter.filterToArray(null, Set.of("Top"), Object::toString).length);
        assertEquals(0, SearchTabFilter.filterToArray(Collections.emptyList(), Set.of("Top"), Object::toString).length);
    }
}
