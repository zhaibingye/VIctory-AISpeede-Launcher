// SPDX-License-Identifier: GPL-3.0-only
// x64 NVAPI DRS V1 ABI. See NVIDIA/nvapi nvapi{,_interface}.h and
// larpcity/larp v1.3.1 apps/larp/src/nvprofile.rs (setting and byte units).
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include "win-handle.h"
#include <shellapi.h>
#include <wincrypt.h>
#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#pragma comment(lib, "shell32.lib")
#pragma comment(lib, "crypt32.lib")

namespace {
using U32 = uint32_t;
using Handle = void*;
using Query = void* (__cdecl*)(U32);
using Name = wchar_t[2048];
using std::wstring;
constexpr U32 heapId = 0x001ABC0F;
constexpr int noSetting = -160, noExe = -166;
constexpr int declined = 2, changed = 3, unsafeProfile = 4;
constexpr wchar_t program[] = L"larp.exe";

struct Profile {
    U32 version;
    Name name;
    U32 gpu, predefined, applications, settings;
};
struct App {
    U32 version, predefined;
    Name name, friendly, launcher;
};
struct Setting {
    U32 version;
    Name name;
    U32 id, type, location, predefined, valid;
    BYTE previous[4100];
    U32 value;
    BYTE rest[4096];
};
static_assert(sizeof(Profile) == 4116 && sizeof(App) == 12296 && sizeof(Setting) == 12320);
template<class T> T drsStruct() {
    T value{};
    value.version = static_cast<U32>(sizeof(T)) | (1u << 16);
    return value;
}

void check(int status) {
    if (status != 0) throw status;
}

wstring field(const Name& value) {
    const size_t n = wcsnlen_s(value, _countof(value));
    if (n == _countof(value) || std::any_of(value, value + n, [](wchar_t c) { return c < 32; }))
        throw unsafeProfile;
    return wstring(value, n);
}

bool isLarp(const wstring& name) {
    return !_wcsicmp(name.c_str() + (name.find_last_of(L"\\/") + 1), program);
}

std::string utf8(const wstring& name) {
    const int n = static_cast<int>(name.size());
    std::string out(name.size() * 4, '\0');
    int size = WideCharToMultiByte(CP_UTF8, WC_ERR_INVALID_CHARS, name.data(), n,
        out.data(), static_cast<int>(out.size()), nullptr, nullptr);
    if (!size) throw unsafeProfile;
    out.resize(size);
    return out;
}

struct Snapshot {
    Handle profile = nullptr;
    wstring name;
    bool hasValue = false;
    U32 bytes = 0;
    std::vector<wstring> apps, others;

    // Compare the complete association set and effective value across the UAC
    // boundary. A newly shared profile must be presented on the next launch.
    wstring stamp(const wstring& exe) const {
        wstring data = exe + L"\n" + name + L"\n" + (hasValue ? std::to_wstring(bytes) : L"default");
        for (const auto& app : apps) data += L"\n" + app;
        BYTE digest[32];
        DWORD size = sizeof(digest);
        if (!CryptHashCertificate2(L"SHA256", 0, nullptr, reinterpret_cast<const BYTE*>(data.data()),
                static_cast<DWORD>(data.size() * sizeof(wchar_t)), digest, &size) || size != sizeof(digest)) throw 1;
        wstring result;
        constexpr wchar_t digits[] = L"0123456789abcdef";
        for (BYTE b : digest) {
            result += digits[b >> 4];
            result += digits[b & 15];
        }
        return result;
    }

    void print(const wstring& exe) const {
        std::printf("profile=1\nbytes=%s\nstamp=%s\n",
            hasValue ? std::to_string(bytes).c_str() : "default", utf8(stamp(exe)).c_str());
        for (const auto& other : others) std::printf("other=%s\n", utf8(other).c_str());
        std::puts("end");
    }
};

class Drs {
    Query query;
    Handle session = nullptr, base = nullptr, global = nullptr;

    template<class... Args> int call(U32 id, Args... args) const {
        const auto fn = reinterpret_cast<int (__cdecl*)(Args...)>(query(id));
        if (!fn) throw 1;
        return fn(args...);
    }

    Handle find(const wchar_t* key) const {
        Handle result = nullptr;
        auto app = drsStruct<App>();
        int status = call(0xEEE566B2, session, key, &result, &app);
        if (status == noExe) return nullptr;
        check(status);
        requireLocal(result);
        if (!isLarp(field(app.name))) throw unsafeProfile;
        return result;
    }

    void requireLocal(Handle h) const {
        if (!h || h == base || h == global || h == INVALID_HANDLE_VALUE) throw unsafeProfile;
    }

    void members(Snapshot& state) const {
        auto info = drsStruct<Profile>();
        check(call(0x61CD6FD6, session, state.profile, &info));
        state.name = field(info.name);
        if (state.name.empty() || !info.applications || info.applications > 4096) throw unsafeProfile;
        bool matched = false;
        for (U32 index = 0; index < info.applications; ++index) {
            auto app = drsStruct<App>();
            U32 count = 1;
            check(call(0x7FA2173A, session, state.profile, index, &count, &app));
            if (count != 1) throw unsafeProfile;
            const auto name = field(app.name), launcher = field(app.launcher);
            if (name.empty()) throw unsafeProfile;
            state.apps.push_back(name + L"\t" + launcher);
            if (isLarp(name)) matched = true;
            else state.others.push_back(name);
            if (!launcher.empty() && !isLarp(launcher)) state.others.push_back(launcher);
        }
        if (!matched) throw unsafeProfile;
        std::sort(state.apps.begin(), state.apps.end());
        std::sort(state.others.begin(), state.others.end());
        state.others.erase(std::unique(state.others.begin(), state.others.end()), state.others.end());
    }

public:
    explicit Drs(Query api) : query(api) {
        check(call(0x0150E828));
        check(call(0x0694D52E, &session));
    }
    ~Drs() {
        if (auto destroy = reinterpret_cast<int (__cdecl*)(Handle)>(query(0xDAD9CFF8))) destroy(session);
    }

