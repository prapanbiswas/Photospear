package app.spherecam.nav

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.core.util.Consumer
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import androidx.navigation.navDeepLink
import app.spherecam.R
import app.spherecam.container
import app.spherecam.data.SettingsRepository
import app.spherecam.ui.capture.CaptureRoute
import app.spherecam.ui.components.ImmersiveSystemBarsEffect
import app.spherecam.ui.gallery.GalleryScreen
import app.spherecam.ui.gallery.GalleryViewModel
import app.spherecam.ui.home.HomeScreen
import app.spherecam.ui.home.HomeViewModel
import app.spherecam.ui.onboarding.OnboardingScreen
import app.spherecam.ui.onboarding.OnboardingViewModel
import app.spherecam.ui.queue.QueueScreen
import app.spherecam.ui.queue.QueueViewModel
import app.spherecam.ui.settings.SettingsScreen
import app.spherecam.ui.settings.SettingsViewModel
import app.spherecam.ui.settings.camera.CameraCheckScreen
import app.spherecam.ui.settings.camera.CameraCheckViewModel
import app.spherecam.ui.settings.licenses.LicensesScreen
import app.spherecam.ui.settings.licenses.LicensesViewModel
import app.spherecam.ui.viewer.ViewerScreen
import app.spherecam.ui.viewer.ViewerViewModel
import kotlinx.coroutines.flow.first

// Transition duration <= 250 ms per CONTRACT nav_settings.
private const val NAV_TRANSITION_MS = 200

private data class BottomTab(
    val route: String,
    @StringRes val labelRes: Int,
    @DrawableRes val iconRes: Int
)

private val bottomTabs = listOf(
    BottomTab(Routes.HOME, R.string.nav_home, R.drawable.ic_home),
    BottomTab(Routes.GALLERY, R.string.nav_gallery, R.drawable.ic_gallery),
    BottomTab(Routes.SETTINGS, R.string.nav_settings, R.drawable.ic_settings)
)

private val bottomBarRoutes = setOf(Routes.HOME, Routes.GALLERY, Routes.SETTINGS)

