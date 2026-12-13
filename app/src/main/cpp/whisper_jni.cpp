#include <jni.h>
#include <string>
#include <vector>
#include <fstream>
#include <cstdint>
#include <sstream>
#include <iomanip>
#include "whisper.h"

// Native Whisper entry point. Kotlin extracts the audio track from video and
// supplies a mono 16 kHz PCM16 WAV file. The result is returned as SRT.
static bool read_wav_mono16(const std::string& path, std::vector<float>& samples) {
    std::ifstream f(path, std::ios::binary);
    if (!f) return false;
    char header[44];
    f.read(header, 44);
    if (f.gcount() != 44 || std::string(header, 4) != "RIFF" || std::string(header + 8, 4) != "WAVE") return false;
    auto u16le = [](const char* p) -> uint16_t {
        return static_cast<uint16_t>(static_cast<unsigned char>(p[0]) |
            (static_cast<unsigned char>(p[1]) << 8));
    };
    auto u32le = [](const char* p) -> uint32_t {
        return static_cast<uint32_t>(static_cast<unsigned char>(p[0])) |
            (static_cast<uint32_t>(static_cast<unsigned char>(p[1])) << 8) |
            (static_cast<uint32_t>(static_cast<unsigned char>(p[2])) << 16) |
            (static_cast<uint32_t>(static_cast<unsigned char>(p[3])) << 24);
    };
    uint16_t channels = u16le(header + 22);
    uint32_t rate = u32le(header + 24);
    uint16_t bits = u16le(header + 34);
    if (channels != 1 || rate != 16000 || bits != 16) return false;
    f.seekg(0, std::ios::end);
    std::streamoff total = f.tellg();
    if (total <= 44) return false;
    size_t count = static_cast<size_t>(total - 44) / 2;
    std::vector<int16_t> pcm(count);
    f.seekg(44, std::ios::beg);
    f.read(reinterpret_cast<char*>(pcm.data()), static_cast<std::streamsize>(count * 2));
    if (f.gcount() != static_cast<std::streamsize>(count * 2)) return false;
    samples.resize(pcm.size());
    for (size_t i = 0; i < pcm.size(); ++i) samples[i] = pcm[i] / 32768.0f;
    return !samples.empty();
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_clipforge_ai_MainActivity_transcribeWavNative(JNIEnv* env, jobject /*thiz*/, jstring modelPath, jstring wavPath) {
    const char* m = env->GetStringUTFChars(modelPath, nullptr);
    const char* w = env->GetStringUTFChars(wavPath, nullptr);
    std::string model(m), wav(w);
    env->ReleaseStringUTFChars(modelPath, m);
    env->ReleaseStringUTFChars(wavPath, w);

    std::vector<float> audio;
    if (!read_wav_mono16(wav, audio)) return env->NewStringUTF("ERROR: expected mono 16 kHz 16-bit PCM WAV");
    whisper_context_params cparams = whisper_context_default_params();
    whisper_context* ctx = whisper_init_from_file_with_params(model.c_str(), cparams);
    if (!ctx) { std::ifstream mf(model, std::ios::binary | std::ios::ate); std::string sz = mf ? std::to_string((long long)mf.tellg() / 1048576) : std::string("файл не открывается"); return env->NewStringUTF(("ERROR: could not load Whisper model (" + sz + " MB). Скорее всего не хватило памяти или модель повреждена. Выбери модель заново.").c_str()); }
    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.print_realtime = false;
    params.print_progress = false;
    params.print_timestamps = false;
    params.print_special = false;
    params.translate = false;
    params.language = "auto";
    params.n_threads = 4;
    params.no_context = true;
    int rc = whisper_full(ctx, params, audio.data(), (int)audio.size());
    std::string result;
    if (rc == 0) {
        int n = whisper_full_n_segments(ctx);
        auto stamp = [](int64_t centiseconds) {
            int64_t ms = centiseconds * 10;
            int h = static_cast<int>(ms / 3600000); ms %= 3600000;
            int m = static_cast<int>(ms / 60000); ms %= 60000;
            int sec = static_cast<int>(ms / 1000); int milli = static_cast<int>(ms % 1000);
            std::ostringstream out; out << std::setfill('0') << std::setw(2) << h << ':'
                << std::setw(2) << m << ':' << std::setw(2) << sec << ',' << std::setw(3) << milli;
            return out.str();
        };
        for (int i = 0; i < n; ++i) {
            const char* t = whisper_full_get_segment_text(ctx, i);
            if (t) result += std::to_string(i + 1) + "\n" + stamp(whisper_full_get_segment_t0(ctx, i)) +
                " --> " + stamp(whisper_full_get_segment_t1(ctx, i)) + "\n" + t + "\n\n";
        }
    } else result = "ERROR: transcription failed";
    whisper_free(ctx);
    return env->NewStringUTF(result.c_str());
}
