/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 * Ported from kveld9/kveld-extra-morphe-patches (TwitterBackgroundSlimmerPatch.kt), GPLv3.
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.newx.misc.background

import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.booleanOption
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceXml

private val COMPONENT_TAGS = listOf("activity", "provider", "service", "receiver")

// Evaluated and excluded upstream: com.x.appupgrade.XAppUpgradeReceiver (MY_PACKAGE_REPLACED only)
// and com.x.android.ComponentStateRepairReceiver (MY_PACKAGE_REPLACED+BOOT_COMPLETED)
// to prevent post-update migration and component repair failures.
internal val WORK_MANAGER_COMPONENTS =
    setOf(
        "androidx.work.impl.background.systemjob.SystemJobService",
        "androidx.work.impl.foreground.SystemForegroundService",
        "androidx.work.impl.background.systemalarm.RescheduleReceiver",
        "androidx.work.impl.diagnostics.DiagnosticsReceiver",
    )

internal val WIDGET_COMPONENTS =
    setOf(
        "com.x.widget.impl.news.NewsWidgetSmallReceiver",
        "com.x.widget.impl.news.NewsWidgetMediumReceiver",
        "com.x.widget.impl.news.NewsWidgetLargeReceiver",
        "com.x.widget.impl.search.SearchWidgetReceiver",
        "androidx.glance.appwidget.GlanceRemoteViewsService",
    )

internal val CAST_NFC_COMPONENTS =
    setOf(
        "com.google.android.gms.cast.framework.ReconnectionService",
        "com.google.android.gms.cast.framework.media.MediaIntentReceiver",
        "androidx.mediarouter.media.MediaTransferReceiver",
        "com.x.share.impl.nfc.ProfileTagApduService",
    )

internal fun buildDisabledBackgroundComponents(
    disableWorkManager: Boolean,
    disableWidgets: Boolean,
    disableCastNfc: Boolean,
): Set<String> =
    buildSet {
        if (disableWorkManager) addAll(WORK_MANAGER_COMPONENTS)
        if (disableWidgets) addAll(WIDGET_COMPONENTS)
        if (disableCastNfc) addAll(CAST_NFC_COMPONENTS)
    }

@Suppress("unused")
val newXReduceBackgroundActivityPatch =
    patch(
        name = "NewX: Reduce background activity",
        description =
            "Disables background periodic jobs, home screen widgets, and companion services " +
                "to reduce resource usage.",
        default = false,
    ) {
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")

        val disableWorkManager by booleanOption(
            key = "disableWorkManager",
            default = true,
            title = "Disable WorkManager and Boot Receivers",
            description = "Disables background WorkManager periodic job services and reschedule receivers.",
        )

        val disableWidgets by booleanOption(
            key = "disableWidgets",
            default = true,
            title = "Disable Home Screen Widgets",
            description = "Disables news and search widget receivers and Glance remote views service.",
        )

        val disableCastNfc by booleanOption(
            key = "disableCastNfc",
            default = true,
            title = "Disable Cast and NFC Companion Services",
            description =
                "Disables Google Cast reconnection service, media router receivers, " +
                    "and NFC profile tag APDU service.",
        )

        finalize {
            val targets =
                buildDisabledBackgroundComponents(
                    disableWorkManager = disableWorkManager ?: true,
                    disableWidgets = disableWidgets ?: true,
                    disableCastNfc = disableCastNfc ?: true,
                )
            if (targets.isEmpty()) return@finalize

            resourceXml("AndroidManifest.xml").use { manifest ->
                val application =
                    requireExactlyOne(
                        "AndroidManifest application element",
                        manifest.elements("application").toList(),
                    )
                var disabledCount = 0
                COMPONENT_TAGS.forEach { tag ->
                    application.elements(tag).forEach { component ->
                        val name = component.attribute("android:name")?.trim().orEmpty()
                        if (name in targets) {
                            component.setAttribute("android:enabled", "false")
                            component.setAttribute("android:exported", "false")
                            disabledCount++
                        }
                    }
                }
                if (disabledCount == 0) {
                    throw PatchException(
                        "NewX: Reduce background activity matched 0 components in AndroidManifest.xml.",
                    )
                }
            }
        }
    }
