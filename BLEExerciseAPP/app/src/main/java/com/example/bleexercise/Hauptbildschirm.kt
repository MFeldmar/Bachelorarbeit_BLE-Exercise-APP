package com.example.bleexercise

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Divider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.bleexercise.ui.theme.BLEExerciseTheme

// Steuerung der drei Hauptansichten der App (Startbildschirm, Programmansicht, Ergebnisanzeige)
enum class Screen {
    HOME,
    PROGRAM,
    RESULTS
}

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    // Verwaltung der zur BLE-Nutzung erforderlichen Runtime-Berechtigungen
    private val permissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val allGranted = result.values.all { it }
            if (allGranted) {
                // Bei vollständiger Berechtigung wird direkt ein Scanvorgang ausgelöst
                viewModel.onScanClicked()
            } else {
                // Optional: Statusmeldung im UI, falls Berechtigungen verweigert werden
                viewModel.onScanClicked() // belassen wie im Original
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Setzen des UI-Layouts mittels Jetpack Compose
        setContent {
            BLEExerciseTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    // Einstiegspunkt für die gesamte App-Navigation und Statusverwaltung
                    BleExerciseApp(
                        viewModel = viewModel,
                        onRequestScan = { startScanWithPermissions() }
                    )
                }
            }
        }
    }

    // Prüfung und Anforderung der Bluetooth- und Standortberechtigungen für BLE-Scanning
    private fun startScanWithPermissions() {
        val neededPermissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        } else {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        }

        val missing = neededPermissions.filter { perm ->
            ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isEmpty()) {
            // Alle Berechtigungen vorhanden → Scan starten
            viewModel.onScanClicked()
        } else {
            // Berechtigungen anfordern
            permissionsLauncher.launch(missing.toTypedArray())
        }
    }
}

@Composable
fun BleExerciseApp(
    viewModel: MainViewModel,
    onRequestScan: () -> Unit
) {
    // Abbildung des aktuellen Anwendungszustands (Verbindung, Geräte, Ergebnisse usw.)
    val uiState by viewModel.uiState.collectAsState()

    // Interne Navigation zwischen Start-, Programm- und Ergebnisansicht
    var currentScreen by remember { mutableStateOf(Screen.HOME) }
    var currentMode by remember { mutableStateOf<TrainingMode?>(null) }

    when (currentScreen) {
        Screen.HOME -> {
            // Hauptübersicht mit Gerätescan, Verbindungsstatus und Programmauswahl
            HomeScreen(
                uiState = uiState,
                onScan = onRequestScan,
                onDeviceSelected = { address -> viewModel.onDeviceSelected(address) },
                onDisconnect = { viewModel.onDisconnectClicked() },
                onProgramSelected = { mode ->
                    currentMode = mode
                    currentScreen = Screen.PROGRAM
                },
                onOpenResults = { currentScreen = Screen.RESULTS }
            )
        }

        Screen.PROGRAM -> {
            // Steuerung der aktiven Trainingsprogramme (Start, Stop, Wechsel)
            ProgramScreen(
                mode = currentMode,
                statusMessage = uiState.statusMessage,
                onStart = { mode -> viewModel.onStartProgram(mode) },
                onStop = { viewModel.onStopProgram() },
                onHome = { currentScreen = Screen.HOME },
                onOpenResults = {
                    // Vor dem Wechsel zur Ergebnisansicht wird REQ_SUMMARY ausgelöst
                    viewModel.onRequestSummary()
                    currentScreen = Screen.RESULTS
                }
            )
        }

        Screen.RESULTS -> {
            // Darstellung der aktuellen Session und Zugriff auf gespeicherte Trainingshistorie
            ResultsScreen(
                currentResult = uiState.currentResult,
                history = uiState.history,
                onSave = { viewModel.onSaveCurrentResult() },
                onClearHistory = { viewModel.onClearHistoryClicked() },
                onHome = { currentScreen = Screen.HOME }
            )
        }
    }
}

