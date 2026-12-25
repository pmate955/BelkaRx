#include "HfdlProtocol.h"

#include <cmath>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <vector>

// Message layouts follow ARINC 753 / ICAO Doc 9741 as implemented by dumphfdl and libacars
// (frame formats, field positions and coordinate scaling).

namespace {

const HfdlGroundStation kGroundStations[] = {
    {1, "San Francisco, California", 38.384587, -121.759647},
    {2, "Molokai, Hawaii", 21.184428, -157.186846},
    {3, "Reykjavik, Iceland", 63.847168, -22.455754},
    {4, "Riverhead, New York", 40.881922, -72.63762},
    {5, "Auckland, New Zealand", -37.015757, 174.809637},
    {6, "Hat Yai, Thailand", 6.937536, 100.388451},
    {7, "Shannon, Ireland", 52.744089, -8.926752},
    {8, "Johannesburg, South Africa", -26.129658, 28.206078},
    {9, "Barrow, Alaska", 71.25849, -156.577447},
    {10, "Muan, South Korea", 35.032377, 126.238644},
    {11, "Albrook, Panama", 9.084681, -79.373969},
    {13, "Santa Cruz, Bolivia", -17.671199, -63.157088},
    {14, "Krasnoyarsk, Russia", 56.152603, 92.583337},
    {15, "Al Muharraq, Bahrain", 26.308529, 50.472318},
    {16, "Agana, Guam", 13.488833, 144.828233},
    {17, "Canarias, Spain", 27.960945, -15.405608},
};

// CRC-16-CCITT, reflected (0x8408), init 0xFFFF, inverted; sent low byte first.
bool fcsOk(const uint8_t* buf, size_t len) {
    uint16_t crc = 0xFFFF;
    for (size_t i = 0; i < len; i++) {
        crc ^= buf[i];
        for (int b = 0; b < 8; b++) crc = (crc & 1) ? static_cast<uint16_t>((crc >> 1) ^ 0x8408) : static_cast<uint16_t>(crc >> 1);
    }
    crc ^= 0xFFFF;
    return crc == static_cast<uint16_t>(buf[len] | (buf[len + 1] << 8));
}

uint8_t reverseByte(uint8_t b) {
    b = static_cast<uint8_t>((b & 0xF0) >> 4 | (b & 0x0F) << 4);
    b = static_cast<uint8_t>((b & 0xCC) >> 2 | (b & 0x33) << 2);
    b = static_cast<uint8_t>((b & 0xAA) >> 1 | (b & 0x55) << 1);
    return b;
}

// ICAO address in LPDUs: three octets, each bit-reversed.
uint32_t parseIcao(const uint8_t* buf) {
    return static_cast<uint32_t>(reverseByte(buf[0])) << 16 | static_cast<uint32_t>(reverseByte(buf[1])) << 8 |
           reverseByte(buf[2]);
}

// 20-bit two's complement, 180 degrees = 0x7FFFF.
double parseCoordinate20(uint32_t c) {
    int32_t r = static_cast<int32_t>(c & 0xFFFFF);
    if (r & 0x80000) r -= 0x100000;
    return r * 180.0 / static_cast<double>(0x7FFFF);
}

// ADS-C: 21-bit two's complement, MSB weight 90 degrees.
double parseAdscCoordinate(uint32_t c) {
    int32_t r = static_cast<int32_t>(c & 0x1FFFFF);
    if (r & 0x100000) r -= 0x200000;
    return r * (180.0 - 90.0 / std::pow(2.0, 19)) / static_cast<double>(0xFFFFF);
}

uint32_t readBits(const uint8_t* buf, int& bitPos, int count) {
    uint32_t v = 0;
    for (int i = 0; i < count; i++, bitPos++) {
        v = (v << 1) | ((buf[bitPos >> 3] >> (7 - (bitPos & 7))) & 1);
    }
    return v;
}

#if defined(__GNUC__) || defined(__clang__)
std::string format(const char* fmt, ...) __attribute__((format(printf, 1, 2)));
#endif
std::string format(const char* fmt, ...) {
    char buf[512];
    va_list args;
    va_start(args, fmt);
    vsnprintf(buf, sizeof(buf), fmt, args);
    va_end(args);
    return buf;
}

std::string hex6(uint32_t icao) { return format("%06X", icao & 0xFFFFFF); }

std::string trimmed(const char* p, size_t n) {
    std::string s;
    for (size_t i = 0; i < n; i++) {
        char c = p[i];
        if (c >= 0x21 && c < 0x7F) s += c;
        else if (c == ' ' && !s.empty()) s += c;
    }
    while (!s.empty() && s.back() == ' ') s.pop_back();
    return s;
}

std::string latLon(double lat, double lon) {
    return format("%.4f%c %.4f%c", std::fabs(lat), lat >= 0 ? 'N' : 'S', std::fabs(lon), lon >= 0 ? 'E' : 'W');
}

bool validPosition(double lat, double lon) {
    return std::fabs(lat) <= 90.0 && std::fabs(lon) <= 180.0 && !(lat == 0.0 && lon == 0.0);
}

std::string gsName(int id) {
    const HfdlGroundStation* gs = HfdlProtocol::groundStation(id);
    if (gs == nullptr) return format("GS %d", id);
    const char* comma = std::strchr(gs->name, ',');
    return comma ? std::string(gs->name, comma - gs->name) : std::string(gs->name);
}

// Event fields must not contain tabs or new lines.
std::string field(const std::string& s) {
    std::string out;
    for (char c : s) out += (c == '\t' || c == '\n' || c == '\r') ? ' ' : c;
    return out;
}

const char* logoffReason(int code) {
    switch (code) {
        case 1: return "not within slot boundaries";
        case 2: return "downlink in uplink slot";
        case 3: return "RLS protocol error";
        case 4: return "invalid aircraft ID";
        case 5: return "RLS not supported";
        case 6: return "other";
        default: return "reserved";
    }
}

}  // namespace

