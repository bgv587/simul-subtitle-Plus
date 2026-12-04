// Captures what Windows plays and writes it to stdout as 16 kHz mono float32 little-endian, the format the
// pipeline's Segmenter takes.
//
//   sysaudio.exe [seconds]                 default output device (WASAPI loopback)
//   sysaudio.exe --pid <pid> [seconds]     one process and its child processes (Windows 11 process loopback)
//   sysaudio.exe --list                    one JSON object per line for apps with an audio session (pid, name, state)
//
// Loopback delivers nothing while nothing plays: the gaps are written as silence, so that the stream keeps real time
// and a sentence that ends with the sound still ends. A change of the default device (headphones in or out) is
// followed for device capture. Every 5 s stderr says how much sound arrived (packets, silent ones, peak), to tell
// "nothing plays" from a fault.
//
// Build (MSVC, static runtime): cl /nologo /O2 /EHsc /MT sysaudio.cpp ole32.lib mmdevapi.lib
#define WIN32_LEAN_AND_MEAN
#define _USE_MATH_DEFINES
#ifndef _WIN32_WINNT
#define _WIN32_WINNT 0x0A00
#endif
#include <windows.h>
#include <audioclient.h>
#include <mmdeviceapi.h>
#include <audiopolicy.h>
#include <functiondiscoverykeys_devpkey.h>
#include <roapi.h>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cwchar>
#include <tlhelp32.h>
#include <map>
#include <string>
#include <vector>
#include <algorithm>
#include <wrl/client.h>
#include <wrl/implements.h>

#ifndef VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK
#define VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK L"VAD\\Process_Loopback"
#endif

static const double OUT_RATE = 16000;
static HANDLE out;

static void fail(const char* what, HRESULT hr) {
    fprintf(stderr, "sysaudio: %s failed (0x%08lx)\n", what, (unsigned long)hr);
    fflush(stderr);
    ExitProcess(1);
}

static void write(const std::vector<float>& v) {
    if (v.empty()) return;
    DWORD n = 0, size = (DWORD)(v.size() * sizeof(float));
    if (!WriteFile(out, v.data(), size, &n, nullptr) || n != size) ExitProcess(0); // reader gone
}

/** Mono input at [rate] → 16 kHz: a windowed-sinc low-pass below 8 kHz, then linear interpolation between samples. */
struct Resampler {
    double step, pos = 0; // pos: the next output sample, in filtered input samples; -1 is the previous block's last
    float prev = 0;
    std::vector<float> taps, hist, filtered;
    size_t at = 0; // hist is a ring of taps.size() samples, at = the oldest
    explicit Resampler(double rate) : step(rate / OUT_RATE) {
        const int n = 63;
        double cut = 7200 / rate, sum = 0;
        for (int i = 0; i < n; i++) {
            double x = i - (n - 1) / 2.0;
            double s = x == 0 ? 2 * cut : sin(2 * M_PI * cut * x) / (M_PI * x);
            double w = 0.42 - 0.5 * cos(2 * M_PI * i / (n - 1)) + 0.08 * cos(4 * M_PI * i / (n - 1)); // Blackman
            taps.push_back((float)(s * w)); sum += s * w;
        }
        for (auto& t : taps) t = (float)(t / sum);
        hist.assign(n, 0.f);
    }
    void push(const float* in, size_t count, std::vector<float>& result) {
        size_t n = taps.size();
        filtered.clear();
        for (size_t i = 0; i < count; i++) {
            hist[at] = in[i]; at = (at + 1) % n;
            float acc = 0;
            for (size_t k = 0; k < n; k++) acc += taps[k] * hist[(at + k) % n];
            filtered.push_back(acc);
        }
        long size = (long)filtered.size();
        for (;;) {
            long i = (long)floor(pos);
            if (i + 1 >= size) break; // the next sample is in the next block
            float a = i < 0 ? prev : filtered[i], b = filtered[i + 1];
            result.push_back((float)(a + (b - a) * (pos - i)));
            pos += step;
        }
        pos -= size;
        if (size) prev = filtered.back();
    }
};

