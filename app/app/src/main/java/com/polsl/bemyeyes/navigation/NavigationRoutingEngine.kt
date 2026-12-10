package com.polsl.bemyeyes.navigation

import com.polsl.bemyeyes.navigation.dataBase.BuildingTopologyDatabase
import com.polsl.bemyeyes.navigation.dataBase.IoTDevice
import com.polsl.bemyeyes.navigation.dataBase.NavigationTarget
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import java.util.Locale

/**
 * Silnik analizujący stany przejść grafu budynku oraz dystrybuujący komendy głosowe.
 */
class NavigationRoutingEngine(
    private val buildingTopologyDB: BuildingTopologyDatabase,
    private val speechService: AccessibilitySpeechService, // Upewnij się, że ta klasa istnieje
    private val telemetryLogger: TelemetryLogger,
    private val onLocationChanged: ((Int) -> Unit)? = null //callback o zmienie locationID
//arg wich positioning algo?
) {

    // 1. STANY SILNIKA NAWIGACJI
    // Współrzędne historyczne użytkownika
    private var previousX: Double? = null
    private var previousY: Double? = null
    private var CurrentX: Double=0.0
    private var CurrentY: Double=0.0
    private var moveDx: Double =0.0
    private var moveDy: Double =0.0

    private val HEADING_MIN_STEP_M = 0.4
    private val PASS_LATERAL_MAX_M = 1.5
    private val PASS_FORWARD_MIN_M = 0.0
    private val PASS_FORWARD_MAX_M = 1.5
    private var vLength: Double = 0.0

    // ID urządzeń, które już minęliśmy w tej sesji (żeby nie powtarzać komunikatu co 3 sekundy)
    private val announcedPoisInStep = mutableSetOf<String>()
    private var currentTarget: NavigationTarget? = null
    private var lastPosition: Pair<Double, Double>? = null   // pole klasy, nie zmienna lokalna

    private var lastArrivalAnnouncementTimeMs = 0L   // Kiedy ostatnio powiedziano "Cel osiągnięty / Jesteś przed..."
    private var lastProximityAnnouncementTimeMs = 0L // Kiedy ostatnio powiedziano "Zbliżasz się..."

    // Stała konfiguracja: 6 sekund przerwy między powtórzeniami tego samego alertu
    private val TARGET_ZONE_COOLDOWN_MS = 6000L
    private var lastAnnouncedDistanceInt = -1

    //--zmienne stanu (przsylanie listy urzadzen do espa) --
    var currentLocationId: Int? = null // Gdzie aktualnie jestem? (do Cold Startu)
    var onPositionUpdated: ((Double, Double) -> Unit)? = null
    private var lastTransitionTime: Long = 0  // Kiedy ostatnio zmieniliśmy strefę?

    // Ustawienia systemu
    private val COOLDOWN_MS = 4000L // 4 sekundy blokady po zmianie strefy (żeby wyjść z progu)
    private val TRIGGER_THRESHOLD = 2 // Zmiana strefy następuje dopiero, gdy podejdziemy bliżej niż na 2 metry
    // --- ZMIENNE WATCHDOGA ---
    private var watchdogJob: Job? = null
    private var lastTargetSignalTime: Long = 0L
    // Pamięta ostatnio zmierzony dystans do każdej kotwicy
    private val latestAnchorDistances = mutableMapOf<IoTDevice,Double >()
    private val lastAnnouncedTimeMap = mutableMapOf<String, Long>()
    private val COOLDOWN_TIME_MS = 10000L // 10 sekund blokady
    private val lastSeq = HashMap<String, Int>() //analiza nr pakietow sek uwb (new?)
    var useLeastSquares: Boolean = true
    var onTargetReached: (() -> Unit)? = null

    private val lastSeenMs = mutableMapOf<String, Long>()
    private val PRESENCE_TIMEOUT_MS = 10_000L
    private val lastBleLogged = HashMap<String, Double>()
    private val BLE_N_FACTOR = 2.1          // zależy od pomieszczenia, nie od taga
    private val BLE_TX_DEFAULT = -60.0      // gdy tag nie ma TX w bazie


    private fun isAlive(mac: String): Boolean =
        System.currentTimeMillis() - (lastSeenMs[mac] ?: 0L) < PRESENCE_TIMEOUT_MS

    // =========================================================================
    // AKCJE UŻYTKOWNIKA (Wywoływane z MainActivity po kliknięciu przycisku)
    // =========================================================================

    fun getCurrentDistancesSnapshot(): Map<String, Double> {   // for telemetryLogger
        // Zwraca słownik: Adres MAC -> Zmierzony dystans
        return latestAnchorDistances.entries.associate { it.key.macAddress to it.value }
    }
    fun getCurrentPositionSnapshot(): Pair<Double, Double> {   // for telemetryLogger
        // Zwraca słownik: Adres MAC -> Zmierzony dystans
        return Pair(CurrentX,CurrentY)
    }

    fun clearCurrentTarget() {
        currentTarget = null
        lastArrivalAnnouncementTimeMs = 0L
        lastProximityAnnouncementTimeMs = 0L
        lastAnnouncedDistanceInt = -1
        resetMovementHistory()
    }
    // 🔥 WAŻNE: Funkcja resetująca pozycję wywoływana przy setNavigationTarget oraz clearCurrentTarget!
    fun resetMovementHistory() {
        previousX = null
        previousY = null
        vLength = 0.0
        moveDx = 0.0
        moveDy = 0.0
        announcedPoisInStep.clear()
        latestAnchorDistances.clear()
    }
    fun setNavigationTarget(target: NavigationTarget) {
        // RESETUJEMY FLAGI PRZY WYBORZE NOWEGO CELU!
        //brak COLD start- > target null usatwiamy makro w
        lastArrivalAnnouncementTimeMs = 0
        lastProximityAnnouncementTimeMs = 0

        lastAnnouncedDistanceInt = -1
        currentTarget = target
        resetMovementHistory()
        lastTargetSignalTime = System.currentTimeMillis() // Resetujemy czas!

        if (target.isMacroTarget) {
            speechService.announceImportant("Rozpoczynam nawigację do strefy: ${target.name}.")
        } else {
            speechService.announceImportant("Szukam precyzyjnie: ${target.name}.")
        }
        startSignalWatchdog()
    }

    private fun startSignalWatchdog() {
        watchdogJob?.cancel() // Ubijamy starego watchdoga (jeśli użytkownik szybko kliknął inny cel)

        watchdogJob = CoroutineScope(Dispatchers.Main).launch {
            // Pętla kręci się tak długo, jak mamy cel i do niego nie dotarliśmy
            while (currentTarget != null ) {
                delay(8000) // Usypiamy w tle na 8 sekund

                val timeSinceLastSignal = System.currentTimeMillis() - lastTargetSignalTime

                // Jeśli minęło więcej niż 8 sekund bez żadnego piku z BLE/UWB
                if (timeSinceLastSignal >= 8000) {
                    speechService.announceBackground("Sygnał słaby lub poza zasięgiem. Zrób kilka kroków.")
                }
            }
        }
    }
    private fun resetZoneState() {
        latestAnchorDistances.clear()
        lastSeq.clear()
        previousX = null; previousY = null
        vLength = 0.0; moveDx = 0.0; moveDy = 0.0
        announcedPoisInStep.clear()
    }

    /** RAZ na każdą nową pozycję, w processNewTelemetryData po bramce seq. */
    private fun updateHeading(x: Double, y: Double) {

        // Jeśli nie ma historii, zapisujemy obecny punkt i czekamy na kolejną paczkę danych
        if (previousX == null || previousY == null) {
            previousX = x
            previousY = y
            return
        }
        CurrentX=x
        CurrentY=y

        // Wektor Twojego ruchu: skąd-dokąd (v)
        moveDx = x - previousX!!
        moveDy = y - previousY!!
        vLength = Math.hypot(moveDx, moveDy)


    }
    private fun checkMacroArrival() {
        val t = currentTarget ?: return
        if (t.isMacroTarget && t.locationId == currentLocationId) {
            speechService.announceImportant("Jesteś w strefie: ${t.name}. Wybierz teraz dokładny cel z listy.")
            currentTarget = null
            watchdogJob?.cancel()
            onTargetReached?.invoke() // żeby UI zdjęło nazwę celu
        }
    }
    /** RSSI (dBm, po filtrze EMA na ESP) -> odległość w m, z TX danego taga z bazy. */
    fun bleRssiToDistance(mac: String, rssi: Double): Double {
        val tx = buildingTopologyDB.getDeviceByMac(mac)?.txPower ?: BLE_TX_DEFAULT
        return Math.pow(10.0, (tx - rssi) / (10.0 * BLE_N_FACTOR))
    }

    private fun logPoi(type: String, text: String, rel: RelativePosition, x: Double, y: Double) {
        telemetryLogger.logEvent(type, text, x, y, moveDx, moveDy,
            rel.forwardDistance, rel.lateralDistance, rel.isDeadZone)
    }
    // =============================================================
    // Analiza iloczynu wektorowego pod kątem lewej/prawej strony
    //==========================================================
    private fun evaluatePassingObjects2D(currentX: Double, currentY: Double) {


        // Filtrowanie szumu: jeśli użytkownik stoi w miejscu, nie wyliczamy kierunku
        if (vLength < HEADING_MIN_STEP_M) return

        // Pobieramy z bazy wszystkie cele mikro (POI) dla obecnej strefy -> opcja rozszerzenia na Macro anchros
        val activePOIs = buildingTopologyDB.getMicroTargets(currentLocationId)
        val currentTime = System.currentTimeMillis() // Pobieramy aktualny czas

        for (target in activePOIs) {

            val mac = target.associatedMac ?: continue
            val device = buildingTopologyDB.getDeviceByMac(mac) ?:  continue
            if (!isAlive(device.macAddress)) continue

            // wyciągamy współrzędne 2D z obiektu device!
            val poiX = device.globalX ?: continue
            val poiY = device.globalY ?: continue
            // Wektor do obiektu
            val relPos = calculateRelativePosition(moveDx, moveDy, poiX - currentX, poiY - currentY)


            if (relPos.lateralDistance <= PASS_LATERAL_MAX_M && relPos.forwardDistance in PASS_FORWARD_MIN_M..PASS_FORWARD_MAX_M) {

                val lastTime = lastAnnouncedTimeMap[mac] ?: 0L
                val reason = when {
                    currentTime - lastTime < COOLDOWN_TIME_MS -> "SKIP_COOLDOWN"
                    announcedPoisInStep.contains(mac)         -> "SKIP_ALREADY"
                    else -> null
                }
                if (reason != null) {
                    logPoi(reason, target.name, relPos, currentX, currentY)
                    continue
                }

                val text = when {
                    relPos.isDeadZone && relPos.forwardDistance > 0 -> "${target.name} na przeciwko Ciebie"
                    relPos.isDeadZone && relPos.forwardDistance < 0 -> "${target.name} za Tobą"
                    relPos.isDeadZone -> null
                    else -> "Mijasz ${target.name} po Twojej ${relPos.side} stronie."
                } ?: continue

                logPoi("POI_ANNOUNCE", text, relPos, currentX, currentY)
                speechService.announceBackground(text)
                announcedPoisInStep.add(mac)
                lastAnnouncedTimeMap[mac] = currentTime
            } else {
                // Gdy użytkownik oddali się od obiektu, usuwamy go z listy ogłoszonych,
                // żeby system mógł go ogłosić, gdy użytkownik będzie wracał korytarzem
                if (relPos.forwardDistance < -1.5 || relPos.lateralDistance > 5.0) {
                    announcedPoisInStep.remove(target.associatedMac)
                    logPoi("POI_REARM", target.name, relPos, currentX, currentY)
                }
            }
        }

        // Aktualizacja historii
        previousX = currentX
        previousY = currentY
    }
    // =========================================================================
    // AKCJE Z BLUETOOTHA (Wywoływane przez BleConnectionManager setki razy)
    // =========================================================================
    fun processScannedDevice(macAddress: String, distance: Double): List<IoTDevice>? {

        // 1. Szukamy, czy to urządzenie z Cache'u? ( w senie czy nie zlapalismy silnego sygnalu (przy cold start) z np kogos sluchawek BT -> zwraca null
        val scannedDev = buildingTopologyDB.cachedDevices.find { it.macAddress == macAddress } ?: return null

        // Sprawdzamy, czy urządzenie, które usłyszeliśmy, wymusza zmianę lokalizacji
        // Dzieje się tak podczas ZIMNEGO STARTU (currentLocationId == null)
        // LUB gdy złapaliśmy Trigger w windzie
        if (currentLocationId != scannedDev.locationId) {
            // 3. HISTEREZA: Czy przekroczyliśmy fizyczny próg nowej strefy?
            val currentTime = System.currentTimeMillis()


            if(currentLocationId == null){
                // Zwracamy listę nowych urządzeń OD RAZU (pierwsze uruchomienie)
                currentLocationId = scannedDev.locationId
                println("nowa LOKALIZACJI : $currentLocationId")
                //zapis czasu na kolejne pomiary
                lastTransitionTime = currentTime

                onLocationChanged?.invoke(currentLocationId!!) //CALLBACK DLA COLD STARTU!
                checkMacroArrival()
                return buildingTopologyDB.getDevicesForLocation(currentLocationId!!)
            }

            if (distance > TRIGGER_THRESHOLD) {
                return null // Widzimy nową strefę z daleka, ale jeszcze do niej nie weszliśmy.
            }

            // COOLDOWN: Ochrona przed szamotaniem (Ping-Pongiem) w drzwiach

            if (currentTime - lastTransitionTime < COOLDOWN_MS) {
                return null // Jesteśmy w trakcie "zamrożenia" po poprzedniej zmianie.
            }
            //ZMIENIAMY STREFĘ NA NOWĄ

            lastTransitionTime = currentTime
            currentLocationId = scannedDev.locationId
            resetZoneState()
            onLocationChanged?.invoke(currentLocationId!!)
            checkMacroArrival()
            return buildingTopologyDB.getDevicesForLocation(currentLocationId!!)

        }

        return null
    }

    // =========================================================================
    // AKCJE Z BLUETOOTHA (Logika mijania i dotarcia)
    // =========================================================================
    fun processNewTelemetryData(macAddress : String,distanceOrRssi: Double, seq: Int? = null, rssi: Double? = null ) {

        var myPosition: Pair<Double, Double>? = null //local var (just to calc pos not to store it!)
        // 1. Zidentyfikuj, co usłyszało ESP32
        val detectedDevice = buildingTopologyDB.getDeviceByMac(macAddress) ?: return
        //TODO - seq numbers also for ble tags (they are way slower in adverstisng than tag Notify sends them)
        if (seq != null) {
            if (lastSeq[detectedDevice.macAddress] == seq)
                return;
        lastSeq[detectedDevice.macAddress] = seq }
        lastSeenMs[detectedDevice.macAddress] = System.currentTimeMillis() //for is alive check

        // z seq: bramka wyżej już odrzuciła powtórki, logujemy każdy nowy pakiet
        // bez seq (stary firmware): logujemy tylko przy zmianie wartości
        val isNew = seq != null || lastBleLogged[macAddress] != distanceOrRssi
        if (isNew) {
            lastBleLogged[macAddress] = distanceOrRssi
            val seqTxt = seq?.let { "@$it" } ?: ""
            val rssiTxt = rssi?.let { " rssi=${"%.1f".format(Locale.US, it)}" } ?: ""
            telemetryLogger.logEvent(
                "BLE_RX",
                "$macAddress=${"%.2f".format(Locale.US, distanceOrRssi)}$seqTxt$rssiTxt"
            )
        }

        //pozycjonowanie
        if (detectedDevice.deviceType == "UWB_ANCHOR") {
            // Aktualizujemy ostatnią znaną odległość od tej kotwicy
            latestAnchorDistances[detectedDevice] = distanceOrRssi
             // Szukamy, ile z naszych "usłyszanych" kotwic ma fizyczne współrzędne w bazie
            val points =  mutableListOf<RangedPoint>()
            for ((deviceInMap, dist) in latestAnchorDistances) {
                if (deviceInMap.globalX != null && deviceInMap.globalY != null) {
                    points.add(RangedPoint(deviceInMap.globalX, deviceInMap.globalY, dist))
                }
            }

            // Jeśli widzimy przynajmniej 3 kotwice (albo 2, jeśli użyjesz strategii korytarzowej)
            if (points.size >= 2) {
                val strategy: PositioningStrategy = if (points.size == 2) {
                    TwoAnchorCorridorPositioningStrategy() // Uruchomi się podczas Twoich testów 1D
                } else  {
                    if (useLeastSquares) {
                        LeastSquaresStrategy()
                    } else {
                        TrilaterationStrategy() // Klasyczna trilateracja geometryczna (upewnij się, że klasa tak się nazywa lub użyj swojej nazwy)
                    }
                }

               myPosition = strategy.calculatePosition(points) // send to map ploting
                if (myPosition != null) {

                    lastPosition = myPosition
                    updateHeading(myPosition.first, myPosition.second)
                    evaluatePassingObjects2D(CurrentX, CurrentY) //jako arg przesylac liste urzadzen -> micro/macro/micro&macro/
                    onPositionUpdated?.invoke(myPosition.first, myPosition.second)
                    // 2. LOGOWANIE CIĄGŁE (Test w ruchu) Przekazujemy null jako współrzędne referencyjne, bo użytkownik idzie.
                    telemetryLogger.logDataRow(
                        refX = null,
                        refY = null,
                        measuredDist = distanceOrRssi,
                        anchorId = macAddress,
                        calculatedPose  = Pair(CurrentX,CurrentY)

                    )
                }
            }
        }
        // 2. LOGIKA DOTARCIA DO CELU (Czy jestem blisko tego, co zaklikałem w UI?)
        val pos = lastPosition // wysylamy z last Known position a nie ta dopiero wyliczona myPosition bo jesli device!=UWB_ANCHOR to jej nigdy nie ma
        if (currentTarget != null && pos !=null) {

            if (currentTarget!!.isMacroTarget ) {
              checkMacroArrival()


            } else {
                // TRYB MIKRO: Mierzymy odległość tylko do JEDNEGO konkretnego adresu MAC
                if (macAddress == currentTarget!!.associatedMac) {
                    announceDistanceProgress(detectedDevice,distanceOrRssi, pos.first, pos.second )
                }
            }
        }
        // 3. LOGIKA MIJANIA INNYCH OBIEKTÓW (Eksploracja tła) -> wswzytko teraz w evaluatePassingObjects2D

    }

    // =========================================================================
    // FUNKCJE POMOCNICZE AUDIO
    // =========================================================================
    private fun announceDistanceProgress(device: IoTDevice,distance: Double, currentX: Double, currentY: Double) {
        val distanceInt = distance.roundToInt()
        val dest = currentTarget ?: return // Używamy nowej zmiennej currentTarget!
        val currentTime = System.currentTimeMillis()

        lastTargetSignalTime = currentTime // tzn ze dostalismy syganl z targetu

        //val device = buildingTopologyDB.getDeviceByMac(IoTDevice.associatedMac ?: "")
        // wyciągamy współrzędne 2D z obiektu device!
        val poiX = device.globalX?:(0.0)
        val poiY = device.globalY?:(0.0)
        // Wektor do obiektu
        val poiDx = poiX - currentX
        val poiDy = poiY - currentY
        val relPos=calculateRelativePosition(moveDx, moveDy, poiDx, poiDy)

         if (device.deviceType == "BLE_BEACON") { //dodac logie z passing2D (orientacja przestrzenna)
            // =======================================================
            // ŚCIEŻKA BLE: Logika rozmyta (Brak odliczania metrów!)
            // =======================================================

            // Bariera 1: Cel osiągnięty (Bardzo mocny sygnał BLE)
            if (distance <= 1.5 ) {
                if (currentTime - lastArrivalAnnouncementTimeMs > TARGET_ZONE_COOLDOWN_MS) {
                    lastArrivalAnnouncementTimeMs = currentTime
                    speechService.announceImportant("Cel odnaleziony. Jesteś przy: ${dest.name}")

                    return
                }
            }

            // Bariera 2: Strefa pobliża (Zaczynamy łapać sygnał BLE)
            // Wymaga dodania małej flagi 'nearAnnounced' (lub użycia reachAnnounced10 w nowym celu)
            if (distance > 1.5 && distance <= 4.0 ) {
                if (currentTime - lastProximityAnnouncementTimeMs > TARGET_ZONE_COOLDOWN_MS) {
                    lastProximityAnnouncementTimeMs = currentTime
                    speechService.announceBackground("Zbliżasz się do: ${dest.name}")
                }
            }
        }
        // zaraz po gałęzi BLE_BEACON, PRZED bramką vLength:
        if (device.deviceType == "UWB_ANCHOR" && distance <= 1.0) {
            if (currentTime - lastArrivalAnnouncementTimeMs > TARGET_ZONE_COOLDOWN_MS) {
                lastArrivalAnnouncementTimeMs = currentTime
                speechService.announceImportant("Dotarłeś do celu: ${dest.name}")
            }
            return
        }

        // Filtrowanie szumu: jeśli użytkownik stoi w miejscu, nie wyliczamy kierunku
        if (vLength < HEADING_MIN_STEP_M) return



        if (device.deviceType == "UWB_ANCHOR") {
            // =======================================================
            // ŚCIEŻKA UWB: Dokładne odliczanie metrow
            if (distance <= 1.5) {
                if (currentTime - lastArrivalAnnouncementTimeMs > TARGET_ZONE_COOLDOWN_MS) {
                    lastArrivalAnnouncementTimeMs = currentTime

                    if (dest.isMacroTarget) {
                        // Jeśli szliśmy do pokoju:
                        speechService.announceImportant("Jesteś w strefie: ${dest.name}. Wybierz teraz dokładny cel z listy.")
                    } else {
                        // Jeśli w przyszłości podepniesz pod UWB cel mikro (np. konkretne biurko z kotwicą):
                        if (relPos.isDeadZone){
                            if(relPos.forwardDistance>0)
                                speechService.announceBackground(" ${dest.name} na przeciwko Ciebie za ${distanceInt} ${getMeterSpelling(distanceInt)}")

                        }
                        else{
                            speechService.announceImportant("Dotarłeś do celu.  ${dest.name} jest po ${relPos.side} stronie.")

                        }
                    }
                    //currentTarget = null //  logika powtarzania wtdty mija sie z zalozeniem
                    return
                }
            }

            // Scenariusz: Zbliżanie się  zostawiamy bez podzialu na device type -bo kotwice tez moga byc micro
            if (distance > 1.5) {
                //wspolny czas (cooldown) od ostatniego komunikatu
                if (currentTime - lastProximityAnnouncementTimeMs > TARGET_ZONE_COOLDOWN_MS) {

                    if (distanceInt <= 10) {
                        if (distanceInt != lastAnnouncedDistanceInt ) {
                            if (relPos.isDeadZone){
                                if(relPos.forwardDistance>0)
                                    speechService.announceBackground(" ${dest.name} na przeciwko Ciebie za $distanceInt ${getMeterSpelling(distanceInt)}")

                            }
                                // Przerywamy dalszą analizę (lewo/prawo) dla tego obiektu, bo już o nim powiedzieliśmy
                            else{
                                 speechService.announceBackground("$distanceInt ${getMeterSpelling(distanceInt)} do ${dest.name} po stronie ${relPos.side}")
                            }
                            lastAnnouncedDistanceInt = distanceInt
                            lastProximityAnnouncementTimeMs = currentTime
                        }
                    } else {
                        // Jesteśmy daleko (>10m): Zaokrąglamy do 5 metrów

                        val roundedTo5 = (distanceInt / 5) * 5
                        if (roundedTo5 != lastAnnouncedDistanceInt && distanceInt % 5 == 0) {
                            speechService.announceBackground(
                                "$roundedTo5 ${
                                    getMeterSpelling(
                                        roundedTo5
                                    )
                                }"
                            )
                            lastAnnouncedDistanceInt = roundedTo5
                            // Czas aktualizujemy TYLKO wtedy, gdy apka naprawdę coś powiedziała!
                            lastProximityAnnouncementTimeMs = currentTime

                        }
                    }
                }
            }
        }


        // Aktualizacja historii
        previousX = currentX
        previousY = currentY
    }

    private fun getMeterSpelling(count: Int): String {
        if (count == 1) return "metr"
        val lastDigit = count % 10
        val lastTwoDigits = count % 100

        return if (lastDigit in 2..4 && lastTwoDigits !in 12..14) {
            "metry"
        } else {
            "metrów"
        }
    }
}