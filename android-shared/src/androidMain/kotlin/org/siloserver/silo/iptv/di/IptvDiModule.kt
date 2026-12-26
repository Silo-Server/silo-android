package org.siloserver.silo.iptv.di

import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import org.siloserver.silo.iptv.AndroidIptvCredentialStore
import org.siloserver.silo.iptv.IptvCredentialStore
import org.siloserver.silo.iptv.db.IptvDatabase
import org.siloserver.silo.iptv.player.IptvPlayerController
import org.siloserver.silo.iptv.repository.IptvRepository
import org.siloserver.silo.iptv.store.IptvSettingsStore
import org.siloserver.silo.iptv.viewmodel.IptvGuideViewModel

/**
 * Isolated Koin DI module for Live TV / IPTV.
 * Wired into both `SiloTvApplication` and `SiloApplication` via a single `// IPTV-HOOK:` line.
 */
val iptvModule = module {
    single { IptvDatabase.create(androidContext()) }
    single<IptvCredentialStore> { AndroidIptvCredentialStore(androidContext()) }
    single { IptvSettingsStore(androidContext()) }
    single {
        IptvRepository(
            context = androidContext(),
            db = get(),
            credentialStore = get(),
            settingsStore = get(),
        )
    }
    single {
        IptvPlayerController(
            context = androidContext(),
            repository = get(),
        )
    }
    viewModel { IptvGuideViewModel(repository = get()) }
}