const HfdlGroundStation* HfdlProtocol::groundStation(int id) {
    for (const HfdlGroundStation& gs : kGroundStations) {
        if (gs.id == id) return &gs;
    }
    return nullptr;
}

const HfdlGroundStation* HfdlProtocol::groundStations(int& count) {
    count = static_cast<int>(sizeof(kGroundStations) / sizeof(kGroundStations[0]));
    return kGroundStations;
}

void HfdlProtocol::clear() { acIcao_.clear(); }

std::string HfdlProtocol::icaoOf(int gsId, int acId) const {
    auto it = acIcao_.find(gsId << 8 | acId);
    return it == acIcao_.end() ? std::string() : hex6(it->second);
}

std::string HfdlProtocol::aircraftKey(int gsId, int acId) const {
    std::string icao = icaoOf(gsId, acId);
    return icao.empty() ? format("AC%d@%d", acId, gsId) : icao;
}

void HfdlProtocol::learnIcao(int gsId, int acId, uint32_t icao, std::string& events) {
    int key = gsId << 8 | acId;
    auto it = acIcao_.find(key);
    if (it != acIcao_.end() && it->second == icao) return;
    acIcao_[key] = icao;
    events += format("L\tAC%d@%d\t%s\n", acId, gsId, hex6(icao).c_str());
}

bool HfdlProtocol::parse(const uint8_t* buf, size_t len, const HfdlFrameInfo& info, std::string& text,
                         std::string& events) {
    if (len < 3) return false;
    time_t now = time(nullptr);
    struct tm utc {};
#ifdef _WIN32
    gmtime_s(&utc, &now);
#else
    gmtime_r(&now, &utc);
#endif
    std::string prefix = format("%02d:%02d:%02d ", utc.tm_hour, utc.tm_min, utc.tm_sec);
    std::string body;
    bool ok = (buf[0] & 1) ? parseMpdu(buf, len, prefix, body, events) : parseSpdu(buf, len, prefix, body, events);
    if (!ok) return false;
    // Reception details at the end of the frame's first line.
    std::string details = format("  [%d bps%s, %.0f dB]", info.bitRate, info.doubleSlot ? " D" : "", info.snrDb);
    size_t eol = body.find('\n');
    if (eol == std::string::npos) body += details + "\n";
    else body.insert(eol, details);
    text += body;
    return true;
}

