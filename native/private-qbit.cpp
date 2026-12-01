// Windows 10+, x64. Loaded into the launcher JVM: no watchdog or console process.
// An unnamed, non-inheritable KILL_ON_JOB_CLOSE handle is owned by this JVM only.
// JOB_LIST makes membership atomic with process creation (even if the JVM is killed inside CreateProcess).
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#include <shellapi.h>
#include <tlhelp32.h>
#include <winternl.h>
#include <jni.h>
#include <string>
#include <vector>
#include <memory>
#include <stdexcept>
#include <cstdint>
#pragma comment(lib, "shell32.lib")
#pragma comment(lib, "advapi32.lib")

namespace {
struct Handle {
    HANDLE h;
    explicit Handle(HANDLE v = nullptr) : h(v) {}
    ~Handle() { if (h && h != INVALID_HANDLE_VALUE) CloseHandle(h); }
    Handle(const Handle&) = delete;
    Handle& operator=(const Handle&) = delete;
    HANDLE release() { HANDLE v = h; h = nullptr; return v; }
};
void require(bool ok, const char* why) { if (!ok) throw std::runtime_error(why); }
void check(BOOL ok, const char* why) {
    if (!ok) { auto err = GetLastError(); throw std::runtime_error(std::string(why) + " (Win32 " + std::to_string(err) + ")"); }
}
void fail(JNIEnv* e, const char* what) {
    if (!e->ExceptionCheck()) e->ThrowNew(e->FindClass("java/io/IOException"), what);
}
std::wstring string(JNIEnv* e, jstring s) {
    require(s != nullptr, "Missing argument");
    std::wstring result(e->GetStringLength(s), L'\0');
    e->GetStringRegion(s, 0, static_cast<jsize>(result.size()), reinterpret_cast<jchar*>(result.data()));
    require(!e->ExceptionCheck() && result.find(L'\0') == std::wstring::npos, "Invalid argument");
    return result;
}
jstring string(JNIEnv* e, const std::wstring& s) { return e->NewString(reinterpret_cast<const jchar*>(s.data()), static_cast<jsize>(s.size())); }
jlong ticks(HANDLE h) {
    FILETIME c, exit, k, u;
    check(GetProcessTimes(h, &c, &exit, &k, &u), "GetProcessTimes");
    return (static_cast<jlong>(c.dwHighDateTime) << 32) | c.dwLowDateTime;
}
bool exited(HANDLE h, DWORD ms = 0) {
    auto status = WaitForSingleObject(h, ms);
    check(status != WAIT_FAILED, "WaitForSingleObject");
    return status == WAIT_OBJECT_0;
}
std::vector<unsigned char> owner(HANDLE p) {
    HANDLE t = nullptr; check(OpenProcessToken(p, TOKEN_QUERY, &t), "Query process owner");
    Handle token(t); DWORD n = 0;
    GetTokenInformation(t, TokenUser, nullptr, 0, &n);
    require(n && n <= 65536, "Invalid process owner");
    std::vector<unsigned char> data(n);
    check(GetTokenInformation(t, TokenUser, data.data(), n, &n), "Read process owner");
    return data;
}
bool sameUser(HANDLE h) {
    auto self = owner(GetCurrentProcess()), other = owner(h);
    return EqualSid(reinterpret_cast<TOKEN_USER*>(self.data())->User.Sid, reinterpret_cast<TOKEN_USER*>(other.data())->User.Sid) != FALSE;
}
std::wstring image(HANDLE h) {
    std::wstring s(32768, L'\0'); DWORD n = static_cast<DWORD>(s.size());
    check(QueryFullProcessImageNameW(h, 0, s.data(), &n), "QueryFullProcessImageName"); s.resize(n); return s;
}
std::vector<std::wstring> args(HANDLE h) {
    // ProcessCommandLineInformation (60): query the command line of the pinned process,
    // not WMI, a shell command, or an untrusted path supplied by a control record.
    using Query = NTSTATUS(NTAPI*)(HANDLE, ULONG, PVOID, ULONG, PULONG);
    auto query = reinterpret_cast<Query>(GetProcAddress(GetModuleHandleW(L"ntdll"), "NtQueryInformationProcess"));
    require(query != nullptr, "Cannot inspect private process arguments");
    alignas(void*) unsigned char buf[sizeof(UNICODE_STRING) + 65536 + 32]; ULONG n = 0;
    require(query(h, 60, buf, sizeof(buf), &n) >= 0 && n <= sizeof(buf) && n >= sizeof(UNICODE_STRING), "Cannot inspect process arguments");
    auto us = reinterpret_cast<const UNICODE_STRING*>(buf);
    auto addr = reinterpret_cast<uintptr_t>(us->Buffer), begin = reinterpret_cast<uintptr_t>(buf);
    require(addr >= begin && addr - begin <= n && us->Length <= n - (addr - begin) && !(us->Length % sizeof(wchar_t)), "Invalid process arguments");
    std::wstring cmd(us->Buffer, us->Length / sizeof(wchar_t));
    require(!cmd.empty() && cmd.find(L'\0') == std::wstring::npos, "Invalid process command line");
    int count = 0; LPWSTR* av = CommandLineToArgvW(cmd.c_str(), &count); check(av != nullptr, "CommandLineToArgvW");
    std::unique_ptr<void, decltype(&LocalFree)> alloc(av, LocalFree);
    require(count <= 4096, "Too many process arguments"); return {av, av + count};
}
std::vector<std::wstring> expected(JNIEnv* e, jstring exe, jstring profile, jstring name, jint port) {
    require(port > 0 && port <= 65535, "Invalid loopback port");
    return {string(e, exe), L"--profile=" + string(e, profile), L"--configuration=" + string(e, name),
            L"--webui-port=" + std::to_wstring(port), L"--confirm-legal-notice", L"--no-splash"};
}
// A fresh, sorted, double-NUL-terminated environment for THIS process only. In particular, do
// not inherit PATH, QT_*/QML*, QBT_*, OPENSSL_*, proxy variables or compatibility-layer hints.
// Construct OS locations via Win32, not caller-controlled environment values.
std::wstring systemDir(bool windows) {
    wchar_t buf[MAX_PATH + 1];
    UINT n = windows ? GetSystemWindowsDirectoryW(buf, MAX_PATH + 1) : GetSystemDirectoryW(buf, MAX_PATH + 1);
    require(n && n <= MAX_PATH, "Cannot determine Windows system directory");
    return {buf, n};
}
std::vector<wchar_t> environment(const std::wstring& dir, const std::wstring& profile, const std::wstring& system) {
    require(!dir.empty() && dir.find(L';') == std::wstring::npos, "Unsafe Qt plugin search path");
    auto windows = systemDir(true);
    // SetDllDirectory is inherited *outside* the environment block. jpackage explicitly sets
    // it to the trusted bundled runtime/bin; don't silently pass any other search location or
    // change the JVM's process-wide loader state even briefly.
    std::wstring inherited(32768, L'\0');
    const DWORD n = GetDllDirectoryW(static_cast<DWORD>(inherited.size()), inherited.data());
    require(n < inherited.size(), "Cannot inspect inherited DLL directory");
    inherited.resize(n);
    const auto parent = dir.substr(0, dir.find_last_of(L'\\'));
    require(inherited.empty() || _wcsicmp(inherited.c_str(), (parent + L"\\runtime\\bin").c_str()) == 0
            || _wcsicmp(inherited.c_str(), system.c_str()) == 0, "Unexpected inherited DLL search directory");
    const std::vector<std::wstring> entries = {
        L"NoDefaultCurrentDirectoryInExePath=1", L"OPENSSL_CONF=NUL", L"PATH=" + system,
        L"QT_PLUGIN_PATH=" + dir + L"\\plugins", L"QT_QPA_PLATFORM=windows",
        L"QT_QPA_PLATFORM_PLUGIN_PATH=" + dir + L"\\plugins\\platforms",
        L"SystemRoot=" + windows, L"TEMP=" + profile, L"TMP=" + profile, L"windir=" + windows
    };
    std::vector<wchar_t> block;
    for (const auto& entry : entries) {
        block.insert(block.end(), entry.begin(), entry.end()); block.push_back(L'\0');
    }
    block.push_back(L'\0'); return block;
}
struct Attrs {
    std::vector<unsigned char> data;
    LPPROC_THREAD_ATTRIBUTE_LIST p;
    Attrs() {
        SIZE_T n = 0; InitializeProcThreadAttributeList(nullptr, 2, 0, &n);
        require(n != 0, "Cannot size process attributes"); data.resize(n); p = reinterpret_cast<LPPROC_THREAD_ATTRIBUTE_LIST>(data.data());
        check(InitializeProcThreadAttributeList(p, 2, 0, &n), "InitializeProcThreadAttributeList");
    }
    ~Attrs() { DeleteProcThreadAttributeList(p); }
};
// A PID is only a discovery hint. Never operate on a replacement process after an exit.
HANDLE openPid(jlong pid, DWORD access) {
    require(pid > 0 && pid <= MAXDWORD, "Invalid pid");
    auto h = OpenProcess(access | SYNCHRONIZE | PROCESS_QUERY_LIMITED_INFORMATION, FALSE, static_cast<DWORD>(pid));
    if (!h && GetLastError() != ERROR_INVALID_PARAMETER) check(FALSE, "OpenProcess to confirm qBittorrent identity");
    return h;
}
}

