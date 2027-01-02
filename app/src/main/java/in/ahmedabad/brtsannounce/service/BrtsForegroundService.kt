package `in`.ahmedabad.brtsannounce.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import `in`.ahmedabad.brtsannounce.BrtsAnnounceApp
import `in`.ahmedabad.brtsannounce.R
import `in`.ahmedabad.brtsannounce.audio.ClipAnnouncementPlayer
import `in`.ahmedabad.brtsannounce.data.GpsFix
import `in`.ahmedabad.brtsannounce.data.TransitRepository
import `in`.ahmedabad.brtsannounce.engine.AnnouncementEngine
import `in`.ahmedabad.brtsannounce.engine.RouteMatchSnapshot
import `in`.ahmedabad.brtsannounce.engine.RouteMatcher
import `in`.ahmedabad.brtsannounce.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ServiceUiState(
    val isRunning: Boolean = false,
    val hasGpsFix: Boolean = false,
    val routeCode: String? = null,
    val routeHeadsign: String? = null,
    val isRouteLocked: Boolean = false,
    val currentStopName: String? = null,
    val nextStopName: String? = null,
    val nextStopDistanceM: Int? = null,
    val lastSpokenText: String? = null,
    val hasPlaceholderAudio: Boolean = false
)

/**
 * Foreground location service that keeps inferring the BRTS route/direction
 * and announcing bundled Hindi Opus clips even with the screen off.
 */