bool HfdlProtocol::parseSpdu(const uint8_t* buf, size_t len, const std::string& prefix, std::string& text,
                             std::string& events) {
    constexpr size_t kSpduLen = 66;
    if (len < kSpduLen || !fcsOk(buf, 64)) return false;
    int gsId = buf[1] & 0x7F;
    static const char* const kChangeNote[] = {"", ", channel down", ", frequency change coming", ", station down"};
    int frameIndex = buf[2] | ((buf[3] & 0xF) << 8);
    text += prefix + format("Squitter from %s (%d), TDMA frame %d%s\n", gsName(gsId).c_str(), gsId, frameIndex,
                            kChangeNote[(buf[0] >> 6) & 3]);
    events += format("G\t%d\n", gsId);
    return true;
}

bool HfdlProtocol::parseMpdu(const uint8_t* buf, size_t len, const std::string& prefix, std::string& text,
                             std::string& events) {
    bool downlink = (buf[0] & 0x2) != 0;
    if (downlink) {
        int lpduCount = (buf[0] >> 2) & 0xF;
        size_t hdrLen = 6 + lpduCount;
        if (len < hdrLen + 2 || !fcsOk(buf, hdrLen)) return false;
        int gsId = buf[1] & 0x7F;
        int acId = buf[2];
        std::string icao = icaoOf(gsId, acId);
        // ID 255: the aircraft has no ID on this station yet (logging on).
        std::string head = prefix + (acId == 255 ? std::string("New aircraft") : format("AC %d", acId)) +
                           (icao.empty() ? "" : " [" + icao + "]") + " > " + gsName(gsId);
        size_t pos = hdrLen + 2;
        if (lpduCount == 0) text += head + ": no data\n";
        for (int i = 0; i < lpduCount; i++) {
            size_t lpduLen = buf[6 + i] + 1u;
            if (pos + lpduLen > len) break;
            parseLpdu(buf + pos, lpduLen, true, gsId, acId, head, text, events);
            pos += lpduLen;
        }
        return true;
    }
    // Uplink: P/NAC/T, GS ID, then for each aircraft: AC ID, LPDU count, LPDU sizes.
    int aircraftCount = ((buf[0] & 0x70) >> 4) + 1;
    size_t hdrLen = 2;
    for (int i = 0; i < aircraftCount; i++) {
        if (len < hdrLen + 2) return false;
        int lpduCount = buf[hdrLen + 1] >> 4;
        hdrLen += 2 + lpduCount;
    }
    if (len < hdrLen + 2 || !fcsOk(buf, hdrLen)) return false;
    int gsId = buf[1] & 0x7F;
    events += format("G\t%d\n", gsId);
    size_t hdr = 2;
    size_t pos = hdrLen + 2;
    for (int a = 0; a < aircraftCount; a++) {
        int acId = buf[hdr];
        int lpduCount = (buf[hdr + 1] >> 4) & 0xF;
        std::string icao = icaoOf(gsId, acId);
        std::string head = prefix + gsName(gsId) + " > " +
                           (acId == 0xFF ? std::string("all") : format("AC %d", acId) + (icao.empty() ? "" : " [" + icao + "]"));
        if (lpduCount == 0) text += head + ": no data\n";
        for (int i = 0; i < lpduCount; i++) {
            size_t lpduLen = buf[hdr + 2 + i] + 1u;
            if (pos + lpduLen > len) return true;
            parseLpdu(buf + pos, lpduLen, false, gsId, acId, head, text, events);
            pos += lpduLen;
        }
        hdr += 2 + lpduCount;
    }
    return true;
}