/** Reads [client] until the stream ends, filling gaps with silence. [followDevice]: the default device may change. */
static bool runCapture(IAudioClient* client, WAVEFORMATEX* format, double seconds, ULONGLONG started, bool followDevice) {
    bool isFloat = format->wFormatTag == WAVE_FORMAT_IEEE_FLOAT ||
        (format->wFormatTag == WAVE_FORMAT_EXTENSIBLE &&
         ((WAVEFORMATEXTENSIBLE*)format)->SubFormat == KSDATAFORMAT_SUBTYPE_IEEE_FLOAT);
    int channels = format->nChannels, bits = format->wBitsPerSample;
    if (!(isFloat && bits == 32) && !(!isFloat && (bits == 16 || bits == 32))) fail("mix format", E_FAIL);
    HRESULT hr = client->Initialize(AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK, 2000000 /* 200 ms */, 0,
                                    format, nullptr);
    if (FAILED(hr)) fail("IAudioClient::Initialize", hr);
    IAudioCaptureClient* cap = nullptr;
    hr = client->GetService(__uuidof(IAudioCaptureClient), (void**)&cap);
    if (FAILED(hr)) fail("IAudioCaptureClient", hr);
    hr = client->Start();
    if (FAILED(hr)) fail("IAudioClient::Start", hr);
    double rate = format->nSamplesPerSec;

    Resampler rs(rate);
    std::vector<float> mono, result;
    // loopback leaves out the time nothing plays: after 100 ms without a packet, that time is written as silence
    ULONGLONG lastData = GetTickCount64();
    double silent = 0; // input frames of silence written since lastData
    bool lost = false;
    // the last 5 s: packets, silent packets, frames, peak
    ULONGLONG statAt = GetTickCount64();
    unsigned packets = 0, silentPackets = 0; double frames5 = 0; float peak = 0;
    for (;;) {
        Sleep(10);
        result.clear();
        UINT32 packet = 0;
        while (SUCCEEDED(hr = cap->GetNextPacketSize(&packet)) && packet > 0) {
            BYTE* data = nullptr; UINT32 frames = 0; DWORD flags = 0;
            hr = cap->GetBuffer(&data, &frames, &flags, nullptr, nullptr);
            if (FAILED(hr)) break;
            mono.assign(frames, 0.f);
            packets++; frames5 += frames;
            if (flags & AUDCLNT_BUFFERFLAGS_SILENT) silentPackets++;
            else {
                for (UINT32 f = 0; f < frames; f++) {
                    float s = 0;
                    for (int c = 0; c < channels; c++) {
                        size_t i = (size_t)f * channels + c;
                        if (isFloat) s += ((float*)data)[i];
                        else if (bits == 16) s += ((short*)data)[i] / 32768.f;
                        else s += ((int*)data)[i] / 2147483648.f;
                    }
                    mono[f] = s / channels;
                    if (fabsf(mono[f]) > peak) peak = fabsf(mono[f]);
                }
            }
            cap->ReleaseBuffer(frames);
            rs.push(mono.data(), mono.size(), result);
        }
        if (FAILED(hr)) { lost = true; break; } // AUDCLNT_E_DEVICE_INVALIDATED and the like: start over
        ULONGLONG now = GetTickCount64();
        if (!result.empty()) { lastData = now; silent = 0; }
        else if (now - lastData > 100) {
            double due = (now - lastData - 100) / 1000.0 * rate;
            if (due > silent) {
                size_t n = (size_t)(due - silent);
                mono.assign(n, 0.f);
                rs.push(mono.data(), n, result);
                silent += n;
            }
        }
        write(result);
        if (now - statAt >= 5000) {
            fprintf(stderr, "sysaudio: 5 s: %u packets (%u silent), %.1f s of sound, peak %.4f\n", packets, silentPackets,
                    frames5 / rate, peak);
            fflush(stderr);
            statAt = now; packets = silentPackets = 0; frames5 = 0; peak = 0;
        }
        if (seconds > 0 && (GetTickCount64() - started) / 1000.0 >= seconds) break;
    }
    client->Stop();
    cap->Release();
    if (lost && followDevice) { fprintf(stderr, "sysaudio: output device changed, following the new default\n"); fflush(stderr); }
    return !lost;
}

