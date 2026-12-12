package org.siloserver.silo.common.ui.components

import androidx.annotation.StringRes
import org.siloserver.silo.common.R

data class FarmAvatar(val id: String, @StringRes val label: Int) {
    val ref = "preset:farm-$id"
    val path = "/profile-avatars/farm-$id.png"
}

data class FarmCategory(@StringRes val label: Int, val presets: List<FarmAvatar>)

object FarmAvatars {
    val categories = listOf(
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
    )
    val byRef = categories.flatMap { it.presets }.associateBy { it.ref }

    fun categoryFor(ref: String?): FarmCategory =
        categories.firstOrNull { group -> group.presets.any { it.ref == ref } } ?: categories.first()
}
