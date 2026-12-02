package app.morphe.extension.newx.misc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

public final class ExploreTabFilterTest {
    private static final class FakeTab {
        final String id;
        final String scribeSection;

        FakeTab(String id, String scribeSection) {
            this.id = id;
            this.scribeSection = scribeSection;
        }
    }

    @Test
    public void filterTimelinesHidesByIdAndScribeSectionAndPreservesOrder() {
        FakeTab forYou = new FakeTab("for_you", "for_you");
        FakeTab trending = new FakeTab("opaque-trending-123", "trending");
        FakeTab news = new FakeTab("news", null);
        FakeTab sports = new FakeTab("SPORTS", "sports");
        FakeTab entertainment = new FakeTab("entertainment", "entertainment");
        List<FakeTab> tabs = Arrays.asList(forYou, trending, news, sports, entertainment);

        ArrayList<Object> result =
                ExploreTabFilter.filterTimelines(
                        tabs,
                        Set.of("trending", "sports"),
                        item -> ((FakeTab) item).id,
                        item -> ((FakeTab) item).scribeSection);

        assertEquals(Arrays.asList(forYou, news, entertainment), result);
    }

    @Test
    public void filterTimelinesMatchesCaseInsensitivelyAndIgnoresWhitespace() {
        FakeTab forYou = new FakeTab("For_You", null);
        FakeTab fun = new FakeTab("tab-99", "  FUN ");
        FakeTab news = new FakeTab("news", "news");

        ArrayList<Object> result =
                ExploreTabFilter.filterTimelines(
                        Arrays.asList(forYou, fun, news),
                        Set.of("for_you", "fun"),
                        item -> ((FakeTab) item).id,
                        item -> ((FakeTab) item).scribeSection);

        assertEquals(Collections.singletonList(news), result);
    }

    @Test
    public void filterTimelinesPreservesFirstTabWhenAllTabsAreHidden() {
        FakeTab forYou = new FakeTab("for_you", "for_you");
        FakeTab trending = new FakeTab("trending", "trending");
        FakeTab news = new FakeTab("news", "news");

        ArrayList<Object> result =
                ExploreTabFilter.filterTimelines(
                        Arrays.asList(forYou, trending, news),
                        Set.of("for_you", "trending", "news"),
                        item -> ((FakeTab) item).id,
                        item -> ((FakeTab) item).scribeSection);

        assertEquals(Collections.singletonList(forYou), result);
    }

    @Test
    public void filterTimelinesReturnsNullWhenSingleTabIsHidden() {
        FakeTab only = new FakeTab("for_you", "for_you");

        ArrayList<Object> result =
                ExploreTabFilter.filterTimelines(
                        Collections.singletonList(only),
                        Set.of("for_you"),
                        item -> ((FakeTab) item).id,
                        item -> ((FakeTab) item).scribeSection);

        assertNull(result);
    }

    @Test
    public void filterTimelinesReturnsNullWhenNothingMatchesOrHiddenSetIsEmpty() {
        FakeTab custom = new FakeTab("custom_future_tab", "custom_section");
        FakeTab news = new FakeTab("news", "news");
        List<FakeTab> tabs = Arrays.asList(custom, news);

        assertNull(
                ExploreTabFilter.filterTimelines(
                        tabs,
                        Collections.emptySet(),
                        item -> ((FakeTab) item).id,
                        item -> ((FakeTab) item).scribeSection));
        assertNull(
                ExploreTabFilter.filterTimelines(
                        tabs,
                        Set.of("sports", "fun"),
                        item -> ((FakeTab) item).id,
                        item -> ((FakeTab) item).scribeSection));
    }

    @Test
    public void filterTimelinesHandlesNullAndEmptyInputs() {
        assertNull(
                ExploreTabFilter.filterTimelines(
                        null,
                        Set.of("for_you"),
                        item -> ((FakeTab) item).id,
                        item -> ((FakeTab) item).scribeSection));
        assertNull(
                ExploreTabFilter.filterTimelines(
                        Collections.emptyList(),
                        Set.of("for_you"),
                        item -> ((FakeTab) item).id,
                        item -> ((FakeTab) item).scribeSection));
    }
}
