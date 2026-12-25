#pragma once

#include <cstddef>
#include <cstdint>
#include <map>
#include <string>

// Reception details of one HFDL frame, for the text output.
struct HfdlFrameInfo {
    int bitRate = 0;        // user data rate: 300, 600, 1200 or 1800 bit/s
    bool doubleSlot = false;
    float snrDb = 0.0f;     // from the training symbols
    float freqErrHz = 0.0f; // offset of the signal from the marker
};

// HFDL ground station (system table, version 52).
struct HfdlGroundStation {
    int id;
    const char* name;
    double lat, lon;
};

// Parses decoded HFDL frames (SPDU squitters, MPDU / LPDU / HFNPDU, ACARS, ADS-C basic reports)
// into readable text and map events. Not thread-safe (the decoder calls it under its lock).
//
// Map events, one per line, fields separated by tabs:
//   G  gsId                                   ground station heard
//   P  key icao flight reg lat lon gsId src   aircraft position (src: PERF, FREQ or ADS-C)
//   I  key icao flight reg gsId               aircraft heard, no position
//   L  oldKey icao                            "AC<id>@<gs>" turned out to be this ICAO address
// key: the ICAO address (6 hex digits) when known, otherwise "AC<id>@<gs>"; icao may be empty.
class HfdlProtocol {
public:
    // Returns true if the frame passed its CRC. Text lines (ending in '\n') go to `text`,
    // map events to `events`.
    bool parse(const uint8_t* buf, size_t len, const HfdlFrameInfo& info, std::string& text,
               std::string& events);
    void clear();

    static const HfdlGroundStation* groundStation(int id);
    static const HfdlGroundStation* groundStations(int& count);

private:
    bool parseSpdu(const uint8_t* buf, size_t len, const std::string& prefix, std::string& text,
                   std::string& events);
    bool parseMpdu(const uint8_t* buf, size_t len, const std::string& prefix, std::string& text,
                   std::string& events);
    void parseLpdu(const uint8_t* buf, size_t len, bool downlink, int gsId, int acId,
                   const std::string& head, std::string& text, std::string& events);
    // icaoHint: the aircraft's ICAO address when the LPDU carries it (logons), otherwise empty.
    std::string parseHfnpdu(const uint8_t* buf, size_t len, bool downlink, int gsId, int acId,
                            std::string& events, const std::string& icaoHint = std::string());
    std::string parseAcars(const uint8_t* buf, size_t len, bool downlink, int gsId, int acId,
                           std::string& events, const std::string& icaoHint = std::string());

    std::string aircraftKey(int gsId, int acId) const;
    std::string icaoOf(int gsId, int acId) const;
    void learnIcao(int gsId, int acId, uint32_t icao, std::string& events);

    std::map<int, uint32_t> acIcao_;  // (gsId << 8 | acId) -> ICAO address, from logon confirms
};
