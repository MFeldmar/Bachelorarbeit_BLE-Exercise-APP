package com.example.bleexercise

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.content.pm.PackageManager
import android.location.Location
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate

// UI-Modell eines gefundenen BLE-Geräts
data class BleDeviceUi(
    val name: String,
    val address: String
)

// Zentraler UI-Zustand für die Compose-Oberfläche
data class UiState(
    val devices: List<BleDeviceUi> = emptyList(),
    val isConnected: Boolean = false,
    val isGattReady: Boolean = false,
    val statusMessage: String = "",
    val currentResult: SessionResult? = null,
    val history: List<SessionResult> = emptyList()
)

/**
 * Haupt-ViewModel der App.
 * Verwaltet BLE-Kommunikation, Zustandslogik, Distanzmessung und Ergebnisverarbeitung.
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext

    // Zustandsverwaltung für die UI
    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    // BLE-Manager steuert Scan, Verbindung, GATT und Messaging
    private val bleManager: BleManager = BleManager(appContext)

    // Zwischenspeicher für gefundene Geräte (Mapping: MAC-Adresse → Device)
    private val scannedDevices: MutableMap<String, BluetoothDevice> = mutableMapOf()

    // Aktuell in der App ausgewählter Trainingsmodus
    private var currentMode: TrainingMode? = null

    // ------------------------------------------------------------
    // GPS-basierte Distanzmessung (für WALK und BIKE)
    // ------------------------------------------------------------

    private val fusedLocationClient: FusedLocationProviderClient =
        LocationServices.getFusedLocationProviderClient(appContext)

    private var isTrackingDistance: Boolean = false
    private var currentTrackingMode: TrainingMode? = null

    private var lastLocation: Location? = null
    private var accumulatedDistanceMeters: Float = 0f

    // Distanzwert für die aktuelle Session
    private var lastSessionDistanceMeters: Float? = null

    private var locationCallback: LocationCallback? = null

    init {
        // Laden der gespeicherten Historie aus SharedPreferences
        viewModelScope.launch {
            val stored = SessionResultStorage.loadResults(appContext)
            _uiState.update { it.copy(history = stored) }
        }

        // ------------------------------------------------------------
        // BLE-Callback-Verknüpfung zur UI-Aktualisierung
        // ------------------------------------------------------------

        bleManager.onStatusMessage = { msg ->
            _uiState.update { it.copy(statusMessage = msg) }
        }

        bleManager.onConnectionStateChange = { connected, gattReady ->
            _uiState.update {
                it.copy(
                    isConnected = connected,
                    isGattReady = gattReady
                )
            }
        }

        // Ergebnisse des Scans werden dynamisch in die UI übertragen
        bleManager.onScanResult = { device ->
            val label = if (!device.name.isNullOrBlank()) device.name!! else "Unbekannt"
            scannedDevices[device.address] = device
            _uiState.update { state ->
                if (state.devices.any { it.address == device.address }) {
                    state // Gerät bereits gelistet
                } else {
                    state.copy(
                        devices = state.devices + BleDeviceUi(label, device.address)
                    )
                }
            }
        }

        bleManager.onScanFinished = {
            // optional – kein UI-Mechanismus erforderlich
        }

        // Verarbeitung des vom ESP32 gesendeten Summaries („SUM:…“)
        bleManager.onSummaryTextReceived = { summaryText ->
            val result = parseSummaryToSessionResult(summaryText)
            _uiState.update {
                it.copy(
                    currentResult = result,
                    statusMessage = "Summary empfangen"
                )
            }
        }
    }

    // ------------------------------------------------------------
    // Methoden zur Steuerung aus der UI
    // ------------------------------------------------------------

    fun onScanClicked() {
        scannedDevices.clear()
        _uiState.update {
            it.copy(
                devices = emptyList(),
                statusMessage = "Scan startet…"
            )
        }
        bleManager.startScan()
    }

    fun onDeviceSelected(address: String) {
        val device = scannedDevices[address] ?: return
        _uiState.update { it.copy(statusMessage = "Verbinde mit $address…") }
        bleManager.connectTo(device)
    }

    fun onDisconnectClicked() {
        stopDistanceTracking()
        bleManager.disconnect()
    }

    fun onStartProgram(mode: TrainingMode) {
        currentMode = mode

        // Aktiviert Distanzmessung nur bei WALK und BIKE
        startDistanceTracking(mode)

        bleManager.sendStart(mode)
        _uiState.update { it.copy(statusMessage = "Programm $mode gestartet") }
    }

    fun onStopProgram() {
        bleManager.sendStop()
        stopDistanceTracking()
        _uiState.update { it.copy(statusMessage = "Stopp gesendet") }
    }

    fun onRequestSummary() {
        bleManager.sendReqSummary()
        _uiState.update {
            it.copy(statusMessage = "REQ_SUMMARY gesendet – warte auf Summary…")
        }
    }

    /**
     * Speichern des aktuellen SessionResult in der Historie.
     * Anschließend wird das Result aus der UI entfernt, um Mehrfachspeicherung zu verhindern.
     */
    fun onSaveCurrentResult() {
        val result = _uiState.value.currentResult ?: return

        viewModelScope.launch {
            SessionResultStorage.addResult(appContext, result)
            val updated = SessionResultStorage.loadResults(appContext)
            _uiState.update {
                it.copy(
                    history = updated,
                    currentResult = null
                )
            }
        }
    }

    /**
     * Löschen der gesamten Trainingshistorie.
     */
    fun onClearHistoryClicked() {
        viewModelScope.launch {
            SessionResultStorage.clearResults(appContext)
            _uiState.update { it.copy(history = emptyList()) }
        }
    }

    // ------------------------------------------------------------
    // GPS-basierte Distanzlogik
    // ------------------------------------------------------------

    private fun startDistanceTracking(mode: TrainingMode) {
        // Für Kniebeugen ist keine Distanzmessung erforderlich
        if (mode == TrainingMode.SQUAT) return

        // Falls noch Tracking aktiv ist, zunächst zurücksetzen
        if (isTrackingDistance) {
            stopDistanceTracking()
        }

        // Prüfung der benötigten Standortberechtigung
        val hasPermission = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasPermission) {
            _uiState.update {
                it.copy(
                    statusMessage = "Standortberechtigung fehlt – Distanz wird nicht erfasst"
                )
            }
            return
        }

        // Initialisierung der Tracking-Variablen für eine neue Session
        lastLocation = null
        accumulatedDistanceMeters = 0f
        lastSessionDistanceMeters = null
        currentTrackingMode = mode

        val request = createLocationRequestForMode(mode)

        // Callback für eingehende GPS-Positionsupdates
        val callback = object : LocationCallback() {
            override fun onLocationResult(locationResult: LocationResult) {
                super.onLocationResult(locationResult)
                val locations = locationResult.locations ?: return
                for (loc in locations) {
                    processNewLocation(loc)
                }
            }
        }

        locationCallback = callback

        fusedLocationClient.requestLocationUpdates(
            request,
            callback,
            Looper.getMainLooper()
        )

        isTrackingDistance = true
        _uiState.update {
            it.copy(statusMessage = "Programm $mode gestartet – Distanztracking aktiv")
        }
    }

    private fun stopDistanceTracking() {
        if (!isTrackingDistance) return

        // Entfernen der GPS-Updates
        locationCallback?.let { cb ->
            fusedLocationClient.removeLocationUpdates(cb)
        }

        locationCallback = null
        isTrackingDistance = false
        currentTrackingMode = null

        // Speichern der finalen Distanz für die laufende Session
        lastSessionDistanceMeters =
            if (accumulatedDistanceMeters > 0f) accumulatedDistanceMeters else null

        println("GPS DEBUG: stopTracking, final distance = $accumulatedDistanceMeters")
    }

    private fun createLocationRequestForMode(mode: TrainingMode): LocationRequest {
        // Update-Intervalle abhängig vom Bewegungsmodus
        val intervalMillis = when (mode) {
            TrainingMode.WALK -> 3000L
            TrainingMode.BIKE -> 2000L
            TrainingMode.SQUAT -> 3000L
        }

        return LocationRequest.Builder(intervalMillis)
            .setMinUpdateIntervalMillis(intervalMillis)
            .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
            .build()
    }

    /**
     * Verarbeitung eines einzelnen GPS-Positionupdates.
     * Prüft Segmentdistanz, Geschwindigkeit und verwirft unrealistische Werte.
     */
    private fun processNewLocation(location: Location) {
        val mode = currentTrackingMode ?: return

        val prev = lastLocation
        lastLocation = location
        if (prev == null) return

        val distanceMeters = prev.distanceTo(location)
        val dtSeconds = (location.time - prev.time) / 1000.0f
        if (dtSeconds <= 0f) return

        val speedKmH = (distanceMeters / dtSeconds) * 3.6f

        // Bewegungsmodusabhängige Plausibilitätsgrenzen
        val (minSpeed, maxSpeed, minSegmentDistance) = when (mode) {
            TrainingMode.WALK -> Triple(0.5f, 10f, 3f)
            TrainingMode.BIKE -> Triple(3f, 50f, 5f)
            TrainingMode.SQUAT -> Triple(0f, 0f, Float.MAX_VALUE)
        }

        // Ablehnen unrealistischer Segmente
        if (distanceMeters < minSegmentDistance) return
        if (speedKmH < minSpeed || speedKmH > maxSpeed) return

        // Annahme des Segments
        accumulatedDistanceMeters += distanceMeters
    }

    // ------------------------------------------------------------
    // Umwandlung des ESP32-Summaries in ein SessionResult
    // ------------------------------------------------------------

    private fun parseSummaryToSessionResult(summary: String): SessionResult {
        val payload = summary.removePrefix("SUM:").trim()

        // Zerlegung der Key-Value-Paare
        val kvMap = payload
            .split(";")
            .mapNotNull { part ->
                val idx = part.indexOf("=")
                if (idx <= 0) null
                else {
                    val key = part.substring(0, idx).trim()
                    val value = part.substring(idx + 1).trim()
                    key to value
                }
            }.toMap()

        // Modusbestimmung
        val modeString = kvMap["mode"]?.uppercase() ?: currentMode?.name ?: "WALK"
        val mode = when (modeString) {
            "BIKE" -> TrainingMode.BIKE
            "SQUAT" -> TrainingMode.SQUAT
            else -> TrainingMode.WALK
        }

        val durationSeconds = kvMap["duration_s"]?.toFloatOrNull() ?: 0f

        // Distanz aus App-Tracking oder ESP-Summary
        val distanceFromEsp = kvMap["distance_m"]?.toFloatOrNull()
        val distanceMeters = when {
            lastSessionDistanceMeters != null -> lastSessionDistanceMeters
            distanceFromEsp != null -> distanceFromEsp
            else -> null
        }

        // Modusspezifische Messgrößen
        val steps = kvMap["steps"]?.toIntOrNull()
        val angleDegRange = kvMap["angle_deg_range"]?.toFloatOrNull()
            ?: kvMap["angle"]?.toFloatOrNull()

        val pedals = kvMap["pedals"]?.toIntOrNull()
            ?: kvMap["kicks"]?.toIntOrNull()
        val rpm = kvMap["rpm"]?.toFloatOrNull()
            ?: kvMap["cadence"]?.toFloatOrNull()

        val reps = kvMap["reps"]?.toIntOrNull()
        val depthDeg = kvMap["depth_deg"]?.toFloatOrNull()
            ?: kvMap["depth"]?.toFloatOrNull()

        val dateString = LocalDate.now().toString()

        return SessionResult(
            mode = mode,
            date = dateString,
            durationSeconds = durationSeconds,
            distanceMeters = distanceMeters,
            steps = steps,
            angleDegRange = angleDegRange,
            pedals = pedals,
            rpm = rpm,
            reps = reps,
            depthDeg = depthDeg
        )
    }

    override fun onCleared() {
        super.onCleared()
        // Sicheres Beenden laufender Prozesse bei App-Schließung
        stopDistanceTracking()
        bleManager.disconnect()
    }
}













