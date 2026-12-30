package org.siloserver.silo.common.di

import android.os.SystemClock
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import org.siloserver.silo.common.companion.CatchMeUpViewModel
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.companion.WatchCompanionRepository

/** Watch Companion wiring shared by the phone and TV apps. */
val watchCompanionModule = module {
    single {
        WatchCompanionRepository(
            api = get(),
            appLanguage = { LocaleFormat.interfaceLocale().toLanguageTag() },
            nowMs = SystemClock::elapsedRealtime,
        )
    }
    viewModel { CatchMeUpViewModel(get(), get()) }
}
