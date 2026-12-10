package app.crimera.patches.newx.misc.background

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReduceBackgroundActivityPatchTest {
    @Test
    fun `includes all three component groups when all options are enabled`() {
        val components =
            buildDisabledBackgroundComponents(
                disableWorkManager = true,
                disableWidgets = true,
                disableCastNfc = true,
            )

        assertEquals(13, components.size)
        assertTrue("androidx.work.impl.background.systemjob.SystemJobService" in components)
        assertTrue("androidx.work.impl.foreground.SystemForegroundService" in components)
        assertTrue("androidx.work.impl.background.systemalarm.RescheduleReceiver" in components)
        assertTrue("androidx.work.impl.diagnostics.DiagnosticsReceiver" in components)
        assertTrue("com.x.widget.impl.news.NewsWidgetSmallReceiver" in components)
        assertTrue("com.x.widget.impl.search.SearchWidgetReceiver" in components)
        assertTrue("androidx.glance.appwidget.GlanceRemoteViewsService" in components)
        assertTrue("com.google.android.gms.cast.framework.ReconnectionService" in components)
        assertTrue("com.google.android.gms.cast.framework.media.MediaIntentReceiver" in components)
        assertTrue("androidx.mediarouter.media.MediaTransferReceiver" in components)
        assertTrue("com.x.share.impl.nfc.ProfileTagApduService" in components)
    }

    @Test
    fun `honors each boolean option independently and excludes upgrade and push components`() {
        assertEquals(
            WORK_MANAGER_COMPONENTS,
            buildDisabledBackgroundComponents(disableWorkManager = true, disableWidgets = false, disableCastNfc = false),
        )
        assertEquals(
            WIDGET_COMPONENTS,
            buildDisabledBackgroundComponents(disableWorkManager = false, disableWidgets = true, disableCastNfc = false),
        )
        assertEquals(
            CAST_NFC_COMPONENTS,
            buildDisabledBackgroundComponents(disableWorkManager = false, disableWidgets = false, disableCastNfc = true),
        )
        assertTrue(
            buildDisabledBackgroundComponents(disableWorkManager = false, disableWidgets = false, disableCastNfc = false)
                .isEmpty(),
        )

        val all = buildDisabledBackgroundComponents(disableWorkManager = true, disableWidgets = true, disableCastNfc = true)
        assertFalse("com.x.appupgrade.XAppUpgradeReceiver" in all)
        assertFalse("com.x.android.ComponentStateRepairReceiver" in all)
        assertFalse("com.google.firebase.messaging.FirebaseMessagingService" in all)
    }

    @Test
    fun `patch metadata matches upstream opt-in default and exposes all three options`() {
        assertEquals("NewX: Reduce background activity", newXReduceBackgroundActivityPatch.name)
        assertFalse(newXReduceBackgroundActivityPatch.default)
        assertEquals(
            setOf("disableWorkManager", "disableWidgets", "disableCastNfc"),
            newXReduceBackgroundActivityPatch.options.keys,
        )
    }
}
