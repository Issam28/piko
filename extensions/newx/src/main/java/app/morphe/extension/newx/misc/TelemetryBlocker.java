package app.morphe.extension.newx.misc;

import java.util.function.BooleanSupplier;

import app.morphe.extension.crimera.settings.SettingsRegistry;
import app.morphe.extension.shared.Utils;

/**
 * Runtime gate for the NewX analytics and telemetry blocker patch.
 *
 * <p>Firebase and Measurement providers initialize during {@code ContentProvider.onCreate}, before
 * {@code XApplication.onCreate} sets the Morphe context and loads {@link SettingsRegistry}. When
 * queried before context initialization, this gate defaults to {@code true} (blocking telemetry) so
 * early startup telemetry cannot bypass the patch or fail on a null context.
 */
public final class TelemetryBlocker {
    static final String SETTING_ID = "newx.advanced.disable_analytics";
    private static final Runnable LOAD_REGISTRY = SettingsRegistry::load;
    private static final BooleanSupplier READ_SETTING =
            () -> SettingsRegistry.getBooleanOrDefault(SETTING_ID, true);
    private static volatile boolean contextReady;

    private TelemetryBlocker() {
    }

    /**
     * Called from {@code XApplication.onCreate} after {@link Utils#setContext} has run so early
     * provider hooks avoid querying {@link Utils#getContext()} while it is still unset.
     */
    public static void markContextReady() {
        contextReady = true;
    }

    static void setContextReadyForTest(boolean ready) {
        contextReady = ready;
    }

    public static boolean isEnabled() {
        if (!contextReady) {
            return true;
        }
        return resolveEnabled(
                SettingsRegistry.isLoaded(),
                Utils.getContext() != null,
                LOAD_REGISTRY,
                READ_SETTING
        );
    }

    static boolean resolveEnabled(
            boolean registryLoaded,
            boolean hasContext,
            Runnable loadRegistry,
            BooleanSupplier readSetting
    ) {
        try {
            if (!registryLoaded) {
                if (!hasContext) {
                    return true;
                }
                loadRegistry.run();
            }
            return readSetting.getAsBoolean();
        } catch (Exception ignored) {
            return true;
        }
    }
}
