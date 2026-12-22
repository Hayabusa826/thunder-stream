package com.thunderstream.app

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.thunderstream.app.engine.LinkParser
import com.thunderstream.app.ui.DownloadsScreen
import com.thunderstream.app.ui.PlayerScreen
import com.thunderstream.app.ui.SettingsScreen
import com.thunderstream.app.ui.theme.ThunderStreamTheme

class MainActivity : ComponentActivity() {

    private var pendingExternalUri by mutableStateOf<String?>(null)
    private var pendingExternalTorrentUri by mutableStateOf<Uri?>(null)

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* User decision handled silently */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        extractExternalLink(intent)

        val app = application as ThunderStreamApp

        setContent {
            ThunderStreamTheme {
                val navController = rememberNavController()

                NavHost(navController = navController, startDestination = "downloads") {
                    composable("downloads") {
                        DownloadsScreen(
                            coordinator = app.downloadCoordinator,
                            pendingExternalUri = pendingExternalUri,
                            onExternalUriConsumed = { pendingExternalUri = null },
                            pendingExternalTorrentUri = pendingExternalTorrentUri,
                            onExternalTorrentConsumed = { pendingExternalTorrentUri = null },
                            onOpenPlayer = { taskId, fileIndex ->
                                navController.navigate("player/$taskId/$fileIndex")
                            },
                            onOpenSettings = {
                                navController.navigate("settings")
                            }
                        )
                    }

                    composable(
                        route = "player/{taskId}/{fileIndex}",
                        arguments = listOf(
                            navArgument("taskId") { type = NavType.StringType },
                            navArgument("fileIndex") { type = NavType.IntType }
                        )
                    ) { entry ->
                        val taskId = entry.arguments?.getString("taskId").orEmpty()
                        val fileIndex = entry.arguments?.getInt("fileIndex") ?: 0
                        PlayerScreen(
                            taskId = taskId,
                            fileIndex = fileIndex,
                            coordinator = app.downloadCoordinator,
                            subtitleRepository = app.subtitleSearchRepository,
                            settingsRepository = app.settingsRepository,
                            onBack = { navController.popBackStack() }
                        )
                    }

                    composable("settings") {
                        SettingsScreen(
                            settingsRepository = app.settingsRepository,
                            downloadPath = app.downloadCoordinator.rootDownloadDir.absolutePath,
                            onBack = { navController.popBackStack() }
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        extractExternalLink(intent)
    }

    private fun extractExternalLink(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val uri = intent.data ?: return
                val scheme = uri.scheme?.lowercase().orEmpty()
                if (scheme == "content" || scheme == "file") {
                    pendingExternalTorrentUri = uri
                } else {
                    val dataStr = intent.dataString
                    if (!dataStr.isNullOrBlank()) {
                        pendingExternalUri = dataStr
                    }
                }
            }

            Intent.ACTION_SEND -> {
                val streamUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (streamUri != null) {
                    pendingExternalTorrentUri = streamUri
                    return
                }
                val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                val extracted = LinkParser.extractFirstLink(sharedText)
                if (!extracted.isNullOrBlank()) {
                    pendingExternalUri = extracted
                }
            }
        }
    }
}
