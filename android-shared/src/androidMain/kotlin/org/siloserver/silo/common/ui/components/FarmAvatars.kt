package org.siloserver.silo.common.ui.components

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import org.koin.core.context.GlobalContext
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.uiText
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.network.getOrNull

data class FarmAvatar(val id: String, val label: UiText) {
    constructor(name: String, @StringRes label: Int) : this("farm-$name", uiText(label))

    val ref = "preset:$id"
}

data class FarmCategory(val label: UiText, val presets: List<FarmAvatar>) {
    constructor(@StringRes label: Int, presets: List<FarmAvatar>) : this(uiText(label), presets)
}

class FarmAvatars internal constructor(val categories: List<FarmCategory>) {
    fun categoryFor(ref: String?): FarmCategory =
        categories.firstOrNull { group -> group.presets.any { it.ref == ref } } ?: categories.first()
}

/** Only composed on a farm-capable server. Older ones have the images but no catalog endpoint. */
@Composable
fun rememberFarmAvatars(): FarmAvatars? {
    val server = rememberProfileServerUrl()
    val locale = LocalConfiguration.current.locales[0].toLanguageTag()
    var avatars by remember(server, locale) { mutableStateOf<FarmAvatars?>(null) }
    LaunchedEffect(server, locale) {
        val api = GlobalContext.get().get<ProfileApi>()
        val categories = api.avatarCatalog(locale).getOrNull().orEmpty()
        avatars = if (categories.isEmpty()) bundledFarmAvatars else FarmAvatars(
            categories.map { category ->
                FarmCategory(
                    UiText.Raw(category.label),
                    category.presets.map { FarmAvatar(it.id, UiText.Raw(it.label)) },
                )
            },
        )
    }
    return avatars
}

private val bundledFarmAvatars = FarmAvatars(
    listOf(
        FarmCategory(
            R.string.profiles_farm_animals,
            listOf(
                FarmAvatar("cow", R.string.profiles_farm_cow),
                FarmAvatar("hen", R.string.profiles_farm_hen),
                FarmAvatar("pig", R.string.profiles_farm_pig),
                FarmAvatar("sheep", R.string.profiles_farm_sheep),
                FarmAvatar("horse", R.string.profiles_farm_horse),
                FarmAvatar("sheepdog", R.string.profiles_farm_sheepdog),
                FarmAvatar("cat", R.string.profiles_farm_cat),
                FarmAvatar("duck", R.string.profiles_farm_duck),
                FarmAvatar("goat", R.string.profiles_farm_goat),
                FarmAvatar("donkey", R.string.profiles_farm_donkey),
                FarmAvatar("rabbit", R.string.profiles_farm_rabbit),
                FarmAvatar("alpaca", R.string.profiles_farm_alpaca),
            ),
        ),
        FarmCategory(
            R.string.profiles_farm_farmers,
            listOf(
                FarmAvatar("bea", R.string.profiles_farm_bea),
                FarmAvatar("otis", R.string.profiles_farm_otis),
                FarmAvatar("june", R.string.profiles_farm_june),
                FarmAvatar("kit", R.string.profiles_farm_kit),
                FarmAvatar("dev", R.string.profiles_farm_dev),
                FarmAvatar("rosa", R.string.profiles_farm_rosa),
                FarmAvatar("max", R.string.profiles_farm_max),
                FarmAvatar("malik", R.string.profiles_farm_malik),
                FarmAvatar("hana", R.string.profiles_farm_hana),
                FarmAvatar("samir", R.string.profiles_farm_samir),
                FarmAvatar("lou", R.string.profiles_farm_lou),
                FarmAvatar("amina", R.string.profiles_farm_amina),
                FarmAvatar("tala", R.string.profiles_farm_tala),
                FarmAvatar("luis", R.string.profiles_farm_luis),
                FarmAvatar("mei", R.string.profiles_farm_mei),
                FarmAvatar("arun", R.string.profiles_farm_arun),
            ),
        ),
        FarmCategory(
            R.string.profiles_farm_harvest,
            listOf(
                FarmAvatar("corn", R.string.profiles_farm_corn),
                FarmAvatar("pumpkin", R.string.profiles_farm_pumpkin),
                FarmAvatar("apple", R.string.profiles_farm_apple),
                FarmAvatar("carrot", R.string.profiles_farm_carrot),
            ),
        ),
        FarmCategory(
            R.string.profiles_farm_buildings,
            listOf(
                FarmAvatar("barn", R.string.profiles_farm_barn),
                FarmAvatar("silo", R.string.profiles_farm_silo),
                FarmAvatar("windmill", R.string.profiles_farm_windmill),
                FarmAvatar("farmhouse", R.string.profiles_farm_farmhouse),
            ),
        ),
        FarmCategory(
            R.string.profiles_farm_machines,
            listOf(
                FarmAvatar("tractor", R.string.profiles_farm_tractor),
                FarmAvatar("harvester", R.string.profiles_farm_harvester),
                FarmAvatar("pickup", R.string.profiles_farm_pickup),
                FarmAvatar("loader", R.string.profiles_farm_loader),
            ),
        ),
    ),
)
