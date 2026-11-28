package com.example

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Waves
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.passive.model.PassiveViewMode
import com.example.passive.viewmodel.PassiveViewModel
import com.example.ui.screens.PassiveScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.PassiveReceiverTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            PassiveReceiverTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    PassiveReceiverApp()
                }
            }
        }
    }
}

@Composable
fun PassiveReceiverApp(viewModel: PassiveViewModel = viewModel()) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val bilingual = uiState.settings.bilingualUi

    var selectedTab by remember { mutableIntStateOf(0) }

    var hasAudio by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var hasCamera by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var hasLocation by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    var pendingAction by remember { mutableIntStateOf(0) } // 0 = start, 1 = calibrate, 2 = pinpoint

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        hasAudio = results[Manifest.permission.RECORD_AUDIO] == true || hasAudio
        hasCamera = results[Manifest.permission.CAMERA] == true || hasCamera
        hasLocation = results[Manifest.permission.ACCESS_FINE_LOCATION] == true || hasLocation
        val act = pendingAction
        pendingAction = 0
        if (hasAudio) {
            when (act) {
                1 -> viewModel.calibrateGroundBalance(hasAudio, hasLocation)
                2 -> viewModel.startOrStopPinpointScan(hasAudio, hasLocation)
                else -> viewModel.startScan(hasAudio, hasLocation)
            }
        } else {
            viewModel.onPermissionDeniedDiagnostic()
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.onAppForegroundResume()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(uiState.diagnosticToastEvent) {
        val event = uiState.diagnosticToastEvent ?: return@LaunchedEffect
        Toast.makeText(context, event.second, Toast.LENGTH_LONG).show()
    }

    val layoutDir = if (bilingual) LayoutDirection.Rtl else LayoutDirection.Ltr

    CompositionLocalProvider(LocalLayoutDirection provides layoutDir) {
        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            bottomBar = {
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surface,
                    windowInsets = WindowInsets.navigationBars
                ) {
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        icon = {
                            Icon(
                                imageVector = if (selectedTab == 0) Icons.Filled.Waves else Icons.Outlined.Waves,
                                contentDescription = if (bilingual) "گیرنده پسیو" else "Passive Radar"
                            )
                        },
                        label = { Text(if (bilingual) "گیرنده پسیو" else "Passive") },
                        modifier = Modifier.testTag("nav_passive")
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        icon = {
                            Icon(
                                imageVector = if (selectedTab == 1) Icons.Filled.Settings else Icons.Outlined.Settings,
                                contentDescription = if (bilingual) "تنظیمات" else "Settings"
                            )
                        },
                        label = { Text(if (bilingual) "تنظیمات" else "Settings") },
                        modifier = Modifier.testTag("nav_settings")
                    )
                }
            }
        ) { innerPadding ->
            Box(modifier = Modifier.padding(innerPadding)) {
                when (selectedTab) {
                    0 -> PassiveScreen(
                        uiState = uiState,
                        hasCameraPermission = hasCamera,
                        snapshotHolder = viewModel.thermalSnapshotHolder,
                        onToggleStartStop = {
                            if (uiState.isScanning) {
                                viewModel.stopScan()
                            } else if (hasAudio && hasCamera && hasLocation) {
                                viewModel.startScan(hasAudio, hasLocation)
                            } else {
                                pendingAction = 0
                                permissionLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.RECORD_AUDIO,
                                        Manifest.permission.CAMERA,
                                        Manifest.permission.ACCESS_FINE_LOCATION
                                    )
                                )
                            }
                        },
                        onCalibrate = {
                            if (hasAudio && hasCamera) {
                                viewModel.calibrateGroundBalance(hasAudio, hasLocation)
                            } else {
                                pendingAction = 1
                                permissionLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.RECORD_AUDIO,
                                        Manifest.permission.CAMERA,
                                        Manifest.permission.ACCESS_FINE_LOCATION
                                    )
                                )
                            }
                        },
                        onTogglePinpoint = {
                            if (hasAudio && hasCamera) {
                                viewModel.startOrStopPinpointScan(hasAudio, hasLocation)
                            } else {
                                pendingAction = 2
                                permissionLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.RECORD_AUDIO,
                                        Manifest.permission.CAMERA,
                                        Manifest.permission.ACCESS_FINE_LOCATION
                                    )
                                )
                            }
                        },
                        onStartPinpointWithGrid = { gridMeters ->
                            if (hasAudio && hasCamera) {
                                viewModel.startOrStopPinpointScan(
                                    hasAudioPermission = hasAudio,
                                    hasLocationPermission = hasLocation,
                                    gridSizeMeters = gridMeters
                                )
                            } else {
                                viewModel.setPinpointGridSizeMeters(gridMeters)
                                pendingAction = 2
                                permissionLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.RECORD_AUDIO,
                                        Manifest.permission.CAMERA,
                                        Manifest.permission.ACCESS_FINE_LOCATION
                                    )
                                )
                            }
                        },
                        onUpdateMetricGridSize = { gridMeters ->
                            viewModel.setPinpointGridSizeMeters(gridMeters)
                        },
                        onConfirmPendingLock = { viewModel.confirmPendingLock() },
                        onDiscardPendingLock = { viewModel.discardPendingLock() },
                        onDeleteConfirmedLock = { id -> viewModel.deleteConfirmedLock(id) },
                        onToggle3DFullView = {
                            viewModel.updateSettings { prev ->
                                val next = if (prev.viewMode == PassiveViewMode.SURFACE_3D) {
                                    PassiveViewMode.THERMAL_CAMERA
                                } else {
                                    PassiveViewMode.SURFACE_3D
                                }
                                prev.copy(viewMode = next)
                            }
                        },
                        onDiagnosticTap = { viewModel.triggerDiagnosticToastCheck() }
                    )
                    1 -> SettingsScreen(
                        uiState = uiState,
                        onUpdateSettings = { viewModel.updateSettings(it) },
                        onResetMlBrain = { viewModel.resetMlBrainMemory() },
                        onClearSpatialGrid = { viewModel.clearSpatialGrid() }
                    )
                }
            }
        }
    }
}