/** One loopback stream on the current default device; false when the device went away (start again). */
static bool captureDevice(double seconds, ULONGLONG started) {
    IMMDeviceEnumerator* devices = nullptr;
    HRESULT hr = CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, __uuidof(IMMDeviceEnumerator),
                                  (void**)&devices);
    if (FAILED(hr)) fail("MMDeviceEnumerator", hr);
    IMMDevice* device = nullptr;
    hr = devices->GetDefaultAudioEndpoint(eRender, eConsole, &device);
    if (FAILED(hr)) fail("GetDefaultAudioEndpoint (no output device?)", hr);
    IAudioClient* client = nullptr;
    hr = device->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, (void**)&client);
    if (FAILED(hr)) fail("IAudioClient", hr);
    WAVEFORMATEX* format = nullptr;
    hr = client->GetMixFormat(&format);
    if (FAILED(hr)) fail("GetMixFormat", hr);
    // the device's name as Windows' sound settings show it (UTF-8)
    char name[256] = "?";
    IPropertyStore* props = nullptr;
    if (SUCCEEDED(device->OpenPropertyStore(STGM_READ, &props))) {
        PROPVARIANT v; PropVariantInit(&v);
        if (SUCCEEDED(props->GetValue(PKEY_Device_FriendlyName, &v)) && v.vt == VT_LPWSTR)
            WideCharToMultiByte(CP_UTF8, 0, v.pwszVal, -1, name, sizeof name, nullptr, nullptr);
        PropVariantClear(&v); props->Release();
    }
    fprintf(stderr, "sysaudio: capturing \"%s\" %d Hz x %d -> 16 kHz mono\n", name, (int)format->nSamplesPerSec,
            format->nChannels);
    fflush(stderr);
    bool ok = runCapture(client, format, seconds, started, true);
    client->Release(); CoTaskMemFree(format); device->Release(); devices->Release();
    return ok;
}

/**
 * COM handler for ActivateAudioInterfaceAsync; waits on [done] until Windows has the client (or an error).
 * FtmBase makes it agile (free-threaded): without it Windows returns E_ILLEGAL_METHOD_CALL for process loopback.
 */
class ActivationHandler
    : public Microsoft::WRL::RuntimeClass<Microsoft::WRL::RuntimeClassFlags<Microsoft::WRL::ClassicCom>,
                                          IActivateAudioInterfaceCompletionHandler, Microsoft::WRL::FtmBase> {
public:
    explicit ActivationHandler(HANDLE done) : done_(done) {}
    HRESULT resultHr = E_FAIL;
    Microsoft::WRL::ComPtr<IUnknown> result;

    HRESULT STDMETHODCALLTYPE ActivateCompleted(IActivateAudioInterfaceAsyncOperation* op) override {
        Microsoft::WRL::ComPtr<IUnknown> unk;
        HRESULT hr = op->GetActivateResult(&resultHr, unk.GetAddressOf());
        if (SUCCEEDED(hr) && SUCCEEDED(resultHr)) result = unk;
        else if (FAILED(hr)) resultHr = hr; // GetActivateResult itself failed
        SetEvent(done_);
        return S_OK;
    }

private:
    HANDLE done_;
};

