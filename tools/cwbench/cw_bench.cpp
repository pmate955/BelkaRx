// CW decoder test bench: synthetic Morse in white noise, scored as character error rate.
//
// Feeds complex I/Q at 48 kHz into CwDecoder (as the app does: one hop of 512 frames per call,
// the marker on the nominal tone, automatic squelch) and compares the decoded text with the
// text sent. SNR is given in a 2500 Hz bandwidth (the usual figure for weak signal modes).
//
// Each scenario sets the speed, the keying (timing jitter as on a hand key), a tuning error and
// fading. Each SNR point is the mean of several random texts.
//
// Build and run: tools/cwbench/run_on_phone.sh (cross-compiled with the NDK, run over adb).
// Environment: CW_HARD=1 decodes with the threshold decisions instead of the soft decoder.
// Usage: cw_bench [seeds] [scenario-filter]   or   cw_bench -v <scenario> <snrDb> [seed] (prints the text)
#include "CwDecoder.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <random>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

namespace {

constexpr int kRate = 48000;
constexpr int kChunk = 512;          // hop at 48 kHz (1024-point FFT, 50% overlap)
constexpr double kMarkerHz = 700.0;  // tone offset from the I/Q center
constexpr double kAmplitude = 0.1;
constexpr double kRampSec = 0.004;   // keying edges (raised cosine)

struct Scenario {
    const char* name;
    double wpm;
    double jitter;     // per element, standard deviation as a fraction of its length
    double offsetHz;   // tuning error: tone minus marker
    double fadeDb;     // fading depth (0: none)
    double fadeHz;     // fading rate
};

const Scenario kScenarios[] = {
    {"20wpm", 20, 0.0, 0, 0, 0},
    {"12wpm-hand", 12, 0.12, 0, 0, 0},
    {"30wpm", 30, 0.0, 0, 0, 0},
    {"40wpm", 40, 0.0, 0, 0, 0},
    {"20wpm-off15", 20, 0.0, 15, 0, 0},
    {"20wpm-off35", 20, 0.0, 35, 0, 0},
    {"20wpm-qsb", 20, 0.05, 0, 12, 0.15},
};

const std::unordered_map<char, const char*>& codes() {
    static const std::unordered_map<char, const char*> table = {
        {'A', ".-"}, {'B', "-..."}, {'C', "-.-."}, {'D', "-.."}, {'E', "."}, {'F', "..-."},
        {'G', "--."}, {'H', "...."}, {'I', ".."}, {'J', ".---"}, {'K', "-.-"}, {'L', ".-.."},
        {'M', "--"}, {'N', "-."}, {'O', "---"}, {'P', ".--."}, {'Q', "--.-"}, {'R', ".-."},
        {'S', "..."}, {'T', "-"}, {'U', "..-"}, {'V', "...-"}, {'W', ".--"}, {'X', "-..-"},
        {'Y', "-.--"}, {'Z', "--.."}, {'0', "-----"}, {'1', ".----"}, {'2', "..---"},
        {'3', "...--"}, {'4', "....-"}, {'5', "....."}, {'6', "-...."}, {'7', "--..."},
        {'8', "---.."}, {'9', "----."}, {'/', "-..-."}, {'?', "..--.."}, {'=', "-...-"},
    };
    return table;
}

// Random text: callsign-like words and 5-character groups (no language, so a language model
// in the decoder cannot make it look better than it is).
std::string makeText(std::mt19937& rng, int chars) {
    const char* letters = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    const char* alnum = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    std::string text = "VVV ";
    auto pick = [&](const char* set) { return set[rng() % std::strlen(set)]; };
    while (static_cast<int>(text.size()) < chars) {
        if (rng() % 3 == 0) {
            text += pick(letters);
            if (rng() % 2) text += pick(letters);
            text += static_cast<char>('0' + rng() % 10);
            for (int i = 0, n = 1 + rng() % 3; i < n; i++) text += pick(letters);
        } else {
            for (int i = 0; i < 5; i++) text += pick(alnum);
        }
        text += ' ';
    }
    text.pop_back();
    return text;
}

// Key-down intervals in seconds for the text, after `leadSec` of silence.
std::vector<std::pair<double, double>> keying(const std::string& text, const Scenario& sc,
                                              std::mt19937& rng, double leadSec, double& endSec) {
    std::normal_distribution<double> gauss(0.0, 1.0);
    const double dit = 1.2 / sc.wpm;
    auto len = [&](double units) {
        return dit * units * std::max(0.3, 1.0 + sc.jitter * gauss(rng));
    };
    std::vector<std::pair<double, double>> marks;
    double t = leadSec;
    for (size_t i = 0; i < text.size(); i++) {
        char c = text[i];
        if (c == ' ') {
            t += len(4.0);  // 3 after the character + 4 = 7
            continue;
        }
        const char* code = codes().at(c);
        for (const char* p = code; *p; p++) {
            double d = len(*p == '.' ? 1.0 : 3.0);
            marks.push_back({t, t + d});
            t += d;
            if (p[1]) t += len(1.0);
        }
        t += len(3.0);
    }
    endSec = t + 8.0;  // the soft decoder commits the text a few characters late
    return marks;
}

int editDistance(const std::string& a, const std::string& b) {
    std::vector<int> prev(b.size() + 1), cur(b.size() + 1);
    for (size_t j = 0; j <= b.size(); j++) prev[j] = static_cast<int>(j);
    for (size_t i = 1; i <= a.size(); i++) {
        cur[0] = static_cast<int>(i);
        for (size_t j = 1; j <= b.size(); j++) {
            cur[j] = std::min({prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (a[i - 1] != b[j - 1])});
        }
        std::swap(prev, cur);
    }
    return prev[b.size()];
}

std::string withoutSpaces(const std::string& s) {
    std::string out;
    for (char c : s) if (c != ' ') out += c;
    return out;
}

struct RunResult {
    std::string sent, decoded;
    double cer;
    double cpuShare = 0.0;  // decoder time / audio time
};

RunResult runOnce(const Scenario& sc, double snrDb, unsigned seed, bool trace = false) {
    std::mt19937 rng(seed);
    RunResult r;
    r.sent = makeText(rng, 120);
    double endSec = 0.0;
    auto marks = keying(r.sent, sc, rng, 2.0, endSec);
    const long total = static_cast<long>(endSec * kRate);

    // Complex noise: power in 2500 Hz = signal power / SNR.
    double snr = std::pow(10.0, snrDb / 10.0);
    double sigma = std::sqrt(kAmplitude * kAmplitude * kRate / (2.0 * 2500.0 * snr));
    std::normal_distribution<double> noise(0.0, sigma);
    std::uniform_real_distribution<double> uni(0.0, 2.0 * M_PI);
    const double fadePhase = uni(rng);

    CwDecoder dec;
    dec.setSoftDecoding(std::getenv("CW_HARD") == nullptr);
    dec.configure(kRate, kMarkerHz);
    dec.setAutoThreshold(true);

    std::vector<float> I(kChunk), Q(kChunk);
    const double toneHz = kMarkerHz + sc.offsetHz;
    const double step = 2.0 * M_PI * toneHz / kRate;
    double phase = uni(rng);
    size_t mi = 0;
    double decodeSec = 0.0;
    for (long n0 = 0; n0 < total; n0 += kChunk) {
        int m = static_cast<int>(std::min<long>(kChunk, total - n0));
        for (int j = 0; j < m; j++) {
            double t = static_cast<double>(n0 + j) / kRate;
            while (mi < marks.size() && marks[mi].second + kRampSec < t) mi++;
            double key = 0.0;
            if (mi < marks.size()) {
                double a = marks[mi].first, b = marks[mi].second;
                auto edge = [](double x) {  // 0 -> 1 over kRampSec, raised cosine
                    if (x <= 0) return 0.0;
                    if (x >= kRampSec) return 1.0;
                    return 0.5 - 0.5 * std::cos(M_PI * x / kRampSec);
                };
                key = std::min(edge(t - a + kRampSec / 2), edge(b + kRampSec / 2 - t));
            }
            double amp = kAmplitude * key;
            if (sc.fadeDb > 0) {
                double s = 0.5 - 0.5 * std::cos(2.0 * M_PI * sc.fadeHz * t + fadePhase);
                amp *= std::pow(10.0, -sc.fadeDb * s / 20.0);
            }
            phase += step;
            if (phase > 2.0 * M_PI) phase -= 2.0 * M_PI;
            I[j] = static_cast<float>(amp * std::cos(phase) + noise(rng));
            Q[j] = static_cast<float>(amp * std::sin(phase) + noise(rng));
        }
        auto c0 = std::chrono::steady_clock::now();
        dec.configure(kRate, kMarkerHz);
        dec.process(I.data(), Q.data(), m);
        decodeSec += std::chrono::duration<double>(std::chrono::steady_clock::now() - c0).count();
        if (trace && (n0 / kChunk) % 47 == 0) {  // ~0.5 s
            CwStatus st = dec.status();
            std::string text = dec.takeText();
            r.decoded += text;
            std::printf("%6.1f s  wpm %5.1f  snr %5.1f dB  squelch %4.1f  '%s'\n", n0 / double(kRate), st.wpm,
                        st.snrDb, st.squelchDb, text.c_str());
        }
    }
    r.decoded += dec.takeText();
    r.cpuShare = decodeSec / endSec;
    std::string a = withoutSpaces(r.sent), b = withoutSpaces(r.decoded);
    r.cer = std::min(1.0, static_cast<double>(editDistance(a, b)) / a.size());
    return r;
}

}  // namespace