extern "C" JNIEXPORT void JNICALL Java_launcher_QbitKernel_spawn(JNIEnv* e, jobject, jstring exe, jstring profile, jstring name, jint port, jlongArray out) {
    try {
        auto av = expected(e, exe, profile, name, port); std::wstring cmd;
        for (auto& a : av) {
            require(!a.empty() && a.back() != L'\\' && a.find(L'"') == std::wstring::npos, "Invalid launch argument");
            if (!cmd.empty()) cmd += L' '; cmd += L'"' + a + L'"';
        }
        auto dir = av.front().substr(0, av.front().find_last_of(L'\\'));
        Handle job(CreateJobObjectW(nullptr, nullptr)); check(job.h != nullptr, "CreateJobObject");
        JOBOBJECT_EXTENDED_LIMIT_INFORMATION limits{}; limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
        check(SetInformationJobObject(job.h, JobObjectExtendedLimitInformation, &limits, sizeof(limits)), "SetInformationJobObject");
        Attrs attrs; check(UpdateProcThreadAttribute(attrs.p, 0, PROC_THREAD_ATTRIBUTE_JOB_LIST, &job.h, sizeof(HANDLE), nullptr, nullptr), "Set atomic process job");
        DWORD64 policy = PROCESS_CREATION_MITIGATION_POLICY_EXTENSION_POINT_DISABLE_ALWAYS_ON
                       | PROCESS_CREATION_MITIGATION_POLICY_IMAGE_LOAD_NO_REMOTE_ALWAYS_ON;
        check(UpdateProcThreadAttribute(attrs.p, 0, PROC_THREAD_ATTRIBUTE_MITIGATION_POLICY, &policy, sizeof(policy), nullptr, nullptr), "Restrict private image loading");
        auto system = systemDir(false); auto env = environment(dir, string(e, profile), system);
        STARTUPINFOEXW si{}; si.StartupInfo.cb = sizeof(si); si.lpAttributeList = attrs.p; PROCESS_INFORMATION pi{};
        check(CreateProcessW(av.front().c_str(), cmd.data(), nullptr, nullptr, FALSE,
                             EXTENDED_STARTUPINFO_PRESENT | CREATE_NO_WINDOW | CREATE_UNICODE_ENVIRONMENT,
                             env.data(), system.c_str(), &si.StartupInfo, &pi), "Create contained qBittorrent");
        Handle process(pi.hProcess), thread(pi.hThread);
        jlong values[] = {reinterpret_cast<jlong>(job.h), reinterpret_cast<jlong>(process.h), pi.dwProcessId, ticks(process.h)};
        e->SetLongArrayRegion(out, 0, 4, values);
        if (!e->ExceptionCheck()) { job.release(); process.release(); } // ownership transferred, no JNI global refs
    } catch (const std::exception& ex) { fail(e, ex.what()); }
}
extern "C" JNIEXPORT jboolean JNICALL Java_launcher_QbitKernel_waitExit(JNIEnv* e, jobject, jlong process, jint ms) {
    try { return exited(reinterpret_cast<HANDLE>(process), ms); }
    catch (const std::exception& ex) { fail(e, ex.what()); return false; }
}
extern "C" JNIEXPORT void JNICALL Java_launcher_QbitKernel_finish(JNIEnv* e, jobject, jlong job, jlong process) {
    try {
        HANDLE h = reinterpret_cast<HANDLE>(job);
        // Confirm even descendants are gone; don't declare success just because the leader exited.
        auto deadline = GetTickCount64() + 5000; bool sent = false;
        for (;;) {
            JOBOBJECT_BASIC_ACCOUNTING_INFORMATION info{};
            check(QueryInformationJobObject(h, JobObjectBasicAccountingInformation, &info, sizeof(info), nullptr), "Query active job processes");
            if (!info.ActiveProcesses) break;
            if (!sent) { check(TerminateJobObject(h, 1), "Terminate private job"); sent = true; }
            require(GetTickCount64() < deadline, "Cannot confirm termination of the private job"); Sleep(25);
        }
        require(exited(reinterpret_cast<HANDLE>(process), 1000), "Private process did not exit");
        CloseHandle(reinterpret_cast<HANDLE>(process)); CloseHandle(h);
    } catch (const std::exception& ex) { fail(e, ex.what()); } // preserve handles for retry on failure
}
extern "C" JNIEXPORT jlongArray JNICALL Java_launcher_QbitKernel_candidates(JNIEnv* e, jobject) {
    try {
        // Image name is a read-only discovery filter, NEVER termination authority.
        Handle snap(CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0)); check(snap.h != INVALID_HANDLE_VALUE, "Create process snapshot");
        PROCESSENTRY32W entry{}; entry.dwSize = sizeof(entry); check(Process32FirstW(snap.h, &entry), "Read process snapshot");
        std::vector<jlong> found;
        do {
            if (_wcsicmp(entry.szExeFile, L"qbittorrent.exe") == 0) {
                require(found.size() < 256, "Too many qBittorrent candidates"); found.push_back(entry.th32ProcessID);
            }
        } while (Process32NextW(snap.h, &entry));
        require(GetLastError() == ERROR_NO_MORE_FILES, "Incomplete process snapshot");
        auto n = static_cast<jsize>(found.size()); auto out = e->NewLongArray(n);
        if (out && n) e->SetLongArrayRegion(out, 0, n, found.data()); return out;
    } catch (const std::exception& ex) { fail(e, ex.what()); return nullptr; }
}
extern "C" JNIEXPORT jobjectArray JNICALL Java_launcher_QbitKernel_inspect(JNIEnv* e, jobject, jlong pid) {
    try {
        Handle h(openPid(pid, 0)); if (!h.h || exited(h.h)) return nullptr;
        try {
            if (!sameUser(h.h)) return nullptr;
            auto av = args(h.h); av.insert(av.begin(), image(h.h)); av.insert(av.begin(), std::to_wstring(ticks(h.h)));
            auto out = e->NewObjectArray(static_cast<jsize>(av.size()), e->FindClass("java/lang/String"), nullptr);
            if (!out) return nullptr;
            for (jsize i = 0; i < static_cast<jsize>(av.size()); ++i) {
                auto s = string(e, av[i]); if (!s) return nullptr;
                e->SetObjectArrayElement(out, i, s); e->DeleteLocalRef(s); if (e->ExceptionCheck()) return nullptr;
            }
            return out;
        } catch (...) { if (exited(h.h)) return nullptr; throw; }
    } catch (const std::exception& ex) { fail(e, ex.what()); return nullptr; }
}
extern "C" JNIEXPORT jboolean JNICALL Java_launcher_QbitKernel_waitMatch(JNIEnv* e, jobject, jlong pid, jlong born, jint ms) {
    try { Handle h(openPid(pid, 0)); return !h.h || ticks(h.h) != born || exited(h.h, ms); }
    catch (const std::exception& ex) { fail(e, ex.what()); return false; }
}
extern "C" JNIEXPORT void JNICALL Java_launcher_QbitKernel_stopMatch(JNIEnv* e, jobject, jlong pid, jlong born,
                                        jstring exe, jstring profile, jstring name, jint port) {
    try {
        auto av = expected(e, exe, profile, name, port);
        Handle h(openPid(pid, PROCESS_TERMINATE)); if (!h.h || exited(h.h) || ticks(h.h) != born) return;
        // Recheck all identity evidence on THIS handle, then use only this same handle.
        try {
            require(sameUser(h.h) && _wcsicmp(image(h.h).c_str(), av.front().c_str()) == 0 && args(h.h) == av, "Private process identity changed");
            check(TerminateProcess(h.h, 1), "Stop abandoned private qBittorrent");
            require(exited(h.h, 5000), "Cannot confirm abandoned qBittorrent exit");
        } catch (...) { if (exited(h.h)) return; throw; }
    } catch (const std::exception& ex) { fail(e, ex.what()); }
}