@Composable
fun HomeScreen(
    uiState: UiState,
    onScan: () -> Unit,
    onDeviceSelected: (String) -> Unit,
    onDisconnect: () -> Unit,
    onProgramSelected: (TrainingMode) -> Unit,
    onOpenResults: () -> Unit
) {
    // Startbildschirm: Gerätescan, Verbindungstrennung, Programmauswahl, Ergebnisseinsicht
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = "BLE-Exercise – ESP32",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold
        )

        Text(text = "Status: ${uiState.statusMessage}")

        // Steuerungsbereich: Scannen nach BLE-Geräten und Trennen der Verbindung
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onScan) {
                Text("Scannen")
            }
            if (uiState.isConnected) {
                Button(onClick = onDisconnect) {
                    Text("Trennen")
                }
            }
        }

        Text(
            text = "Gefundene Geräte:",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )

        // Liste der beim Scan erkannten BLE-Geräte
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(uiState.devices) { device ->
                Button(
                    onClick = { onDeviceSelected(device.address) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column {
                        Text(text = device.name)
                        Text(text = device.address, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        // Anzeige des Verbindungsstatus und GATT-Bereitschaft
        Text(
            text = "Verbindung: " +
                    (if (uiState.isConnected) "verbunden" else "nicht verbunden") +
                    ", GATT: " +
                    (if (uiState.isGattReady) "bereit" else "nicht bereit")
        )

        Spacer(modifier = Modifier.height(8.dp))

        // Programmauswahl für die drei Trainingsformen
        Text(
            text = "Programme",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val enabled = uiState.isGattReady

            Button(
                onClick = { onProgramSelected(TrainingMode.WALK) },
                enabled = enabled,
                modifier = Modifier.weight(1f)
            ) {
                Text("Gehen")
            }
            Button(
                onClick = { onProgramSelected(TrainingMode.BIKE) },
                enabled = enabled,
                modifier = Modifier.weight(1f)
            ) {
                Text("Radfahren")
            }
            Button(
                onClick = { onProgramSelected(TrainingMode.SQUAT) },
                enabled = enabled,
                modifier = Modifier.weight(1f)
            ) {
                Text("Kniebeuge")
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Navigation zur Ergebnisansicht
        Button(
            onClick = onOpenResults,
            modifier = Modifier.align(Alignment.CenterHorizontally)
        ) {
            Text("Ergebnisse")
        }
    }
}

@Composable
fun ProgramScreen(
    mode: TrainingMode?,
    statusMessage: String,
    onStart: (TrainingMode) -> Unit,
    onStop: () -> Unit,
    onHome: () -> Unit,
    onOpenResults: () -> Unit
) {
    // Ansicht zur Steuerung des gewählten Trainingsprogramms
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        val title = when (mode) {
            TrainingMode.WALK -> "Programm: WALK"
            TrainingMode.BIKE -> "Programm: BIKE"
            TrainingMode.SQUAT -> "Programm: SQUAT"
            null -> "Kein Programm ausgewählt"
        }

        Text(
            text = title,
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold
        )

        Text(text = "Status: $statusMessage")

        Spacer(modifier = Modifier.height(8.dp))

        // Starten und Stoppen des jeweiligen Bewegungsprogramms
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { mode?.let { onStart(it) } },
                enabled = mode != null
            ) {
                Text("Start")
            }
            Button(
                onClick = onStop,
                enabled = mode != null
            ) {
                Text("Stopp")
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Navigation zurück zur Startseite oder zur Ergebnisdarstellung
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Button(onClick = onHome) {
                Text("Home")
            }
            Button(onClick = onOpenResults) {
                Text("Ergebnisse")
            }
        }
    }
}

@Composable
fun ResultsScreen(
    currentResult: SessionResult?,
    history: List<SessionResult>,
    onSave: () -> Unit,
    onClearHistory: () -> Unit,
    onHome: () -> Unit
) {
    // Darstellung der aktuellen Session und Übersicht über gespeicherte Trainingshistorie
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = "Ergebnisse",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold
        )

        Text(
            text = "Aktuelle Session:",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )

        // Anzeige der aktiven Sessiondaten und Option zum Speichern in der Historie
        if (currentResult != null) {
            CurrentResultView(currentResult)
            Button(onClick = onSave) {
                Text("Speichern")
            }
        } else {
            Text("Kein aktuelles Ergebnis vorhanden.")
        }

        Divider(modifier = Modifier.padding(vertical = 8.dp))

        Text(
            text = "Historie",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )

        // Darstellung der gespeicherten vergangenen Trainingseinheiten
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = true),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(history) { result ->
                Text(text = formatHistoryLine(result))
            }
        }

        // Optionen zur Rückkehr zur Startseite und zum Löschen der Historie
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Button(onClick = onHome) {
                Text("Home")
            }
            Button(onClick = onClearHistory) {
                Text("Historie löschen")
            }
        }
    }
}

@Composable
fun CurrentResultView(result: SessionResult) {
    // Formatierte Darstellung der Ergebnisse der laufenden Session
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Modus: ${result.mode}")
        Text("Datum: ${result.date}")
        Text("Dauer [s]: ${"%.1f".format(result.durationSeconds)}")

        result.distanceMeters?.let {
            Text("Distanz [m]: ${"%.1f".format(it)}")
        }

        // Modusspezifische Ergebnisvariablen
        when (result.mode) {
            TrainingMode.WALK -> {
                result.steps?.let { Text("Schritte: $it") }
                result.angleDegRange?.let {
                    Text("Ø Winkelspanne Oberschenkel [°]: ${"%.1f".format(it)}")
                }
            }

            TrainingMode.BIKE -> {
                result.pedals?.let { Text("Tritte: $it") }
                result.rpm?.let { Text("Kadenz [U/min]: ${"%.1f".format(it)}") }
            }

            TrainingMode.SQUAT -> {
                result.reps?.let { Text("Wiederholungen: $it") }
                result.depthDeg?.let {
                    Text("Tiefe der Kniebeuge [°]: ${"%.1f".format(it)}")
                }
            }
        }
    }
}

// Hilfsfunktion zur kompakten Textformatierung eines Historieneintrags
fun formatHistoryLine(result: SessionResult): String {
    val base =
        "${result.mode} | ${result.date} | Dauer [s]: ${"%.1f".format(result.durationSeconds)}"

    val distPart = result.distanceMeters?.let {
        " | Distanz [m]: ${"%.1f".format(it)}"
    } ?: ""

    val details = when (result.mode) {
        TrainingMode.WALK -> {
            val steps = result.steps ?: 0
            val angle = result.angleDegRange ?: 0f
            " | Schritte: $steps | Range [°]: ${"%.1f".format(angle)}$distPart"
        }

        TrainingMode.BIKE -> {
            val pedals = result.pedals ?: 0
            val rpm = result.rpm ?: 0f
            " | Tritte: $pedals | Kadenz [U/min]: ${"%.1f".format(rpm)}$distPart"
        }

        TrainingMode.SQUAT -> {
            val reps = result.reps ?: 0
            val depth = result.depthDeg ?: 0f
            " | Wiederholungen: $reps | Tiefe [°]: ${"%.1f".format(depth)}"
        }
    }
    return base + details
}



