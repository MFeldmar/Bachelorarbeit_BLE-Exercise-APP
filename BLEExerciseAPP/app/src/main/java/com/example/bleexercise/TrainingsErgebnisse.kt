package com.example.bleexercise

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

// ------------------------------------------------------------
// Definition der Trainingsmodi
// ------------------------------------------------------------
enum class TrainingMode {
    WALK,
    BIKE,
    SQUAT
}

// ------------------------------------------------------------
// Datenmodell zur Abbildung einer vollständigen Trainingseinheit
// ------------------------------------------------------------
/**
 * Datenklasse zur Speicherung aller relevanten Kenngrößen einer abgeschlossenen
 * Trainingseinheit. Die Felder sind modusspezifisch (z. B. Schritte nur für WALK),
 * wodurch nicht benötigte Werte als null vorliegen können.
 *
 * - mode: ausgeführter Trainingsmodus
 * - date: Datum der Einheit (ISO-Format als String)
 * - durationSeconds: Dauer der Einheit in Sekunden (vom ESP geliefert)
 * - distanceMeters: Strecke in Metern (durch App ermittelt; WALK/BIKE)
 * - steps, angleDegRange: WALK-spezifische Metriken
 * - pedals, rpm: BIKE-spezifische Metriken
 * - reps, depthDeg: SQUAT-spezifische Metriken
 */
data class SessionResult(
    val mode: TrainingMode,
    val date: String,
    val durationSeconds: Float,
    val distanceMeters: Float?,
    val steps: Int?,
    val angleDegRange: Float?,
    val pedals: Int?,
    val rpm: Float?,
    val reps: Int?,
    val depthDeg: Float?
)

// ------------------------------------------------------------
// JSON-Serialisierung eines SessionResult
// ------------------------------------------------------------

/**
 * Wandelt ein SessionResult-Objekt in ein JSON-Objekt um.
 * Nur nicht-null Felder werden geschrieben, um Speicherbedarf und JSON-Größe
 * kompakt zu halten.
 */
private fun SessionResult.toJson(): JSONObject {
    val obj = JSONObject()
    obj.put("mode", mode.name)
    obj.put("date", date)
    obj.put("duration_s", durationSeconds.toDouble())

    distanceMeters?.let { obj.put("distance_m", it.toDouble()) }
    steps?.let { obj.put("steps", it) }
    angleDegRange?.let { obj.put("angle_deg_range", it.toDouble()) }
    pedals?.let { obj.put("pedals", it) }
    rpm?.let { obj.put("rpm", it.toDouble()) }
    reps?.let { obj.put("reps", it) }
    depthDeg?.let { obj.put("depth_deg", it.toDouble()) }

    return obj
}

/**
 * Rekonstruiert ein SessionResult aus einem JSON-Objekt.
 * Fehlende Felder werden als null interpretiert und führen nicht zu Fehlern.
 */
private fun sessionResultFromJson(obj: JSONObject): SessionResult {
    val mode = TrainingMode.valueOf(obj.getString("mode"))
    val date = obj.getString("date")
    val duration = obj.optDouble("duration_s", 0.0).toFloat()

    val distance = if (obj.has("distance_m")) obj.optDouble("distance_m").toFloat() else null
    val steps = if (obj.has("steps")) obj.optInt("steps") else null
    val angle = if (obj.has("angle_deg_range"))
        obj.optDouble("angle_deg_range").toFloat() else null
    val pedals = if (obj.has("pedals")) obj.optInt("pedals") else null
    val rpm = if (obj.has("rpm")) obj.optDouble("rpm").toFloat() else null
    val reps = if (obj.has("reps")) obj.optInt("reps") else null
    val depth = if (obj.has("depth_deg")) obj.optDouble("depth_deg").toFloat() else null

    return SessionResult(
        mode = mode,
        date = date,
        durationSeconds = duration,
        distanceMeters = distance,
        steps = steps,
        angleDegRange = angle,
        pedals = pedals,
        rpm = rpm,
        reps = reps,
        depthDeg = depth
    )
}

// ------------------------------------------------------------
// Persistente Speicherung der Ergebnisse in SharedPreferences
// ------------------------------------------------------------

/**
 * Zentraler Speichermechanismus für SessionResult-Objekte.
 * Die Ergebnisse werden in SharedPreferences abgelegt, gespeichert als JSON-Array.
 * Es wird eine maximale Historienlänge festgelegt, um Speicherverbrauch zu begrenzen.
 */
object SessionResultStorage {
    private const val PREFS_NAME = "ble_exercise_prefs"
    private const val KEY_RESULTS = "session_results"

    /**
     * Lädt alle gespeicherten Sessions aus SharedPreferences.
     * Fehler in der JSON-Struktur führen nicht zum Absturz, sondern zu einer leeren Liste.
     */
    fun loadResults(context: Context): List<SessionResult> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val json = prefs.getString(KEY_RESULTS, null) ?: return emptyList()

        return try {
            val arr = JSONArray(json)
            val results = mutableListOf<SessionResult>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                results.add(sessionResultFromJson(obj))
            }
            results
        } catch (e: Exception) {
            // Robuste Fehlerbehandlung
            emptyList()
        }
    }

    /**
     * Speichert eine Liste von SessionResult-Objekten als JSON-Array.
     */
    fun saveResults(context: Context, results: List<SessionResult>) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()

        val arr = JSONArray()
        results.forEach { result ->
            arr.put(result.toJson())
        }

        editor.putString(KEY_RESULTS, arr.toString())
        editor.apply()
    }

    /**
     * Fügt ein neues Ergebnis an erster Stelle ein.
     * Falls die maximale Anzahl überschritten wird, werden ältere Einträge entfernt.
     */
    fun addResult(context: Context, newResult: SessionResult, maxEntries: Int = 20) {
        val current = loadResults(context).toMutableList()
        current.add(0, newResult) // Neuester Eintrag oben

        if (current.size > maxEntries) {
            val subList = current.subList(0, maxEntries)
            saveResults(context, subList)
        } else {
            saveResults(context, current)
        }
    }

    /**
     * Löscht den gesamten gespeicherten Verlauf.
     */
    fun clearResults(context: Context) {
        saveResults(context, emptyList())
    }
}



