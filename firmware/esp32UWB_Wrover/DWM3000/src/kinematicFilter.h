#pragma once
#include <Arduino.h>

//RSSI-based kinematic filter for UWB distance measurements

const int TX_POWER = -60;
const float N_FACTOR = 2.5;

const float BLE_TAU_S = 0.5f;   // stała czasowa wygładzania RSSI

inline float calculateDistance(float rssi) {
    return pow(10.0, ((float)TX_POWER - rssi) / (10.0 * N_FACTOR));
}

//uwb filter, który będzie działał na tagu i "odchudzał" strumień danych z DW3000, żeby nie wysyłać co 100ms surowych pomiarów, tylko np. co 300ms już przefiltrowane i uśrednione dane do BLE.
class SmartUWBFilter {
  private:
    float max_speed_mps;     // Maksymalna prędkość w metrach na sekundę (m/s)
    uint32_t report_interval_ms; // Co ile milisekund wysyłać paczkę po BLE?
    
    float aggregated_sum = 0;
    int valid_count = 0;
    
    float last_accepted_dist = -1.0;
    uint32_t last_accepted_time = 0;
    uint32_t last_report_time = 0;
    int consecutive_rejects = 0;

    // Dodatkowe zmienne do debugowania i statystyk
    uint32_t st_raw = 0, st_rej = 0, st_rep = 0;
    double   st_age_sum = 0;          // suma "wieku" danych w raportach [ms]
    uint32_t st_max_gap = 0, st_last_rep = 0;
    double   win_time_sum = 0;        // suma czasów pomiarów w bieżącym oknie


  public:
    // Konstruktor: ustalamy np. 3.0 m/s (szybki chód) i raportowanie co 250ms (4Hz)
    SmartUWBFilter(float max_speed = 3.0, uint32_t interval_ms = 250) {
        max_speed_mps = max_speed;
        report_interval_ms = interval_ms;
    }
    void printStats(uint8_t id) {
    Serial.printf("UWB-STAT,0x%04X,raw=%lu,rej=%lu,rep=%lu,age_ms=%.0f,max_gap_ms=%lu\n",
        id, st_raw, st_rej, st_rep, st_rep ? st_age_sum / st_rep : 0.0, st_max_gap);
    st_raw = st_rej = st_rep = 0; st_age_sum = 0; st_max_gap = 0;
}

    // Dodawanie nowego surowego pomiaru
    void addRawMeasurement(float new_dist) {
        uint32_t current_time = millis();
        st_raw++;

        // 1. Pierwszy pomiar po włączeniu prądu -> akceptujemy w ciemno
        if (last_accepted_dist < 0) {
            // dodac warunek ze np last_report_time>0 wiec znaczy ze urzadzenie bylo ale juz z jakiegos powocu jest niedostp -> zwracamy -1 i wtedy tag master wywoluje delete na tej kotwicy
            acceptMeasurement(new_dist, current_time);
            return;
        }

        // 2. Ograniczenie Kinematyczne (Obliczamy prędkość między pomiarami)
        float delta_time_s = (current_time - last_accepted_time) / 1000.0;
        if (delta_time_s <= 0.001) delta_time_s = 0.001; // Zabezpieczenie na wypadek super-szybkich pętli
        
        float speed = abs(new_dist - last_accepted_dist) / delta_time_s;

        // 3. Filtracja błędów
        if (speed > max_speed_mps) {
            consecutive_rejects++;
           
            Serial.printf("[FILTR] Odrzucono anomalię: %.2f m. Predkość z rzędu: %.1f m/s\n", new_dist, speed);
            
            // Anti-Lockup: Jeśli 4 razy z rzędu pomiar przekracza prędkość, 
            // to znaczy że to nie błąd, tylko ktoś przestawił tag fizycznie. Resetujemy.
            if (consecutive_rejects >= 4) {
                Serial.println("[FILTR] Reset! Nowa prawdziwa pozycja.");
                acceptMeasurement(new_dist, current_time);
            }
            st_rej++;
            return; // Odrzucamy outliera, wychodzimy z funkcji
        }

        // 4. Jeśli tu doszliśmy, pomiar jest zgodny z fizyką!
        acceptMeasurement(new_dist, current_time);
    }

    // Funkcja do "Odchudzania" - mówi nam, czy nadszedł czas wysłać zbitą paczkę
    bool isReadyToReport(float &out_averaged_distance) {
        if (millis() - last_report_time >= report_interval_ms && valid_count > 0) {
            out_averaged_distance = aggregated_sum / valid_count; // Zwracamy średnią z poprawnych
 
             // --- statystyki (PRZED zerowaniem) ---
            uint32_t now = millis();
            st_age_sum += now - win_time_sum / valid_count;
            if (st_last_rep) st_max_gap = max(st_max_gap, now - st_last_rep);
            st_last_rep = now; st_rep++;
            win_time_sum = 0;
            // -------------------------------------

            // Czyszczenie agregatora na kolejną rundę
            aggregated_sum = 0;
            valid_count = 0;
            last_report_time = millis();
            return true;
        }
        return false; // Jeszcze nie czas
    }

  private:
    void acceptMeasurement(float dist, uint32_t time) {
        last_accepted_dist = dist;
        last_accepted_time = time;
        aggregated_sum += dist;
        valid_count++;
        consecutive_rejects = 0;
        win_time_sum += time;
    }
};