int main(int argc, char** argv) {
    if (argc >= 4 && std::strcmp(argv[1], "-v") == 0) {
        for (const Scenario& sc : kScenarios) {
            if (std::strcmp(sc.name, argv[2]) != 0) continue;
            unsigned seed = argc > 4 ? static_cast<unsigned>(std::atoi(argv[4])) : 1u;
            RunResult r = runOnce(sc, std::atof(argv[3]), seed, argc > 5);
            std::printf("sent:    %s\ndecoded: %s\nCER %.1f%%, decoder CPU %.2f%% of one core\n", r.sent.c_str(),
                        r.decoded.c_str(), r.cer * 100, r.cpuShare * 100);
            return 0;
        }
        std::printf("unknown scenario\n");
        return 1;
    }
    const int seeds = argc > 1 ? std::atoi(argv[1]) : 4;
    const char* filter = argc > 2 ? argv[2] : "";

    std::vector<double> snrs;
    for (double s = -16.0; s <= 6.01; s += 2.0) snrs.push_back(s);

    std::vector<const Scenario*> active;
    for (const Scenario& sc : kScenarios) if (std::strstr(sc.name, filter)) active.push_back(&sc);

    // CER per scenario and SNR, computed in parallel.
    std::vector<std::vector<double>> cer(active.size(), std::vector<double>(snrs.size(), 0.0));
    std::vector<std::thread> threads;
    unsigned cores = std::max(1u, std::thread::hardware_concurrency());
    std::vector<std::pair<int, int>> jobs;
    for (size_t a = 0; a < active.size(); a++) for (size_t s = 0; s < snrs.size(); s++) jobs.push_back({(int)a, (int)s});
    std::atomic<size_t> next{0};
    for (unsigned c = 0; c < cores; c++) {
        threads.emplace_back([&] {
            for (size_t k; (k = next.fetch_add(1)) < jobs.size();) {
                auto [a, s] = jobs[k];
                double sum = 0.0;
                for (int seed = 1; seed <= seeds; seed++) sum += runOnce(*active[a], snrs[s], 1000u * seed + s).cer;
                cer[a][s] = sum / seeds;
            }
        });
    }
    for (auto& t : threads) t.join();

    std::printf("CER %% (SNR in 2500 Hz, %d texts per point)\n%-8s", seeds, "SNR dB");
    for (auto* sc : active) std::printf("%13s", sc->name);
    std::printf("\n");
    for (size_t s = 0; s < snrs.size(); s++) {
        std::printf("%-8.0f", snrs[s]);
        for (size_t a = 0; a < active.size(); a++) std::printf("%13.1f", cer[a][s] * 100);
        std::printf("\n");
    }
    // The SNR where the CER first drops under 10% (interpolated): one number per scenario.
    std::printf("%-8s", "10% at");
    for (size_t a = 0; a < active.size(); a++) {
        double at = NAN;
        for (size_t s = 1; s < snrs.size(); s++) {
            if (cer[a][s] < 0.10 && cer[a][s - 1] >= 0.10) {
                double f = (cer[a][s - 1] - 0.10) / (cer[a][s - 1] - cer[a][s]);
                at = snrs[s - 1] + f * (snrs[s] - snrs[s - 1]);
            }
        }
        std::printf("%13.1f", at);
    }
    std::printf("\n");
    return 0;
}
