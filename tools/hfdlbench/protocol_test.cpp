// HfdlProtocol checks on hand-built frames (CRCs computed here).
// Build: cl /EHsc /std:c++17 /I app/src/main/cpp tools/hfdlbench/protocol_test.cpp app/src/main/cpp/HfdlProtocol.cpp
#include <cmath>
#include <cstdio>
#include <string>
#include <vector>

#include "HfdlProtocol.h"

namespace {

void appendFcs(std::vector<uint8_t>& b, size_t from) {
    uint16_t crc = 0xFFFF;
    for (size_t i = from; i < b.size(); i++) {
        crc ^= b[i];
        for (int k = 0; k < 8; k++) crc = (crc & 1) ? static_cast<uint16_t>((crc >> 1) ^ 0x8408) : static_cast<uint16_t>(crc >> 1);
    }
    crc ^= 0xFFFF;
    b.push_back(static_cast<uint8_t>(crc & 0xFF));
    b.push_back(static_cast<uint8_t>(crc >> 8));
}

uint8_t rev(uint8_t b) {
    uint8_t r = 0;
    for (int i = 0; i < 8; i++) r = static_cast<uint8_t>(r | (((b >> i) & 1) << (7 - i)));
    return r;
}

uint32_t coord20(double deg) {
    long v = std::lround(deg / 180.0 * 0x7FFFF);
    return static_cast<uint32_t>(v) & 0xFFFFF;
}

// Frequency data HFNPDU: flight, position, time, one propagating frequency entry.
std::vector<uint8_t> frequencyData(const char* flight, double lat, double lon) {
    std::vector<uint8_t> h = {0xFF, 0xD5};
    for (int i = 0; i < 6; i++) h.push_back(static_cast<uint8_t>(flight[i]));
    uint32_t la = coord20(lat), lo = coord20(lon);
    h.push_back(static_cast<uint8_t>(la & 0xFF));
    h.push_back(static_cast<uint8_t>((la >> 8) & 0xFF));
    h.push_back(static_cast<uint8_t>(((la >> 16) & 0xF) | ((lo & 0xF) << 4)));
    h.push_back(static_cast<uint8_t>((lo >> 4) & 0xFF));
    h.push_back(static_cast<uint8_t>((lo >> 12) & 0xFF));
    uint32_t t = (18 * 3600 + 21 * 60) / 2;
    h.push_back(static_cast<uint8_t>(t & 0xFF));
    h.push_back(static_cast<uint8_t>(t >> 8));
    h.insert(h.end(), {0x06, 0x10, 0x00, 0x00, 0x00, 0x00});
    return h;
}

// Downlink MPDU from aircraft `acId` to station `gsId` with one LPDU.
std::vector<uint8_t> downlink(int gsId, int acId, const std::vector<uint8_t>& lpduBody) {
    std::vector<uint8_t> lpdu = lpduBody;
    appendFcs(lpdu, 0);
    std::vector<uint8_t> m = {static_cast<uint8_t>(0x01 | 0x02 | (1 << 2)), static_cast<uint8_t>(gsId),
                              static_cast<uint8_t>(acId), 0x00, 0x00, 0x00, static_cast<uint8_t>(lpdu.size() - 1)};
    appendFcs(m, 0);
    m.insert(m.end(), lpdu.begin(), lpdu.end());
    return m;
}

int failures = 0;

void expect(bool ok, const char* what, const std::string& text, const std::string& events) {
    if (!ok) {
        failures++;
        std::printf("FAIL: %s\n--- text:\n%s--- events:\n%s\n", what, text.c_str(), events.c_str());
    } else {
        std::printf("ok: %s\n", what);
    }
}

}  // namespace

int main() {
    HfdlProtocol proto;
    HfdlFrameInfo info;
    info.bitRate = 300;

    // Logon resume from an aircraft without an ID (255) to Hat Yai, ICAO 06A0E4, with its
    // frequency data: the position must reach the map under the ICAO address.
    {
        std::vector<uint8_t> body = {0x4F, rev(0x06), rev(0xA0), rev(0xE4)};
        std::vector<uint8_t> fd = frequencyData("QR0816", 25.25, 55.36);
        body.insert(body.end(), fd.begin(), fd.end());
        std::vector<uint8_t> frame = downlink(6, 255, body);
        std::string text, events;
        bool ok = proto.parse(frame.data(), frame.size(), info, text, events);
        expect(ok, "logon resume frame parses", text, events);
        expect(text.find("ICAO 06A0E4") != std::string::npos, "ICAO address", text, events);
        expect(text.find("Frequency data, flight QR0816") != std::string::npos, "frequency data shown", text, events);
        expect(events.find("P\t06A0E4\t06A0E4\tQR0816\t\t25.2") != std::string::npos &&
                   events.find("\t55.3") != std::string::npos,
               "position event keyed by ICAO", text, events);
    }

    // Performance data from a logged-on aircraft: south / west coordinates.
    {
        std::vector<uint8_t> body = {0x0D};
        std::vector<uint8_t> hf = frequencyData("BAW123", -12.5, -45.75);
        hf[1] = 0xD1;
        hf.resize(47, 0);
        body.insert(body.end(), hf.begin(), hf.end());
        std::vector<uint8_t> frame = downlink(7, 23, body);
        std::string text, events;
        bool ok = proto.parse(frame.data(), frame.size(), info, text, events);
        expect(ok && events.find("P\tAC23@7\t\tBAW123\t\t-12.5") != std::string::npos &&
                   events.find("\t-45.7") != std::string::npos,
               "performance data south-west position", text, events);
    }

    std::printf(failures ? "%d FAILED\n" : "all passed\n", failures);
    return failures ? 1 : 0;
}
