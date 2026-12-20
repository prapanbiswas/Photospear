package app.spherecam

import android.content.Context
import android.hardware.camera2.CameraManager
import android.util.Log
import app.spherecam.camera.Camera2Gateway
import app.spherecam.camera.CameraGateway
import app.spherecam.core.session.FileSessionStore
import app.spherecam.core.session.SessionStore
import app.spherecam.data.CaptureSessionFactory
import app.spherecam.data.CaptureThumbnailWriter
import app.spherecam.data.FileSessionLibrary
import app.spherecam.data.ResumeRequest
import app.spherecam.data.SessionLibrary
import app.spherecam.data.SettingsRepository
import app.spherecam.data.StorageGuard
import app.spherecam.sensors.OrientationProvider
import app.spherecam.sensors.SensorOrientationProvider
import app.spherecam.stitch.StitchClient
import app.spherecam.stitch.StitchEnqueuer
import app.spherecam.stitch.StitchEnqueuerImpl
import app.spherecam.stitcher.ServiceIpc
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

private const val SESSIONS_DIR_NAME = "sessions"
private const val TAG_SESSION_STORE = "FileSessionStore"

class AppContainer(context: Context) {

    val appContext: Context = context.applicationContext

    val ioDispatcher: CoroutineDispatcher by lazy {
        Dispatchers.IO
    }

    val defaultDispatcher: CoroutineDispatcher by lazy {
        Dispatchers.Default
    }

    val applicationScope: CoroutineScope by lazy {
        CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    val sessionsDir: File by lazy {
        File(appContext.filesDir, SESSIONS_DIR_NAME)
    }

    val queueFile: File by lazy {
        File(File(appContext.filesDir, ServiceIpc.QUEUE_DIR_NAME), ServiceIpc.QUEUE_FILE_NAME)
    }

    val sessionStore: SessionStore by lazy {
        FileSessionStore(sessionsDir) { msg ->
            Log.w(TAG_SESSION_STORE, msg)
        }
    }

    val sessionLibrary: SessionLibrary by lazy {
        FileSessionLibrary(
            store = sessionStore,
            scope = applicationScope,
            sessionsRoot = sessionsDir,
            ioDispatcher = ioDispatcher,
            logger = { msg -> Log.w(TAG_SESSION_STORE, msg) }
        )
    }

    val settingsRepository: SettingsRepository by lazy {
        SettingsRepository(appContext)
    }

    val captureSessionFactory: CaptureSessionFactory by lazy {
        CaptureSessionFactory()
    }

    val storageGuard: StorageGuard by lazy {
        StorageGuard(
            filesDir = appContext.filesDir,
            ioDispatcher = ioDispatcher
        )
    }

    val thumbnailWriter: CaptureThumbnailWriter by lazy {
        CaptureThumbnailWriter(
            ioDispatcher = ioDispatcher,
            logger = { msg -> Log.w(TAG_SESSION_STORE, msg) }
        )
    }

    /**
     * One-shot holder passing a resumed session id into CaptureViewModel across the
     * parameterless `capture` route.
     */
    val resumeRequest: ResumeRequest by lazy {
        ResumeRequest()
    }

    val thumbnailLoader: app.spherecam.data.ThumbnailLoader by lazy {
        app.spherecam.data.ThumbnailLoader(ioDispatcher = ioDispatcher)
    }

    val mediaStoreExporter: app.spherecam.data.MediaStoreExporter by lazy {
        app.spherecam.data.MediaStoreExporter(
            appContext = appContext,
            sessionStore = sessionStore,
            sessionLibrary = sessionLibrary,
            ioDispatcher = ioDispatcher
        )
    }

    val diagnosticsExporter: app.spherecam.diagnostics.DiagnosticsExporter by lazy {
        app.spherecam.diagnostics.DiagnosticsExporter(
            appContext = appContext,
            sessionStore = sessionStore,
            settingsRepository = settingsRepository,
            ioDispatcher = ioDispatcher
        )
    }

    val stitchClient: StitchClient by lazy {
        StitchClient(
            appContext = appContext,
            queueFile = queueFile,
            sessionLibrary = sessionLibrary,
            mediaStoreExporter = mediaStoreExporter,
            scope = applicationScope,
            ioDispatcher = ioDispatcher,
            settingsRepository = settingsRepository
        )
    }

    val stitchEnqueuer: StitchEnqueuer by lazy {
        StitchEnqueuerImpl(
            settingsRepository = settingsRepository,
            sessionStore = sessionStore,
            stitchClient = stitchClient,
            ioDispatcher = ioDispatcher
        )
    }

    private val sensorOrientationProvider: OrientationProvider by lazy {
        SensorOrientationProvider(appContext)
    }

    fun launchStartupMaintenance() {
        applicationScope.launch(ioDispatcher) {
            runCatching {
                sessionLibrary.cleanupOrphanSessions()
            }.onFailure { err ->
                Log.w(TAG_SESSION_STORE, "Orphan session cleanup failed: ${err.message}")
            }
            runCatching {
                sessionLibrary.cleanupExpiredFailedWork()
            }.onFailure { err ->
                Log.w(TAG_SESSION_STORE, "Failed session work cleanup failed: ${err.message}")
            }
        }
    }

    fun orientationProvider(): OrientationProvider = sensorOrientationProvider

    val cameraManager: CameraManager by lazy {
        appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    }

    fun cameraGateway(): CameraGateway {
        return Camera2Gateway(
            appContext = appContext,
            cameraManager = cameraManager,
            ioDispatcher = ioDispatcher,
            defaultDispatcher = defaultDispatcher
        )
    }
}

val Context.container: AppContainer
    get() = (applicationContext as SphereCamApp).container