@Composable
fun AppNavHost(overrideStartDestination: String? = null) {
    val context = LocalContext.current
    val container = context.container
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner, context, container) {
        val powerReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(ctx: android.content.Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_POWER_CONNECTED) {
                    container.stitchClient.resumeQueueIfNeeded()
                }
            }
        }
        var receiverRegistered = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    if (!receiverRegistered) {
                        receiverRegistered = runCatching {
                            androidx.core.content.ContextCompat.registerReceiver(
                                context,
                                powerReceiver,
                                android.content.IntentFilter(Intent.ACTION_POWER_CONNECTED),
                                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
                            )
                            true
                        }.getOrDefault(false)
                    }
                    container.stitchClient.setAppVisible(true)
                }
                Lifecycle.Event.ON_STOP -> {
                    if (receiverRegistered) {
                        runCatching { context.unregisterReceiver(powerReceiver) }
                        receiverRegistered = false
                    }
                    container.stitchClient.setAppVisible(false)
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            if (receiverRegistered) {
                runCatching { context.unregisterReceiver(powerReceiver) }
            }
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    var resolvedStart by rememberSaveable { mutableStateOf(overrideStartDestination) }
    LaunchedEffect(overrideStartDestination) {
        if (resolvedStart == null) {
            val onboardingDone = container.settingsRepository
                .settings
                .first()
                .onboardingDone
            resolvedStart = if (onboardingDone) Routes.HOME else Routes.ONBOARDING
        }
    }

    val startRoute = resolvedStart
    if (startRoute == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
        )
        return
    }

    val navController = rememberNavController()
    DisposableEffect(context, navController) {
        val activity = context as? ComponentActivity
        if (activity != null) {
            val listener = Consumer<Intent> { intent ->
                navController.handleDeepLink(intent)
            }
            activity.addOnNewIntentListener(listener)
            onDispose {
                activity.removeOnNewIntentListener(listener)
            }
        } else {
            onDispose { }
        }
    }

    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    var selectedTab by rememberSaveable { mutableStateOf(Routes.HOME) }

    if (currentRoute in bottomBarRoutes && currentRoute != null) {
        selectedTab = currentRoute
    }

    val isImmersive = currentRoute == Routes.CAPTURE || currentRoute == Routes.VIEWER
    ImmersiveSystemBarsEffect(immersive = isImmersive)

    Scaffold(
        contentWindowInsets = if (isImmersive) WindowInsets(0, 0, 0, 0) else WindowInsets.safeDrawing,
        bottomBar = {
            if (currentRoute in bottomBarRoutes) {
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surface
                ) {
                    bottomTabs.forEach { tab ->
                        val label = stringResource(tab.labelRes)
                        NavigationBarItem(
                            selected = selectedTab == tab.route,
                            onClick = {
                                selectedTab = tab.route
                                navController.navigate(tab.route) {
                                    popUpTo(Routes.HOME) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = {
                                Icon(
                                    painter = painterResource(tab.iconRes),
                                    contentDescription = label
                                )
                            },
                            label = { Text(label) }
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = startRoute,
            enterTransition = { fadeIn(animationSpec = tween(NAV_TRANSITION_MS)) },
            exitTransition = { fadeOut(animationSpec = tween(NAV_TRANSITION_MS)) },
            modifier = Modifier
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
        ) {
            composable(Routes.HOME) {
                val homeVm: HomeViewModel = viewModel(
                    factory = HomeViewModel.Factory(
                        sessionLibrary = container.sessionLibrary,
                        stitchClient = container.stitchClient,
                        ioDispatcher = container.ioDispatcher
                    )
                )
                HomeScreen(
                    viewModel = homeVm,
                    onStartCapture = {
                        container.resumeRequest.clear()
                        navController.navigate(Routes.CAPTURE)
                    },
                    onResumeCapture = { sessionId ->
                        container.resumeRequest.set(sessionId)
                        navController.navigate(Routes.CAPTURE)
                    },
                    onOpenViewer = { sessionId -> navController.navigate(Routes.viewer(sessionId)) },
                    onOpenQueue = { navController.navigate(Routes.QUEUE) }
                )
            }

            composable(Routes.GALLERY) {
                val galleryVm: GalleryViewModel = viewModel(
                    factory = GalleryViewModel.Factory(
                        sessionLibrary = container.sessionLibrary,
                        stitchClient = container.stitchClient,
                        stitchEnqueuer = container.stitchEnqueuer,
                        mediaStoreExporter = container.mediaStoreExporter,
                        settingsRepository = container.settingsRepository,
                        ioDispatcher = container.ioDispatcher
                    )
                )
                GalleryScreen(
                    viewModel = galleryVm,
                    onOpenViewer = { sessionId -> navController.navigate(Routes.viewer(sessionId)) }
                )
            }

            composable(
                route = Routes.VIEWER,
                arguments = listOf(
                    navArgument(Routes.VIEWER_ARG_SESSION_ID) { type = NavType.StringType }
                ),
                deepLinks = listOf(
                    navDeepLink { uriPattern = Routes.VIEWER_DEEP_LINK }
                )
            ) { backStack ->
                val sessionId = backStack.arguments
                    ?.getString(Routes.VIEWER_ARG_SESSION_ID)
                    .orEmpty()
                val viewerVm: ViewerViewModel = viewModel(
                    key = "viewer_$sessionId",
                    factory = ViewerViewModel.Factory(
                        sessionId = sessionId,
                        appContext = container.appContext,
                        sessionLibrary = container.sessionLibrary,
                        sessionStore = container.sessionStore,
                        mediaStoreExporter = container.mediaStoreExporter,
                        stitchEnqueuer = container.stitchEnqueuer,
                        orientationProvider = container.orientationProvider(),
                        ioDispatcher = container.ioDispatcher
                    )
                )
                ViewerScreen(
                    viewModel = viewerVm,
                    onBack = { navController.popBackStack() }
                )
            }

            composable(Routes.CAPTURE) {
                CaptureRoute(
                    onBack = { navController.popBackStack() },
                    onOpenGallery = {
                        navController.popBackStack(Routes.CAPTURE, inclusive = true)
                        navController.navigate(Routes.GALLERY) {
                            popUpTo(Routes.HOME) {
                                saveState = true
                            }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
                    onCaptureAgain = {
                        navController.navigate(Routes.CAPTURE) {
                            popUpTo(Routes.CAPTURE) { inclusive = true }
                        }
                    }
                )
            }

            composable(
                route = Routes.QUEUE,
                deepLinks = listOf(
                    navDeepLink { uriPattern = Routes.QUEUE_DEEP_LINK }
                )
            ) {
                val queueVm: QueueViewModel = viewModel(
                    factory = QueueViewModel.Factory(
                        stitchClient = container.stitchClient,
                        sessionLibrary = container.sessionLibrary,
                        ioDispatcher = container.ioDispatcher,
                        sessionStore = container.sessionStore
                    )
                )
                QueueScreen(
                    viewModel = queueVm,
                    onBack = { navController.popBackStack() },
                    onOpenViewer = { sessionId -> navController.navigate(Routes.viewer(sessionId)) }
                )
            }

            composable(Routes.SETTINGS) {
                val settingsVm: SettingsViewModel = viewModel(
                    factory = SettingsViewModel.Factory(
                        appContext = container.appContext,
                        ioDispatcher = container.ioDispatcher,
                        sessionLibrary = container.sessionLibrary,
                        stitchClient = container.stitchClient,
                        cameraManager = container.cameraManager,
                        settingsRepository = container.settingsRepository,
                        diagnosticsExporter = container.diagnosticsExporter
                    )
                )
                SettingsScreen(
                    viewModel = settingsVm,
                    onOpenLicenses = { navController.navigate(Routes.SETTINGS_LICENSES) },
                    onOpenCameraCheck = { navController.navigate(Routes.SETTINGS_CAMERA) }
                )
            }

            composable(Routes.SETTINGS_LICENSES) {
                val licensesVm: LicensesViewModel = viewModel(
                    factory = LicensesViewModel.Factory(
                        appContext = container.appContext,
                        ioDispatcher = container.ioDispatcher
                    )
                )
                LicensesScreen(
                    viewModel = licensesVm,
                    onBack = { navController.popBackStack() }
                )
            }

            composable(Routes.SETTINGS_CAMERA) {
                val cameraCheckVm: CameraCheckViewModel = viewModel(
                    factory = CameraCheckViewModel.Factory(
                        cameraManager = container.cameraManager,
                        defaultDispatcher = container.defaultDispatcher
                    )
                )
                CameraCheckScreen(
                    viewModel = cameraCheckVm,
                    onBack = { navController.popBackStack() }
                )
            }

            composable(Routes.ONBOARDING) {
                val onboardingVm: OnboardingViewModel = viewModel(
                    factory = OnboardingViewModel.Factory(
                        appContext = container.appContext
                    )
                )
                OnboardingScreen(
                    viewModel = onboardingVm,
                    onFinished = {
                        navController.navigate(Routes.HOME) {
                            popUpTo(Routes.ONBOARDING) { inclusive = true }
                            launchSingleTop = true
                        }
                    }
                )
            }
        }
    }
}
