package app.crimera.patches.newx.timeline

import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.newx.settings.newXSettings
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.settings.settingStrings
import app.crimera.patches.settings.toggle
import app.morphe.patcher.patch.patch

@Suppress("unused")
val newXHidePostsForYouPatch =
    patch(
        name = "NewX: Hide Posts for you",
        description = "Hides the \"Posts for you\" section on the NewX Explore page.",
    ) {
        unsupportedOnMount()
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")
        dependsOn(newXExploreTimelineModelAdapterPatch, newXTimelineFilterPatch)

        newXSettings {
            category(Categories.CONTENT) {
                toggle(
                    id = "newx.explore.hide_posts_for_you",
                    strings = settingStrings("piko_newx_hide_posts_for_you"),
                    order = 470,
                    defaultValue = true,
                )
            }
        }
    }
