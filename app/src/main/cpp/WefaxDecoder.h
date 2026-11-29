#pragma once

#include <cstdint>
#include <mutex>
#include <vector>

#include "DspBlocks.h"

enum class WefaxState : int {
    Idle = 0,       // not recording (with Auto on: listening for a start tone)
    StartTone = 1,  // APT start tone heard; recording starts when it ends
    Receiving = 2,  // recording lines
    Stopped = 3,    // recording ended (manual stop, stop tone or memory limit); image kept
};

struct WefaxStatus {
    WefaxState state;
    int phasing;     // 0 none, 1 phasing lines seen, 2 aligned (phasing still going), 3 aligned, done
    int lines;       // finished image lines (current rendering)
    int width;       // pixels per line
    int generation;  // bumped whenever the image is rendered again from the start
    int aptTone;     // APT tone heard right now: 0, 300, 450 or 675 (Hz)
    int ioc;         // index of cooperation in use (288 or 576; changed by an APT start tone)
    float seconds;   // recorded audio, seconds
    int stopTones;   // recordings ended by the APT stop tone so far (for saving them automatically)
};

// WEFAX (HF radiofax) decoder working on the complex I/Q stream.
//
// Signal path (audio thread):
//   I/Q at the input rate -> mix the marker (signal center, 1900 Hz audio) down to 0 Hz
//   -> decimating FIR to ~8 kHz -> channel low-pass +-1.2 kHz (like a 2.4 kHz SSB filter)
//   -> FM discriminator: frequency offset, -400 Hz = black, +400 Hz = white
//   -> stored as 8-bit codes (+-500 Hz range) for the whole transmission.
//
// Image lines are rendered from the stored samples with a double precision line clock
// (samples per line = rate * 60 / LPM * (1 + slant ppm)), each pixel the average of the
// samples it covers. Because the raw samples are kept, LPM, IOC, slant, invert and the line
// start can all be changed after the fact: the image is rendered again from the start.
//
// Line start: the phasing signal (lines of black with a short white pulse) is found by folding
// lines on top of each other; the pulse is put at the left edge. The user can also set the
// left edge by hand.
//
// APT: the discriminator output is checked for the start tones (300 Hz for IOC 576, 675 Hz for
// IOC 288) and the stop tone (450 Hz). With Auto on they start and stop the recording.
//
// Thread safety: configure/process run on the audio thread; everything else may be called from
// any thread (one mutex).
class WefaxDecoder {
public:
    // Audio thread.
    void configure(int sampleRate, double centerHz);
    void process(const float* inI, const float* inQ, int count);
    void resetDsp();  // filters and tone detector only; the image is kept

    // Any thread.
    // shift: moves the line start by this fraction of a line (-0.5..0.5), on top of the phasing
    // or the hand-set left edge.
    void setRenderParams(int lpm, int ioc, bool invert, float slantPpm, float shift);
    void setAuto(bool enabled);
    void start();   // starts a new recording (the old image is dropped)
    void stop();    // ends the recording, keeps the image
    void clear();   // drops the image; a recording in progress starts over
    // Sets the left edge of the image at (line, fraction of the line) of rendering `generation`.
    void setLineStart(int generation, int line, float fraction);
    // Renders pending lines (bounded amount of work). Called from process() and from the poll.
    void service();
    WefaxStatus status() const;
    // Copies finished lines [firstLine, ...) of rendering `generation` into `out` (width bytes
    // per line, 0 = black). Returns the number of lines copied, or -1 if the generation changed.
    int copyRows(int generation, int firstLine, uint8_t* out, int maxLines) const;

    static constexpr double kDeviationHz = 400.0;  // black -400 Hz, white +400 Hz from the center
    static constexpr double kRawRangeHz = 500.0;   // stored codes cover +-500 Hz
    static constexpr double kMaxSeconds = 40.0 * 60.0;

private:
    struct Tone {
        double cosW = 0.0;
        double s1 = 0.0, s2 = 0.0;
        int run = 0;  // consecutive blocks with the tone present
        int hz = 0;
    };

    void processSampleLocked(float i, float q);
    void aptBlockLocked();
    void beginRecordingLocked();
    void invalidateRenderLocked();
    void invalidateAnalysisLocked();
    void renderLocked(double budgetSamples);
    void analyzeLocked(double budgetSamples);
    void applyPhasingLocked();
    // Average stored code over [a, b) raw samples, mapped to gray 0..255 (not inverted).
    float grayAt(double a, double b) const;

    // DSP (audio thread).
    int sampleRate_ = 0;
    double centerHz_ = 0.0;
    double fs1_ = 8000.0;
    Oscillator centerOsc_;
    ComplexFirDecimator dec1_, channel_;
    float prevI_ = 0.0f, prevQ_ = 0.0f;

    mutable std::mutex mutex_;

    // APT tone detector (Goertzel over 0.5 s blocks of the discriminator output).
    Tone tones_[3];
    int blockLength_ = 4000;
    int blockFill_ = 0;
    double blockSum_ = 0.0, blockSumSq_ = 0.0;
    int aptTone_ = 0;
    int startToneBlocks_ = 0;           // blocks since the start tone was detected
    int stopTones_ = 0;                 // recordings ended by the stop tone
    std::vector<size_t> blockRawStart_; // raw size at the start of the recent blocks

    // Settings.
    int lpm_ = 120;
    int ioc_ = 576;
    bool invert_ = false;
    float slantPpm_ = 0.0f;
    float shift_ = 0.0f;
    bool auto_ = false;

    // Recording.
    WefaxState state_ = WefaxState::Idle;
    double rawRate_ = 0.0;
    std::vector<uint8_t> raw_;

    // Rendering.
    bool renderValid_ = false;
    int generation_ = 0;
    int width_ = 1810;
    double samplesPerLine_ = 4000.0;
    double firstLineStart_ = 0.0;
    double anchor_ = 0.0;        // a line starts at this raw position
    bool manualAnchor_ = false;  // set by hand: phasing does not move it any more
    int renderedLines_ = 0;
    std::vector<uint8_t> rows_;

    // Phasing analysis on its own grid (lines starting at raw 0), independent of the anchor.
    static constexpr int kProfileBins = 400;
    bool analysisValid_ = false;
    double analysisSpl_ = 0.0;
    int analysisLine_ = 0;
    int phasingCount_ = 0;
    int nonPhasingRun_ = 0;
    int phasingPolarity_ = 0;  // +1 white pulse on black, -1 inverted, 0 not known yet
    bool phasingLocked_ = false;
    bool phasingDone_ = false;
    std::vector<double> phasingAcc_;
    std::vector<float> profile_;
};