void HfdlProtocol::parseLpdu(const uint8_t* buf, size_t len, bool downlink, int gsId, int acId,
                             const std::string& head, std::string& text, std::string& events) {
    if (len < 3) return;
    len -= 2;
    if (!fcsOk(buf, len)) {
        text += head + ": (LPDU CRC error)\n";
        return;
    }
    int type = buf[0];
    std::string what;
    switch (type) {
        case 0x0D:
        case 0x1D:
            what = len > 1 ? parseHfnpdu(buf + 1, len - 1, downlink, gsId, acId, events) : "Data (empty)";
            break;
        case 0x2F:  // logon denied
        case 0x3F:  // logoff request
            if (len >= 5) {
                uint32_t icao = parseIcao(buf + 1);
                what = format("%s, ICAO %s, %s", type == 0x2F ? "Logon denied" : "Logoff request", hex6(icao).c_str(),
                              type == 0x2F ? (buf[4] == 1 ? "no aircraft ID free" : "RLS not supported")
                                           : logoffReason(buf[4]));
                if (len > 5) what += " | " + parseHfnpdu(buf + 5, len - 5, downlink, gsId, acId, events, hex6(icao));
            }
            break;
        case 0x5F:  // logon resume confirm
        case 0x9F:  // logon confirm
            if (len >= 5) {
                uint32_t icao = parseIcao(buf + 1);
                int newId = buf[4];
                what = format("%s, ICAO %s gets AC ID %d", type == 0x9F ? "Logon confirm" : "Logon resume confirm",
                              hex6(icao).c_str(), newId);
                learnIcao(gsId, newId, icao, events);
                events += format("I\t%s\t%s\t\t\t%d\n", hex6(icao).c_str(), hex6(icao).c_str(), gsId);
                if (len > 8) what += " | " + parseHfnpdu(buf + 8, len - 8, downlink, gsId, newId, events, hex6(icao));
            }
            break;
        case 0x4F:  // logon resume
        case 0x8F:  // logon request
        case 0xBF:  // logon request (DLS)
            if (len >= 4) {
                uint32_t icao = parseIcao(buf + 1);
                what = format("%s, ICAO %s", type == 0x4F ? "Logon resume" : "Logon request", hex6(icao).c_str());
                events += format("I\t%s\t%s\t\t\t%d\n", hex6(icao).c_str(), hex6(icao).c_str(), gsId);
                // The aircraft has no ID on this station yet: the HFNPDU that follows (usually its
                // frequency data, with the position) belongs to this ICAO address.
                if (len > 4) what += " | " + parseHfnpdu(buf + 4, len - 4, downlink, gsId, acId, events, hex6(icao));
            }
            break;
        default:
            what = format("LPDU type 0x%02X", type);
            break;
    }
    if (what.empty()) what = "(short LPDU)";
    text += head + ": " + what + "\n";
}

