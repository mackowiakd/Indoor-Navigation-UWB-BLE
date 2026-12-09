#pragma once
#include <Arduino.h>
#include <vector>
#include <string>
#include <mutex>
#include "kinematicFilter.h"

#define MAX_UWB_ANCHORS 10

extern bool isCalibrationCommand; //bez static mam error multiple definition of `isCalibrationCommand' in app_data.cpp and tag_master.cpp

// Struktura trzymająca adres MAC i jego aktualny dystans
//Prawdop wymaga MUTEXA dla asyn task BLE
struct BleDeviceData {
    std::string mac;
    float distance;
    unsigned long last_seen_ms; // Timestamp ostatniego widzenia, do usuwania duchow wylaczonych tagow
    float rssi_f ;        // NOWE: wygładzone RSSI
    uint16_t seq_num; //numer pakietu (avoid duplicates)
   
};
struct UwbDeviceData {
    uint8_t id;
    float distance;
    unsigned long last_seen_ms; // Timestamp ostatniego widzenia, do usuwania duchow wylaczonych kotwic
    uint8_t failed_attempts;
    uint8_t poll_sn;
};

class AppDataManager {
private:
    std::mutex dataMutex; // <--- STRAŻNIK PAMIĘCI RAM
    std::vector<UwbDeviceData> active_uwb_anchors;
    std::vector<BleDeviceData> target_ble_devices;
    std::vector<uint8_t> calibration_anchors; //osobna lista kotwic do kalibracji lokalizacji
    String calibration_response = "";

    public:
    void setCalibrationResponse(String res);
    String getCalibrationResponse();
    AppDataManager();
  
    int getActiveUwbAnchorCount() {
        return active_uwb_anchors.size();
    }   
    uint8_t getUwbAnchorId(int index);

    std::vector<BleDeviceData> getTargetBleDevices() {
        return target_ble_devices;
    }

    // --- Funkcje dla trybu kalibracji ---
    std::vector<uint8_t> getCalibrationAnchors() {
        std::lock_guard<std::mutex> lock(dataMutex);
        return calibration_anchors;
    }
    
    
    void clearCalibrationAnchors() {
        std::lock_guard<std::mutex> lock(dataMutex);
        calibration_anchors.clear();
    }
    // 1. GŁÓWNY PARSER (Rozcina "U:123;B:mac1,mac2")
    bool parseBlePayload(String payload);

    
    // 3. FUNKCJE dla espa
    bool isTargetBleDevice(const std::string& mac);
    void updateBleRssi(const std::string& mac, int rssi);
    void updateUwbDistance(uint8_t anchorId, float newDist, uint8_t poll_sn=0);

    // 4. GENERATOR PACZKI DO WYSYŁKI NA TELEFON
    String getAggregatedData();

    // Narzędzia
    void printCurrentState();
    void addBleTarget(const std::string& mac);
    bool hasBleTargets() {
        return !target_ble_devices.empty();
    }
    
};

// Globalna instancja dostępna wszędzie po zaincludowaniu nagłówka
extern AppDataManager appData;