class BrtsForegroundService : LifecycleService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private lateinit var repository: TransitRepository
    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var clipPlayer: ClipAnnouncementPlayer
    private lateinit var announcementEngine: AnnouncementEngine

    @Volatile
    private var routeMatcher: RouteMatcher? = null

    @Volatile
    private var lastSnapshot: RouteMatchSnapshot? = null

    private var locationUpdatesStarted = false

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val location = result.lastLocation ?: return
            handleLocation(location)
        }
    }

    override fun onCreate() {
        super.onCreate()
        repository = TransitRepository(applicationContext)
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        announcementEngine = AnnouncementEngine()
        clipPlayer = ClipAnnouncementPlayer(applicationContext).apply {
            setOnSpokenListener { event ->
                _state.value = _state.value.copy(lastSpokenText = event.displayText)
            }
        }

        // Load stop catalog and route index off the main thread
        serviceScope.launch {
            val stops = repository.getAllStops()
            val summaries = repository.getRouteSummaries()
            val manifest = repository.getAudioManifest()
            routeMatcher = RouteMatcher(stops, summaries) { routeId ->
                repository.getRoute(routeId)
            }
            _state.value = _state.value.copy(
                hasPlaceholderAudio = manifest?.isPlaceholder == true
            )
            Log.i(TAG, "Loaded ${stops.size} stops and ${summaries.size} route summaries")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                stopTracking()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_REPEAT -> {
                val event = announcementEngine.buildRepeatEvent(lastSnapshot)
                if (event != null) {
                    clipPlayer.playNow(event)
                }
                return START_STICKY
            }

            else -> {
                if (!hasLocationPermission()) {
                    Log.w(TAG, "Missing location permission; stopping foreground service.")
                    stopSelf()
                    return START_NOT_STICKY
                }
                startInForeground()
                startLocationUpdates()
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        stopTracking()
        clipPlayer.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startInForeground() {
        val notification = buildNotification(getString(R.string.notif_text_waiting))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        _state.value = _state.value.copy(isRunning = true)
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        if (locationUpdatesStarted) return
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, LOCATION_INTERVAL_MS)
            .setMinUpdateIntervalMillis(MIN_LOCATION_INTERVAL_MS)
            .setMaxUpdateDelayMillis(MAX_UPDATE_DELAY_MS)
            .setWaitForAccurateLocation(false)
            .build()

        fusedLocationClient.requestLocationUpdates(
            request,
            locationCallback,
            Looper.getMainLooper()
        )
        locationUpdatesStarted = true

        // Seed with last known location for instant orientation before the first GPS fix arrives
        fusedLocationClient.lastLocation.addOnSuccessListener { loc ->
            if (loc != null && lastSnapshot == null) {
                handleLocation(loc)
            }
        }
    }

    private fun stopTracking() {
        if (locationUpdatesStarted) {
            fusedLocationClient.removeLocationUpdates(locationCallback)
            locationUpdatesStarted = false
        }
        routeMatcher?.reset()
        announcementEngine.reset()
        lastSnapshot = null
        _state.value = ServiceUiState(
            isRunning = false,
            hasPlaceholderAudio = _state.value.hasPlaceholderAudio
        )
    }

    private fun handleLocation(location: Location) {
        val fix = GpsFix(
            lat = location.latitude,
            lon = location.longitude,
            accuracyMeters = if (location.hasAccuracy()) location.accuracy else 999f,
            speedMps = if (location.hasSpeed()) location.speed else null,
            bearingDegrees = if (location.hasBearing()) location.bearing else null,
            timestampMs = location.time.takeIf { it > 0L } ?: System.currentTimeMillis()
        )

        serviceScope.launch {
            val matcher = routeMatcher ?: return@launch
            val snapshot = matcher.update(fix) ?: return@launch
            lastSnapshot = snapshot

            val events = announcementEngine.evaluate(snapshot)
            for (event in events) {
                clipPlayer.enqueue(event)
            }

            val route = snapshot.activeRoute
            val routeLabel = route?.let {
                val prefix = if (it.agency == `in`.ahmedabad.brtsannounce.data.BrtsStop.AGENCY_AMTS) "AMTS" else "BRTS"
                val code = it.customerRouteCode.ifBlank { it.routeCode }
                "$prefix $code"
            }
            val curName = snapshot.currentStop?.name ?: snapshot.nearestNetworkStop?.name
            val nextName = snapshot.nextStop?.name
            val nextDist = snapshot.distanceToNextStopM?.toInt()

            _state.value = _state.value.copy(
                isRunning = true,
                hasGpsFix = true,
                routeCode = routeLabel,
                routeHeadsign = route?.headsign,
                isRouteLocked = snapshot.isLocked,
                currentStopName = curName,
                nextStopName = nextName,
                nextStopDistanceM = nextDist
            )

            updateNotification(routeLabel, curName, nextName)
        }
    }

    private fun updateNotification(routeCode: String?, currentStop: String?, nextStop: String?) {
        val text = when {
            routeCode != null && nextStop != null ->
                getString(R.string.notif_text_route, routeCode, nextStop)
            currentStop != null ->
                getString(R.string.notif_text_stop, currentStop)
            else ->
                getString(R.string.notif_text_waiting)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val repeatIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, BrtsForegroundService::class.java).setAction(ACTION_REPEAT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, BrtsForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, BrtsAnnounceApp.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_bus)
            .setContentTitle(getString(R.string.notif_title_active))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.notif_action_repeat), repeatIntent)
            .addAction(0, getString(R.string.notif_action_stop), stopIntent)
            .build()
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    companion object {
        private const val TAG = "BrtsForegroundService"
        private const val NOTIFICATION_ID = 1001
        private const val LOCATION_INTERVAL_MS = 2_500L
        private const val MIN_LOCATION_INTERVAL_MS = 1_500L
        private const val MAX_UPDATE_DELAY_MS = 4_000L

        const val ACTION_START = "in.ahmedabad.brtsannounce.ACTION_START"
        const val ACTION_STOP = "in.ahmedabad.brtsannounce.ACTION_STOP"
        const val ACTION_REPEAT = "in.ahmedabad.brtsannounce.ACTION_REPEAT"

        private val _state = MutableStateFlow(ServiceUiState())
        val state: StateFlow<ServiceUiState> = _state.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, BrtsForegroundService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, BrtsForegroundService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }

        fun repeat(context: Context) {
            val intent = Intent(context, BrtsForegroundService::class.java).setAction(ACTION_REPEAT)
            context.startService(intent)
        }
    }
}
