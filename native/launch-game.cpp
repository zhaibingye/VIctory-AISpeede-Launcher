// Build in an x64 MSVC tools prompt: cl /std:c++17 /EHsc /W4 /MT /utf-8 launch-game.cpp
// Kotlin ProcessBuilder starts this helper directly and reads its stdout/stderr.
// PID=... means CREATED, not ready. Only the helper exit status confirms startup/completion.
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#include <tlhelp32.h>
#include <cstdio>
#include <cwchar>
#include <exception>
#include <filesystem>
#include <string>
#include <string_view>

#pragma comment(lib, "user32.lib")

namespace {
constexpr DWORD pollMs = 200;
constexpr ULONGLONG stableMs = 2000;
constexpr ULONGLONG startupMs = 180000;

struct Handle {
    HANDLE value;
    explicit Handle(HANDLE h = nullptr) : value(h) {}
    Handle(const Handle&) = delete;
    Handle& operator=(const Handle&) = delete;
    ~Handle() { if (value && value != INVALID_HANDLE_VALUE) CloseHandle(value); }
};

int failure(const char* message) {
    std::fprintf(stderr, "launch-game: %s\n", message);
    return 1;
}

int winError(const char* operation, DWORD code) {
    wchar_t wide[512];
    DWORD size = FormatMessageW(FORMAT_MESSAGE_FROM_SYSTEM | FORMAT_MESSAGE_IGNORE_INSERTS,
                                nullptr, code, 0, wide, 512, nullptr);
    while (size && (wide[size - 1] == L'\r' || wide[size - 1] == L'\n')) --size;
    char utf8[2048]{};
    if (size) WideCharToMultiByte(CP_UTF8, 0, wide, static_cast<int>(size), utf8, sizeof(utf8) - 1, nullptr, nullptr);
    std::fprintf(stderr, "launch-game: %s (Windows error %lu)%s%s\n", operation, code, size ? ": " : "", utf8);
    return 1;
}

// The GUI is our direct parent. Watch a kernel handle, not a repeatedly looked-up PID.
// Refuse to launch if the recorded parent disappeared and its PID has been recycled.
int watchParent(Handle& parent) {
    Handle snapshot(CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0));
    if (snapshot.value == INVALID_HANDLE_VALUE) return winError("Cannot identify launcher", GetLastError());
    PROCESSENTRY32W entry{};
    entry.dwSize = sizeof(entry);
    const DWORD self = GetCurrentProcessId();
    if (!Process32FirstW(snapshot.value, &entry)) return winError("Cannot read process list", GetLastError());
    while (entry.th32ProcessID != self) {
        if (!Process32NextW(snapshot.value, &entry)) return failure("Cannot find helper's parent process.");
    }
    parent.value = OpenProcess(SYNCHRONIZE | PROCESS_QUERY_LIMITED_INFORMATION, FALSE, entry.th32ParentProcessID);
    if (!parent.value) return winError("Cannot monitor launcher", GetLastError());
    FILETIME parentBirth, selfBirth, exit, kernel, user;
    if (!GetProcessTimes(parent.value, &parentBirth, &exit, &kernel, &user) ||
        !GetProcessTimes(GetCurrentProcess(), &selfBirth, &exit, &kernel, &user))
        return winError("Cannot check launcher identity", GetLastError());
    if (CompareFileTime(&parentBirth, &selfBirth) > 0 || WaitForSingleObject(parent.value, 0) != WAIT_TIMEOUT)
        return failure("Launcher is no longer running.");
    return 0;
}

// Inverse of the Windows CRT/Rust argv parser. Only backslashes before a quote
// (including our closing quote) need doubling; quotes in the argument are escaped.
void appendArg(std::wstring& line, std::wstring_view arg) {
    if (!line.empty()) line += L' ';
    if (!arg.empty() && arg.find_first_of(L" \t\"") == arg.npos) {
        line.append(arg);
        return;
    }
    line += L'"';
    size_t slashes = 0;
    for (wchar_t c : arg) {
        if (c == L'\\') { ++slashes; continue; }
        if (c == L'"') line.append(slashes + 1, L'\\');
        line.append(slashes, L'\\');
        line += c;
        slashes = 0;
    }
    line.append(slashes * 2, L'\\');
    line += L'"';
}

struct WindowSearch { DWORD pid; HWND found; };

BOOL CALLBACK visit(HWND hwnd, LPARAM data) {
    auto& search = *reinterpret_cast<WindowSearch*>(data);
    DWORD pid = 0;
    GetWindowThreadProcessId(hwnd, &pid);
    if (pid != search.pid || !IsWindowVisible(hwnd) || !IsWindowEnabled(hwnd) || GetWindow(hwnd, GW_OWNER) ||
        (GetWindowLongPtrW(hwnd, GWL_EXSTYLE) & WS_EX_TOOLWINDOW)) return TRUE;
    wchar_t name[256], caption[1024];
    if (!GetClassNameW(hwnd, name, 256) || !GetWindowTextW(hwnd, caption, 1024)) return TRUE;
    const std::wstring_view cls(name), title(caption);
    if (cls == L"#32770" || cls == L"ConsoleWindowClass" || cls == L"CASCADIA_HOSTING_WINDOW_CLASS") return TRUE;

    // victory-gpu/src/host.rs: make_window uses class VIctory. presenter can
    // instead reuse a guest HWND of ANY class; Meter::frame brands its caption.
    // Do not guess readiness from an arbitrary app/splash/error window or send
    // messages to the guest thread (it need not be pumping during startup).
    const bool host = cls == L"VIctory" && (title == L"Victory-AISpeed" || title == L"VIctory");
    const bool meter = (title.rfind(L"Victory-AISpeed | ", 0) == 0 || title.find(L" | VIctory ") != title.npos) &&
                       title.find(L" fps") != title.npos && title.find(L" ms/frame") != title.npos &&
                       title.find(L" draws/frame") != title.npos;
    if (!host && !meter) return TRUE;
    search.found = hwnd;
    return FALSE;
}