/** A loopback client for [pid] and its child processes (Windows 11 process loopback). */
static IAudioClient* activateProcess(DWORD pid) {
    // The activation params are an opaque VT_BLOB for ActivateAudioInterfaceAsync; its layout is the one of
    // AUDIOCLIENT_ACTIVATION_PARAMS (ActivationType, TargetProcessId, ProcessLoopbackMode). Spell it out here because
    // some Windows SDKs do not declare that struct, and the API only reads these bytes.
    struct ProcessLoopbackBlob {
        DWORD activationType;      // AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK
        DWORD targetProcessId;
        DWORD processLoopbackMode; // PROCESS_LOOPBACK_MODE_INCLUDE_TARGET_PROCESS_TREE
    } params = { 1, pid, 0 };

    PROPVARIANT pv;
    PropVariantInit(&pv);
    pv.vt = VT_BLOB;
    pv.blob.cbSize = sizeof(params);
    pv.blob.pBlobData = (BYTE*)&params;

    HANDLE done = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    if (!done) fail("CreateEvent", HRESULT_FROM_WIN32(GetLastError()));
    Microsoft::WRL::ComPtr<ActivationHandler> handler = Microsoft::WRL::Make<ActivationHandler>(done);
    if (!handler) fail("Make<ActivationHandler>", E_OUTOFMEMORY);
    Microsoft::WRL::ComPtr<IActivateAudioInterfaceAsyncOperation> op;
    HRESULT hr = ActivateAudioInterfaceAsync(VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK, __uuidof(IAudioClient), &pv,
                                             handler.Get(), op.GetAddressOf());
    // no PropVariantClear: VT_BLOB would CoTaskMemFree the stack struct it points at
    if (FAILED(hr)) {
        CloseHandle(done);
        fail("ActivateAudioInterfaceAsync (process loopback needs Windows 11)", hr);
    }
    DWORD wait = WaitForSingleObject(done, 15000);
    if (wait != WAIT_OBJECT_0) {
        fprintf(stderr, "sysaudio: process loopback activation timed out\n");
        fflush(stderr);
        ExitProcess(1); // the process is ending; the handler and operation are left to the OS
    }
    IAudioClient* client = nullptr;
    if (SUCCEEDED(handler->resultHr) && handler->result)
        handler->result->QueryInterface(__uuidof(IAudioClient), (void**)&client);
    HRESULT resultHr = handler->resultHr;
    handler.Reset();
    op.Reset();
    CloseHandle(done);
    if (FAILED(resultHr) || !client) fail("process loopback activation", resultHr);
    return client;
}

/** The default render device's mix format. A process-loopback client has no GetMixFormat (E_NOTIMPL); this is the
 *  format its Initialize takes, as in the Windows application-loopback sample. */
static WAVEFORMATEX* deviceMixFormat() {
    IMMDeviceEnumerator* devices = nullptr;
    HRESULT hr = CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, __uuidof(IMMDeviceEnumerator),
                                  (void**)&devices);
    if (FAILED(hr)) fail("MMDeviceEnumerator", hr);
    IMMDevice* device = nullptr;
    hr = devices->GetDefaultAudioEndpoint(eRender, eConsole, &device);
    if (FAILED(hr)) fail("GetDefaultAudioEndpoint (no output device?)", hr);
    IAudioClient* client = nullptr;
    hr = device->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, (void**)&client);
    if (FAILED(hr)) fail("IAudioClient (mix format)", hr);
    WAVEFORMATEX* format = nullptr;
    hr = client->GetMixFormat(&format);
    client->Release(); device->Release(); devices->Release();
    if (FAILED(hr)) fail("GetMixFormat", hr);
    return format;
}

/** Captures one process tree; a process that ended (stream invalidated) simply ends the capture. */
static DWORD rootProcess(DWORD pid); // defined with the session listing below

