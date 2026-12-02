package app.crimera.patches.newx.timeline

import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.newx.settings.newXSettings
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.settings.settingStrings
import app.crimera.patches.settings.toggle
import app.morphe.patcher.patch.patch

@Suppress("unused")
val newXHideTodaysNewsPatch =
    patch(
        name = "NewX: Hide Today's news",
        description = "Hides the \"Today's News\" section on the NewX Explore page.",
    ) {
        unsupportedOnMount()
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")
        dependsOn(newXExploreTimelineModelAdapterPatch, newXTimelineFilterPatch)

        newXSettings {
            category(Categories.CONTENT) {
                toggle(
                    id = "newx.explore.hide_todays_news",
                    strings = settingStrings("piko_newx_hide_todays_news"),
                    order = 460,
                    defaultValue = true,
                )
            }
        }
    }
