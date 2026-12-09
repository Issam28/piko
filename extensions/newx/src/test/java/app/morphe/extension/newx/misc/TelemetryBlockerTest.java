package app.morphe.extension.newx.misc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

public final class TelemetryBlockerTest {
    @Test
    public void defaultsToBlockingBeforeApplicationContextIsReady() {
        AtomicInteger loads = new AtomicInteger();
        AtomicInteger reads = new AtomicInteger();

        boolean enabled = TelemetryBlocker.resolveEnabled(
                false,
                false,
                loads::incrementAndGet,
                () -> {
                    reads.incrementAndGet();
                    return false;
                }
        );

        assertTrue(enabled);
        assertEquals(0, loads.get());
        assertEquals(0, reads.get());
    }

    @Test
    public void loadsRegistryAndHonorsUserToggleOnceContextIsAvailable() {
        AtomicInteger loads = new AtomicInteger();

        boolean enabled = TelemetryBlocker.resolveEnabled(
                false,
                true,
                loads::incrementAndGet,
                () -> false
        );

        assertFalse(enabled);
        assertEquals(1, loads.get());
    }

    @Test
    public void skipsReloadWhenRegistryIsAlreadyLoaded() {
        AtomicInteger loads = new AtomicInteger();

        assertTrue(TelemetryBlocker.resolveEnabled(true, false, loads::incrementAndGet, () -> true));
        assertFalse(TelemetryBlocker.resolveEnabled(true, true, loads::incrementAndGet, () -> false));
        assertEquals(0, loads.get());
    }

    @Test
    public void failsSafeToBlockingWhenRegistryThrows() {
        boolean enabled = TelemetryBlocker.resolveEnabled(
                false,
                true,
                () -> {
                    throw new IllegalStateException("registry unavailable");
                },
                () -> false
        );

        assertTrue(enabled);
    }

    @Test
    public void isEnabledReturnsTrueWithoutTouchingContextBeforeMarkContextReady() {
        TelemetryBlocker.setContextReadyForTest(false);
        try {
            assertTrue(TelemetryBlocker.isEnabled());
        } finally {
            TelemetryBlocker.setContextReadyForTest(false);
        }
    }
}