int finished(DWORD wait, HANDLE child, bool play) {
    if (wait == WAIT_OBJECT_0) return failure("Launcher closed; stopped monitoring without terminating victory.exe.");
    if (wait != WAIT_OBJECT_0 + 1) return winError("Process wait failed", GetLastError());
    DWORD code;
    if (!GetExitCodeProcess(child, &code)) return winError("Cannot read victory.exe exit status", GetLastError());
    if (play || code != 0) {
        std::fprintf(stderr, "launch-game: victory.exe %s (exit %lu / 0x%08lX). %s\n",
                     play ? "exited before game startup was confirmed" : "get-dlss failed", code, code,
                     play ? "Check its console and %LOCALAPPDATA%\\victory\\logs." : "Check the translator's console.");
    }
    return play && code == 0 ? 1 : static_cast<int>(code);
}

int monitor(HANDLE parent, HANDLE child, DWORD pid, bool play) {
    HANDLE handles[] = { parent, child };
    if (!play) return finished(WaitForMultipleObjects(2, handles, FALSE, INFINITE), child, false);
    const auto start = GetTickCount64();
    HWND candidate = nullptr;
    ULONGLONG since = 0;
    DWORD delay = 0;
    for (;;) {
        DWORD wait = WaitForMultipleObjects(2, handles, FALSE, delay);
        if (wait != WAIT_TIMEOUT) return finished(wait, child, true);
        WindowSearch search{ pid, nullptr };
        if (!EnumWindows(visit, reinterpret_cast<LPARAM>(&search)) && !search.found)
            return winError("Cannot enumerate game windows", GetLastError());
        const auto now = GetTickCount64();
        if (now - start >= startupMs)
            return failure("No confirmed game window within 180 seconds. victory.exe was not terminated; check its console before retrying.");
        if (candidate != search.found) { candidate = search.found; since = now; }
        if (candidate && now - since >= stableMs) {
            wait = WaitForMultipleObjects(2, handles, FALSE, 0); // recheck after observing the window
            return wait == WAIT_TIMEOUT ? 0 : finished(wait, child, true);
        }
        delay = pollMs;
    }
}

int run(int argc, wchar_t* argv[]) {
    if (argc < 3) return failure("Usage: launch-game <absolute victory.exe> play [args...] | get-dlss");
    const bool play = std::wstring_view(argv[2]) == L"play";
    if (!play && (std::wstring_view(argv[2]) != L"get-dlss" || argc != 3))
        return failure("Allowed commands: play [args...] or get-dlss (no arguments).");
    std::filesystem::path exe(argv[1]);
    exe.make_preferred();
    if (!exe.is_absolute() || _wcsicmp(exe.filename().c_str(), L"victory.exe") != 0)
        return failure("Expected an absolute path to victory.exe.");
    const DWORD attrs = GetFileAttributesW(exe.c_str());
    if (attrs == INVALID_FILE_ATTRIBUTES) return winError("Cannot access selected victory.exe", GetLastError());
    if (attrs & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_DEVICE)) return failure("Selected victory.exe is not a file.");
    const auto cwd = exe.parent_path();
    std::wstring line;
    appendArg(line, exe.native());
    for (int i = 2; i < argc; ++i) appendArg(line, argv[i]);
    if (line.size() >= 32767) return failure("Arguments exceed the Windows command-line length limit.");

    Handle parent;
    if (int err = watchParent(parent)) return err;
    DWORD flags = CREATE_NEW_CONSOLE;
    BOOL inJob = FALSE;
    if (!IsProcessInJob(GetCurrentProcess(), nullptr, &inJob)) return winError("Cannot check launcher job", GetLastError());
    if (inJob) flags |= CREATE_BREAKAWAY_FROM_JOB; // never retry in a potentially kill-on-close job
    STARTUPINFOW startup{};
    startup.cb = sizeof(startup); // no STARTF_USESTDHANDLES: translator gets its own console I/O
    PROCESS_INFORMATION pi{};
    if (!CreateProcessW(exe.c_str(), line.data(), nullptr, nullptr, FALSE, flags, nullptr, cwd.c_str(), &startup, &pi))
        return winError(inJob ? "Cannot start independent victory.exe (launcher job may forbid breakaway)" : "Cannot start victory.exe", GetLastError());
    Handle child(pi.hProcess);
    CloseHandle(pi.hThread);
    if (std::printf("PID=%lu\n", pi.dwProcessId) < 0 || std::fflush(stdout) != 0)
        return failure("Cannot report the PID; victory.exe was started and was not terminated.");
    return monitor(parent.value, child.value, pi.dwProcessId, play);
}
} // namespace

int wmain(int argc, wchar_t* argv[]) {
    try { return run(argc, argv); }
    catch (const std::exception&) { return failure("Cannot prepare launch (invalid path or insufficient memory)."); }
}