static void captureProcess(DWORD pid, double seconds, ULONGLONG started) {
    DWORD target = rootProcess(pid);
    if (target != pid)
        fprintf(stderr, "sysaudio: audio session pid %lu belongs to the process tree of pid %lu\n",
                (unsigned long)pid, (unsigned long)target);
    WAVEFORMATEX* format = deviceMixFormat();
    IAudioClient* client = activateProcess(target);
    fprintf(stderr, "sysaudio: capturing process tree of pid %lu, %d Hz x %d -> 16 kHz mono\n", (unsigned long)target,
            (int)format->nSamplesPerSec, format->nChannels);
    fflush(stderr);
    runCapture(client, format, seconds, started, false);
    client->Release();
    CoTaskMemFree(format);
}

// ---- listing the apps that have an audio session ---------------------------------------------------------------

static std::string utf8(const wchar_t* w) {
    if (!w) return "";
    int n = WideCharToMultiByte(CP_UTF8, 0, w, -1, nullptr, 0, nullptr, nullptr);
    if (n <= 0) return "";
    std::vector<char> buf((size_t)n);
    WideCharToMultiByte(CP_UTF8, 0, w, -1, buf.data(), n, nullptr, nullptr);
    return std::string(buf.data());
}

static std::string processName(DWORD pid) {
    HANDLE h = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (!h) return "";
    wchar_t path[1024];
    DWORD n = (DWORD)(sizeof path / sizeof path[0]);
    std::string name;
    if (QueryFullProcessImageNameW(h, 0, path, &n)) {
        const wchar_t* base = wcsrchr(path, L'\\');
        if (!base) base = wcsrchr(path, L'/');
        name = utf8(base ? base + 1 : path);
    }
    CloseHandle(h);
    return name;
}

/**
 * The topmost ancestor with the same exe name. A browser's audio session belongs to a child utility
 * (msedge.exe --type=utility --utility-sub-type=audio), while process loopback includes only the target and its
 * descendants; targeting that utility captures nothing. Walking up to the browser root makes the whole tree included.
 */
static DWORD rootProcess(DWORD pid) {
    HANDLE snap = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
    if (snap == INVALID_HANDLE_VALUE) return pid;
    std::map<DWORD, std::pair<DWORD, std::wstring>> procs;
    PROCESSENTRY32W e{};
    e.dwSize = sizeof(e);
    if (Process32FirstW(snap, &e)) {
        do {
            procs[e.th32ProcessID] = { e.th32ParentProcessID, e.szExeFile };
        } while (Process32NextW(snap, &e));
    }
    CloseHandle(snap);
    auto self = procs.find(pid);
    if (self == procs.end() || self->second.second.empty()) return pid;
    const std::wstring name = self->second.second;
    DWORD cur = pid;
    for (int i = 0; i < 64; i++) {
        auto it = procs.find(cur);
        if (it == procs.end()) break;
        auto parent = procs.find(it->second.first);
        if (parent == procs.end() || _wcsicmp(parent->second.second.c_str(), name.c_str()) != 0) break;
        cur = parent->first;
    }
    return cur;
}

static std::string jsonEscape(const std::string& s) {    std::string o;
    o.reserve(s.size() + 8);
    for (unsigned char c : s) {
        switch (c) {
        case '"': o += "\\\""; break;
        case '\\': o += "\\\\"; break;
        case '\n': o += "\\n"; break;
        case '\r': o += "\\r"; break;
        case '\t': o += "\\t"; break;
        default:
            if (c < 0x20) {
                char buf[8];
                snprintf(buf, sizeof buf, "\\u%04x", c);
                o += buf;
            } else o += (char)c;
        }
    }
    return o;
}

static const char* stateName(AudioSessionState s) {
    return s == AudioSessionStateActive ? "active" : s == AudioSessionStateInactive ? "inactive" : "expired";
}

