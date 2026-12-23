package org.siloserver.silo.android.ui.screens.settings

import android.view.ContextThemeWrapper
import android.view.ViewGroup
import android.widget.NumberPicker
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import org.siloserver.silo.common.R
import org.siloserver.silo.common.downloads.DownloadStorageLimit
import org.siloserver.silo.common.i18n.currentFormatLocale
import java.text.NumberFormat

@Composable
internal fun DownloadLimitRow() {
    val context = LocalContext.current
    val strings = LocalResources.current
    val store = remember(context) { DownloadStorageLimit(context) }
    var saved by remember(store) { mutableIntStateOf(store.gigabytes) }
    var showing by rememberSaveable { mutableStateOf(false) }
    var pending by rememberSaveable { mutableIntStateOf(0) }
    val title = stringResource(R.string.downloads_device_storageLimit)
    val unlimited = stringResource(R.string.downloads_device_storageUnlimited)
    val locale = currentFormatLocale()
    val format = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    fun label(gb: Int) = if (gb == 0) unlimited else strings.getString(R.string.detail_sizeGb, format.format(gb))
    SettingsNavigationRow(
        label = title,
        value = label(saved),
        onClick = { pending = saved; showing = true },
        showDivider = false,
    )
    if (!showing) return
    AlertDialog(
        onDismissRequest = { showing = false },
        title = { Text(title) },
        text = {
            AndroidView(
                modifier = Modifier.fillMaxWidth(),
                factory = { viewContext ->
                    NumberPicker(ContextThemeWrapper(viewContext, android.R.style.Theme_Material)).apply {
                        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                        minValue = 0
                        maxValue = 200
                        displayedValues = Array(201) { label(it * 5) }
                        wrapSelectorWheel = false
                        value = pending / 5
                        setOnValueChangedListener { _, _, index -> pending = index * 5 }
                    }
                },
            )
        },
        dismissButton = {
            TextButton(onClick = { showing = false }) { Text(stringResource(R.string.common_cancel)) }
        },
        confirmButton = {
            TextButton(onClick = {
                store.gigabytes = pending
                saved = pending
                showing = false
            }) { Text(stringResource(R.string.common_done)) }
        },
    )
}
