package org.siloserver.silo.tv.ui.screens.settings

import org.siloserver.silo.tv.ui.util.isHiddenOnTv
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.siloserver.silo.model.personal.UserLibrary
import org.siloserver.silo.model.section.ProfileSectionSetting
import org.siloserver.silo.tv.ui.util.isTvHiddenMediaType

/** Mixed rows still have TV cards. A generated book row belongs only on a reader. */
internal fun tvHomeRowFilter(libraries: List<UserLibrary>): (ProfileSectionSetting) -> Boolean {
    val byId = libraries.associateBy { it.id }
    return eligible@{ row ->
        val config = row.config ?: return@eligible true
        val scope = (config["media_scope"] as? JsonPrimitive)?.content
        if (isTvHiddenMediaType(scope)) return@eligible false
        val ids = buildList {
            (config["filter_library_id"] as? JsonPrimitive)?.intOrNull?.let { add(it) }
            (config["generated_library_id"] as? JsonPrimitive)?.intOrNull?.let { add(it) }
            (config["filter_library_ids"] as? JsonArray)?.forEach { (it as? JsonPrimitive)?.intOrNull?.let { id -> add(id) } }
        }
        ids.isEmpty() || ids.any { byId[it]?.isHiddenOnTv != true }
    }
}