/** One JSON line per app with a session on the default output device; the UI shows this list as the audio source. */
static void listAudioApps() {
    IMMDeviceEnumerator* devices = nullptr;
    HRESULT hr = CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, __uuidof(IMMDeviceEnumerator),
                                  (void**)&devices);
    if (FAILED(hr)) fail("MMDeviceEnumerator", hr);
    IMMDevice* device = nullptr;
    hr = devices->GetDefaultAudioEndpoint(eRender, eConsole, &device);
    if (FAILED(hr)) fail("GetDefaultAudioEndpoint (no output device?)", hr);
    IAudioSessionManager2* manager = nullptr;
    hr = device->Activate(__uuidof(IAudioSessionManager2), CLSCTX_ALL, nullptr, (void**)&manager);
    if (FAILED(hr)) fail("IAudioSessionManager2", hr);
    IAudioSessionEnumerator* sessions = nullptr;
    hr = manager->GetSessionEnumerator(&sessions);
    if (FAILED(hr)) fail("GetSessionEnumerator", hr);

    std::map<DWORD, std::pair<std::string, std::string>> byPid; // root pid -> (name, state)
    int count = 0;
    sessions->GetCount(&count);
    for (int i = 0; i < count; i++) {
        IAudioSessionControl* ctl = nullptr;
        if (FAILED(sessions->GetSession(i, &ctl)) || !ctl) continue;
        IAudioSessionControl2* ctl2 = nullptr;
        if (SUCCEEDED(ctl->QueryInterface(__uuidof(IAudioSessionControl2), (void**)&ctl2)) && ctl2) {
            DWORD pid = 0;
            AudioSessionState state = AudioSessionStateExpired;
            ctl2->GetProcessId(&pid);
            ctl2->GetState(&state);
            if (pid != 0 && state != AudioSessionStateExpired) {
                // a browser's session belongs to an audio utility child: list its root so --pid includes the tree
                DWORD root = rootProcess(pid);
                std::string st = stateName(state);
                auto it = byPid.find(root);
                // keep the active state when several sessions of one process report differently
                if (it == byPid.end() || (st == "active" && it->second.second != "active")) {
                    std::string name = processName(root);
                    if (name.empty()) name = processName(pid);
                    byPid[root] = { name, st };
                }
            }
            ctl2->Release();
        }
        ctl->Release();
    }
    sessions->Release();
    manager->Release();
    device->Release();
    devices->Release();

    std::vector<std::pair<DWORD, std::pair<std::string, std::string>>> apps(byPid.begin(), byPid.end());
    std::sort(apps.begin(), apps.end(), [](const auto& a, const auto& b) {
        if ((a.second.second == "active") != (b.second.second == "active")) return a.second.second == "active";
        if (a.second.first != b.second.first) return a.second.first < b.second.first;
        return a.first < b.first;
    });
    for (const auto& a : apps) {
        if (a.second.first.empty()) continue;
        printf("{\"pid\":%lu,\"name\":\"%s\",\"state\":\"%s\"}\n", (unsigned long)a.first,
               jsonEscape(a.second.first).c_str(), a.second.second.c_str());
    }
    fflush(stdout);
}

int main(int argc, char** argv) {
    out = GetStdHandle(STD_OUTPUT_HANDLE);
    // ActivateAudioInterfaceAsync is a WinRT-style API: it needs RoInitialize, not only CoInitializeEx
    HRESULT hr = RoInitialize(RO_INIT_MULTITHREADED);
    if (FAILED(hr) && hr != RPC_E_CHANGED_MODE) fail("RoInitialize", hr);

    if (argc > 1 && (strcmp(argv[1], "--list") == 0 || strcmp(argv[1], "-l") == 0)) {
        listAudioApps();
        RoUninitialize();
        return 0;
    }

    DWORD pid = 0;
    int argi = 1;
    if (argc > 2 && strcmp(argv[1], "--pid") == 0) {
        pid = (DWORD)strtoul(argv[2], nullptr, 10);
        argi = 3;
    }
    double seconds = argc > argi ? atof(argv[argi]) : 0;
    ULONGLONG started = GetTickCount64();
    if (pid != 0) {
        captureProcess(pid, seconds, started);
    } else {
        while (!captureDevice(seconds, started)) Sleep(200);
    }
    RoUninitialize();
    return 0;
}