std::string HfdlProtocol::parseHfnpdu(const uint8_t* buf, size_t len, bool downlink, int gsId, int acId,
                                      std::string& events, const std::string& icaoHint) {
    const std::string key = icaoHint.empty() ? aircraftKey(gsId, acId) : icaoHint;
    const std::string icao = icaoHint.empty() ? icaoOf(gsId, acId) : icaoHint;
    if (buf[0] != 0xFF || len < 2) return "Data";
    int type = buf[1];
    auto u16 = [buf](size_t i) { return static_cast<uint32_t>(buf[i] | (buf[i + 1] << 8)); };
    switch (type) {
        case 0xD0:
            return len >= 5 ? format("System table part %d/%d, version %d", (buf[2] & 0xF) + 1, (buf[2] >> 4) + 1,
                                     buf[3] >> 4 | buf[4] << 4)
                            : "System table";
        case 0xD2:
            return "System table request";
        case 0xDE:
            return "Delayed echo";
        case 0xD1:    // performance data
        case 0xD5: {  // frequency data
            bool perf = type == 0xD1;
            if (len < (perf ? 47u : 15u)) return perf ? "Performance data (short)" : "Frequency data (short)";
            std::string flight = trimmed(reinterpret_cast<const char*>(buf + 2), 6);
            double lat = parseCoordinate20(buf[8] | buf[9] << 8 | (buf[10] & 0xF) << 16);
            double lon = parseCoordinate20((buf[10] & 0xF0) >> 4 | buf[11] << 4 | buf[12] << 12);
            uint32_t t = 2 * u16(13);
            std::string s = format("%s, flight %s, %s at %02u:%02u:%02u", perf ? "Performance data" : "Frequency data",
                                   flight.empty() ? "?" : flight.c_str(), latLon(lat, lon).c_str(), t / 3600 % 24,
                                   t % 3600 / 60, t % 60);
            if (validPosition(lat, lon)) {
                events += format("P\t%s\t%s\t%s\t\t%.5f\t%.5f\t%d\t%s\n", key.c_str(), icao.c_str(),
                                 field(flight).c_str(), lat, lon, gsId, perf ? "PERF" : "FREQ");
            }
            return s;
        }
        case 0xFF:
            return len > 2 ? parseAcars(buf + 2, len - 2, downlink, gsId, acId, events, icaoHint) : "Enveloped data";
        default:
            return format("HFNPDU type 0x%02X", type);
    }
}

