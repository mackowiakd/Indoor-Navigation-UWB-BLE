package com.polsl.bemyeyes.navigation
import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 1. Struktura pojedynczego wiersza logu
data class TelemetryLogEntry(
    val timestampMs: Long,
    val refX: Double?, // Zmienione z pojedynczego dystansu na współrzędne
    val refY: Double?,
    val calX: Double?,
    val calY: Double?,
    val measuredDistanceMeters: Double,
    val anchorId: String
)
//TODO: ui/action for inserting ref Points of path
class TelemetryLogger(private val context: Context) {
    @Volatile var isLogging = false
        private set

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var logChannel: Channel<TelemetryLogEntry>? = null
    private var eventChannel: Channel<String>? = null


    var currentSessionFile: File? = null
    var currentEventsFile: File? = null

    fun startLogging(isStatic: Boolean) {
        if (isLogging) return
        isLogging = true

        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val prefix = if (isStatic) "uwb_static" else "uwb_continuous"
        val dir = context.getExternalFilesDir(null)
        val file = File(dir, "${prefix}_telemetry_$ts.csv").also { currentSessionFile = it }
        val evFile = File(dir, "${prefix}_events_$ts.csv").also { currentEventsFile = it }

        // NOWE kanały na każdą sesję (zamknięty kanał nie wraca do życia)
        val ch = Channel<TelemetryLogEntry>(Channel.UNLIMITED).also { logChannel = it }
        val ev = Channel<String>(Channel.UNLIMITED).also { eventChannel = it }

        scope.launch {
            BufferedWriter(FileWriter(file, true)).use { w ->
                w.write("Timestamp_ms,Ref_X,Ref_Y,Cal_X,Cal_Y,Measured_Distance_m,Anchor_ID\n"); w.flush()
                for (e in ch) {
                    w.write("${e.timestampMs},${e.refX ?: ""},${e.refY ?: ""},${e.calX ?: ""},${e.calY ?: ""}," +
                            "${e.measuredDistanceMeters},${e.anchorId}\n")
                    w.flush()
                }
            }
        }
        scope.launch {
            BufferedWriter(FileWriter(evFile, true)).use { w ->
                w.write("Timestamp_ms,Type,Pos_X,Pos_Y,Move_X,Move_Y,Forward_m,Lateral_m,DeadZone,Text\n"); w.flush()
                for (line in ev) { w.write(line); w.write("\n"); w.flush() }
            }
        }
    }

    fun logDataRow(refX: Double?, refY: Double?, measuredDist: Double, anchorId: String,
                   calculatedPose: Pair<Double, Double>) {
        if (!isLogging) return
        logChannel?.trySend(TelemetryLogEntry(System.currentTimeMillis(), refX, refY,
            calculatedPose.first, calculatedPose.second, measuredDist, anchorId))
    }

    /** Zdarzenie: komunikat POI, decyzja okna mijania, start/koniec TTS itp. */
    @JvmOverloads
    fun logEvent(type: String, text: String = "",
                 posX: Double? = null, posY: Double? = null,
                 moveX: Double? = null, moveY: Double? = null,
                 forward: Double? = null, lateral: Double? = null,
                 deadZone: Boolean? = null) {
        if (!isLogging) return
        val safeText = text.replace("\"", "'")
        eventChannel?.trySend(
            "${System.currentTimeMillis()},$type,${f(posX)},${f(posY)},${f(moveX)},${f(moveY)}," +
                    "${f(forward)},${f(lateral)},${deadZone ?: ""},\"$safeText\""
        )
    }

    // Locale.US: polski locale dałby przecinek dziesiętny i rozbił CSV
    private fun f(v: Double?) = v?.let { String.format(Locale.US, "%.3f", it) } ?: ""


    fun stopLogging() {
        if (!isLogging) return
        isLogging = false
        logChannel?.close()
        eventChannel?.close()

    }
}