package org.siloserver.silo.common.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.isActive
import org.siloserver.silo.model.navigation.isAudiobookLikeLibraryType
import org.siloserver.silo.model.personal.UserLibrary
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.port.canServeCache

data class SectionLibraries(
    val items: List<UserLibrary> = emptyList(),
    val failed: Boolean = false,
    /** Whether the server has listed the libraries yet. Until then an empty list says nothing about them. */
    val loaded: Boolean = false,
)

/** Call inside the viewer's composition so a profile change also drops the fallback list. */
@Composable
fun rememberSectionLibraries(showAudiobooks: Boolean, refresh: Int, personalData: PersonalDataRepository): SectionLibraries {
    val hiddenRevision by personalData.hiddenLibrariesRevision.collectAsState()
    var libraries by remember { mutableStateOf(SectionLibraries()) }
    LaunchedEffect(refresh, hiddenRevision, showAudiobooks) {
        val result = personalData.recheckUserLibraries(libraries.items.mapTo(mutableSetOf()) { it.id })
        if (!isActive) return@LaunchedEffect
        val items = when {
            result is ApiResult.Success -> result.data
            result.canServeCache() -> personalData.withoutHidden(libraries.items)
            else -> emptyList()
        }.filterNot { !showAudiobooks && isAudiobookLikeLibraryType(it.type) }.sortedBy { it.sortOrder }
        libraries = SectionLibraries(
            items,
            failed = result !is ApiResult.Success,
            loaded = libraries.loaded || result is ApiResult.Success,
        )
    }
    return libraries
}
