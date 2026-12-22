package com.thunderstream.app

import android.app.Application
import com.thunderstream.app.data.AppDatabase
import com.thunderstream.app.data.SettingsRepository
import com.thunderstream.app.engine.DownloadCoordinator
import com.thunderstream.app.subtitle.SubtitleSearchRepository

class ThunderStreamApp : Application() {

    lateinit var database: AppDatabase
        private set

    lateinit var settingsRepository: SettingsRepository
        private set

    lateinit var downloadCoordinator: DownloadCoordinator
        private set

    lateinit var subtitleSearchRepository: SubtitleSearchRepository
        private set

    override fun onCreate() {
        super.onCreate()
        database = AppDatabase.getInstance(this)
        settingsRepository = SettingsRepository(this)
        downloadCoordinator = DownloadCoordinator(
            context = this,
            dao = database.downloadTaskDao(),
            settingsRepository = settingsRepository
        )
        subtitleSearchRepository = SubtitleSearchRepository()
    }
}
