package com.picpocket.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.navigation.compose.rememberNavController
import com.picpocket.app.data.workflow.FolderAccessFixIntent
import com.picpocket.app.data.workflow.FolderAccessRepairBus
import com.picpocket.app.drive.BiometricGate
import com.picpocket.app.ui.components.FolderAccessRepairHost
import com.picpocket.app.ui.navigation.PicPocketNavGraph
import com.picpocket.app.ui.navigation.Routes
import com.picpocket.app.ui.theme.PicPocketTheme
import com.picpocket.app.ui.theme.ThemeManager
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    @Inject lateinit var themeManager: ThemeManager
    @Inject lateinit var biometricGate: BiometricGate
    @Inject lateinit var folderAccessRepairBus: FolderAccessRepairBus

    private var authenticated by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        if (biometricGate.isRequired()) {
            biometricGate.authenticate(
                activity = this,
                onSuccess = { authenticated = true },
                onFallback = { authenticated = true },
            )
        } else {
            authenticated = true
        }

        // A notification tap can carry a folder repair. On recreation, only a
        // still-pending request comes back from saved state, so a completed one
        // is not reopened.
        val repair = if (savedInstanceState == null) {
            FolderAccessFixIntent.read(intent)
        } else {
            FolderAccessFixIntent.read(savedInstanceState)
        }
        repair?.let(folderAccessRepairBus::request)

        setContent {
            PicPocketTheme(themeManager = themeManager) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    if (authenticated) {
                        NotificationPermissionRequest()
                        val navController = rememberNavController()
                        PicPocketNavGraph(navController = navController)
                        FolderAccessRepairHost(
                            authenticated = authenticated,
                            onOpenWorkflows = {
                                val route = navController.currentDestination?.route
                                if (route == null || !route.startsWith("workflows")) {
                                    navController.navigate(Routes.workflows())
                                }
                            },
                        )
                    } else {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                "Authenticating...",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        FolderAccessFixIntent.read(intent)?.let(folderAccessRepairBus::request)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        folderAccessRepairBus.requests.value?.let { FolderAccessFixIntent.save(outState, it) }
        super.onSaveInstanceState(outState)
    }
}

/** Asks once for notification permission so workflow failures can be reported. */
@Composable
private fun NotificationPermissionRequest() {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