    Snapshot inspect(const wstring& exe) {
        check(call(0x375DBD6B, session));
        check(call(0xDA8466A0, session, &base));
        check(call(0x617BFF9F, session, &global));
        Snapshot state;
        state.profile = find(exe.c_str());
        if (state.profile) members(state);
        else if (find(program)) throw unsafeProfile; // basename alone targets another application
        auto setting = drsStruct<Setting>();
        const int status = call(0x73BF8338, session, state.profile ? state.profile : global, heapId, &setting);
        if (status != noSetting) {
            check(status);
            if (setting.type != 0 || setting.id != heapId) throw unsafeProfile;
            state.hasValue = true;
            state.bytes = setting.value;
        }
        return state;
    }

    int commit(const wstring& exe, U32 bytes, const wstring& stamp) {
        const auto current = inspect(exe);
        if (current.stamp(exe) != stamp) return changed;
        if (current.hasValue && current.bytes == bytes) return 0;
        Handle target = current.profile;
        if (!target) {
            // Never reuse a namesake profile or write to the inherited global profile.
            auto info = drsStruct<Profile>();
            wcscpy_s(info.name, L"VIctory Larp (shader heap)");
            check(call(0xCC176068, session, &info, &target));
            requireLocal(target);
            auto app = drsStruct<App>();
            wcscpy_s(app.name, program);
            wcscpy_s(app.friendly, program);
            check(call(0x4347A9DE, session, target, &app));
        }
        auto setting = drsStruct<Setting>();
        setting.id = heapId;
        setting.value = bytes;
        check(call(0x577DD202, session, target, &setting));
        check(call(0xFCBC7E14, session));
        return 0;
    }
};

Query driver() {
    HMODULE module = LoadLibraryExW(L"nvapi64.dll", nullptr, LOAD_LIBRARY_SEARCH_SYSTEM32);
    if (!module) throw 1;
    const auto proc = GetProcAddress(module, "nvapi_QueryInterface");
    if (!proc) throw 1;
    Query query;
    std::memcpy(&query, &proc, sizeof(query));
    return query;
}

// Run only this helper with elevation. The game path is a DRS lookup string,
// never an executable or script to load in this process.
int elevate(const wstring& exe, const wstring& mb, const wstring& stamp) {
    wchar_t self[32768];
    const DWORD n = GetModuleFileNameW(nullptr, self, _countof(self));
    if (!n || n >= _countof(self)) return 1;
    const wstring params = L"--commit \"" + exe + L"\" " + mb + L" " + stamp;
    SHELLEXECUTEINFOW request{sizeof(request)};
    request.fMask = SEE_MASK_NOCLOSEPROCESS | SEE_MASK_NOASYNC | SEE_MASK_FLAG_NO_UI;
    request.lpVerb = L"runas";
    request.lpFile = self;
    request.lpParameters = params.c_str();
    request.nShow = SW_HIDE;
    if (!ShellExecuteExW(&request)) return GetLastError() == ERROR_CANCELLED ? declined : 1;
    victory::Handle child(request.hProcess);
    DWORD code = 1;
    if (WaitForSingleObject(child.value, INFINITE) != WAIT_OBJECT_0 ||
        !GetExitCodeProcess(child.value, &code)) return 1;
    return static_cast<int>(code);
}
}

int wmain(int argc, wchar_t** argv) {
    SetErrorMode(SEM_FAILCRITICALERRORS | SEM_NOGPFAULTERRORBOX | SEM_NOOPENFILEERRORBOX);
    if (!SetDefaultDllDirectories(LOAD_LIBRARY_SEARCH_SYSTEM32) || (argc != 3 && argc != 5)) return 1;
    const wstring mode = argv[1], exe = argv[2];
    if (exe.size() >= 2048 || exe.find_first_of(L"\"\t\r\n") != wstring::npos ||
        !(exe.rfind(L"\\\\", 0) == 0 || exe.find(L":\\") == 1) || !isLarp(exe)) return 1;
    try {
        if (mode == L"--inspect" && argc == 3) {
            Drs(driver()).inspect(exe).print(exe);
            return 0;
        }
        if (argc != 5) return 1;
        const wstring mb = argv[3], stamp = argv[4];
        if ((mb != L"1024" && mb != L"2048") || stamp.size() != 64 ||
            stamp.find_first_not_of(L"0123456789abcdef") != wstring::npos) return 1;
        if (mode == L"--apply") return elevate(exe, mb, stamp);
        if (mode == L"--commit") return Drs(driver()).commit(exe, mb == L"1024" ? 1u << 30 : 2u << 30, stamp);
    } catch (int status) {
        std::printf("status=%d\n", status);
        if (status == unsafeProfile) return unsafeProfile;
    } catch (...) {
        return 1;
    }
    return 1;
}