std::string HfdlProtocol::parseAcars(const uint8_t* raw, size_t len, bool downlink, int gsId, int acId,
                                     std::string& events, const std::string& icaoHint) {
    // SOH, mode, registration (7), ack, label (2), block ID, STX, [MSN (4), flight (6)], text,
    // ETX / ETB, CRC (2), DEL. Characters carry an odd parity bit.
    if (len < 16 || raw[0] != 0x01 || raw[len - 1] != 0x7F) return "Enveloped data";
    std::vector<char> b;
    for (size_t i = 1; i + 3 < len; i++) b.push_back(static_cast<char>(raw[i] & 0x7F));
    if (b.empty()) return "ACARS (empty)";
    char last = raw[len - 4] & 0x7F;
    if (last != 0x03 && last != 0x17) return "ACARS (unparseable)";
    // b holds mode .. text, without ETX/ETB.
    if (b.size() < 12) return "ACARS (short)";
    std::string reg = trimmed(&b[1], 7);
    while (!reg.empty() && reg[0] == '.') reg.erase(0, 1);
    std::string label = std::string(1, b[9]) + (b[10] == 0x7F ? 'd' : b[10]);
    char blockId = b[11];
    bool down = blockId >= '0' && blockId <= '9';
    size_t p = 12;
    std::string flight;
    std::string body;
    if (p < b.size() && b[p] == 0x02) {
        p++;
        if (down && b.size() >= p + 10) {
            flight = trimmed(&b[p + 4], 6);
            p += 10;
        }
        for (; p < b.size(); p++) {
            char c = b[p];
            if (c == '\r' || c == '\n') {
                if (!body.empty() && body.back() != ' ') body += ' ';
            } else if (c >= 0x20 && c < 0x7F) {
                body += c;
            } else {
                body += '.';
            }
        }
    }
    (void)downlink;
    std::string s = "ACARS";
    if (!reg.empty()) s += " " + reg;
    if (!flight.empty()) s += " " + flight;
    s += " " + label + ":";
    if (body.size() > 400) body = body.substr(0, 400) + "...";
    if (!body.empty()) s += " " + body;

    std::string key = icaoHint.empty() ? aircraftKey(gsId, acId) : icaoHint;
    std::string icao = icaoHint.empty() ? icaoOf(gsId, acId) : icaoHint;
    if (down && (acId != 0 || !icaoHint.empty()) && (!reg.empty() || !flight.empty())) {
        events += format("I\t%s\t%s\t%s\t%s\t%d\n", key.c_str(), icao.c_str(), field(flight).c_str(),
                         field(reg).c_str(), gsId);
    }

    // ADS-C report: "/<ground address>.ADS.<registration (7)><hex>", last two octets are the CRC.
    size_t ads = body.find(".ADS");
    if (down && ads != std::string::npos && ads >= 4) {
        size_t start = ads;
        while (start > 0 && ((body[start - 1] >= 'A' && body[start - 1] <= 'Z') ||
                             (body[start - 1] >= '0' && body[start - 1] <= '9'))) {
            start--;
        }
        size_t addrLen = ads - start;
        size_t payload = ads + 1 + 3 + 7;  // after "ADS" and the registration
        if ((addrLen == 7 || addrLen == 4) && payload < body.size()) {
            std::vector<uint8_t> bytes;
            for (size_t i = payload; i + 1 < body.size(); i += 2) {
                auto nib = [](char c) {
                    if (c >= '0' && c <= '9') return c - '0';
                    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
                    return -1;
                };
                int hi = nib(body[i]), lo = nib(body[i + 1]);
                if (hi < 0 || lo < 0) break;
                bytes.push_back(static_cast<uint8_t>(hi << 4 | lo));
            }
            if (bytes.size() > 2) bytes.resize(bytes.size() - 2);  // CRC
            size_t q = 0;
            double lat = 0, lon = 0;
            int alt = 0;
            bool havePos = false;
            std::string adsFlight;
            uint32_t adsIcao = 0;
            while (q < bytes.size()) {
                int tag = bytes[q++];
                size_t tagLen;
                switch (tag) {
                    case 3: tagLen = 1; break;
                    case 7: case 9: case 10: case 18: case 19: case 20: tagLen = 10; break;
                    case 12: tagLen = 6; break;
                    case 14: tagLen = 5; break;
                    case 15: tagLen = 6; break;
                    case 16: tagLen = 4; break;
                    case 17: tagLen = 3; break;
                    default: tagLen = 0; break;
                }
                if (tagLen == 0 || q + tagLen > bytes.size()) break;
                const uint8_t* t = &bytes[q];
                if (tagLen == 10 && !havePos) {
                    int bit = 0;
                    lat = parseAdscCoordinate(readBits(t, bit, 21));
                    lon = parseAdscCoordinate(readBits(t, bit, 21));
                    int32_t a = static_cast<int32_t>(readBits(t, bit, 16));
                    if (a & 0x8000) a -= 0x10000;
                    alt = a * 4;
                    havePos = true;
                } else if (tag == 12) {
                    int bit = 0;
                    for (int i = 0; i < 8; i++) {
                        uint32_t c = readBits(t, bit, 6);
                        if ((c & 0x20) == 0) c += 0x40;
                        adsFlight += static_cast<char>(c);
                    }
                    while (!adsFlight.empty() && adsFlight.back() == ' ') adsFlight.pop_back();
                } else if (tag == 17) {
                    adsIcao = static_cast<uint32_t>(t[0]) << 16 | static_cast<uint32_t>(t[1]) << 8 | t[2];
                }
                q += tagLen;
            }
            if (havePos && validPosition(lat, lon)) {
                if (adsIcao != 0) {
                    learnIcao(gsId, acId, adsIcao, events);
                    key = icao = hex6(adsIcao);
                }
                if (flight.empty()) flight = adsFlight;
                s += format("  | ADS-C %s, %d ft", latLon(lat, lon).c_str(), alt);
                events += format("P\t%s\t%s\t%s\t%s\t%.5f\t%.5f\t%d\tADS-C\n", key.c_str(), icao.c_str(),
                                 field(flight).c_str(), field(reg).c_str(), lat, lon, gsId);
            }
        }
    }
    return s;
}
