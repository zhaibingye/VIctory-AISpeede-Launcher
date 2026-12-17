// Build in an x64 MSVC tools prompt: cl /std:c++17 /EHsc /W4 /MT /utf-8 launch-game.cpp
// Kotlin ProcessBuilder starts this helper directly and reads its stdout/stderr.
// READY means a stable window of the selected image. Stay alive as the save lock owner.
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#include "win-handle.h"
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

using victory::Handle;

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

struct WindowSearch { DWORD pid; HWND found; bool vodka; };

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

    if (search.vodka) {
        // The official frontend owns the window. WebView helpers, dialogs and
        // the game itself must never complete this handoff.
        if (title != L"VODKA") return TRUE;
    } else {
        const bool host = cls == L"larp" && title == L"larp";
        const bool meter = title.find(L" | LarpCity ") != title.npos &&
                           title.find(L" fps") != title.npos && title.find(L" ms/frame") != title.npos &&
                           title.find(L" draws/frame") != title.npos;
        if (!host && !meter) return TRUE;
    }
    search.found = hwnd;
    return FALSE;
}

// The job includes script children and self-restarts, without KILL_ON_JOB_CLOSE.
// Never mistake PowerShell, a neighbouring game or an existing window for this run.
int monitor(HANDLE job, const std::filesystem::path& exe, bool vodka) {
    const auto start = GetTickCount64();
    HWND candidate = nullptr;
    ULONGLONG since = 0;
    bool reported = false;
    DWORD owner = 0;
    for (;;) {
        alignas(JOBOBJECT_BASIC_PROCESS_ID_LIST) BYTE bytes[16384]{};
        auto list = reinterpret_cast<JOBOBJECT_BASIC_PROCESS_ID_LIST*>(bytes);
        if (!QueryInformationJobObject(job, JobObjectBasicProcessIdList, list, sizeof(bytes), nullptr)) {
            JOBOBJECT_BASIC_ACCOUNTING_INFORMATION info{};
            if (QueryInformationJobObject(job, JobObjectBasicAccountingInformation, &info, sizeof(info), nullptr)
                && !info.ActiveProcesses) break;
            Sleep(pollMs);
            continue;
        }
        if (!list->NumberOfProcessIdsInList) break;
        if (!reported) {
            HWND found = nullptr;
            DWORD matched = 0;
            for (DWORD i = 0; i < list->NumberOfProcessIdsInList && !found; ++i) {
                const auto pid = static_cast<DWORD>(list->ProcessIdList[i]);
                Handle child(OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION | SYNCHRONIZE, FALSE, pid));
                BOOL member = FALSE;
                wchar_t path[32768];
                DWORD n = 32768;
                if (!child.value || !IsProcessInJob(child.value, job, &member) || !member ||
                    !QueryFullProcessImageNameW(child.value, 0, path, &n) || _wcsicmp(path, exe.c_str())) continue;
                WindowSearch search{ pid, nullptr, vodka };
                EnumWindows(visit, reinterpret_cast<LPARAM>(&search));
                if (search.found && WaitForSingleObject(child.value, 0) == WAIT_TIMEOUT) {
                    found = search.found;
                    matched = pid;
                }
            }
            const auto now = GetTickCount64();
            if (candidate != found || owner != matched) {
                candidate = found; owner = matched; since = now;
            }
            if (candidate && now - since >= stableMs) {
                std::printf("PID=%lu\nREADY\n", owner);
                std::fflush(stdout);
                reported = true;
            } else if (now - start >= startupMs) {
                std::printf("TIMEOUT\n");
                std::fflush(stdout);
                reported = true;
            }
        }
        Sleep(reported ? 500 : pollMs);
    }
    return reported ? 0 : failure("Official entry exited before its window was ready.");
}

// Launch the same packaged runtime without its UI. The guard waits with the
// original exclusive lease, including when the foreground launcher has exited.
bool backupAfterExit(const std::filesystem::path& home, const wchar_t* profile, const wchar_t* origin) {
    const auto worker = home / L"VIctoryLauncher.exe";
    std::wstring command;
    appendArg(command, worker.native());
    appendArg(command, L"--backup-after-exit");
    appendArg(command, std::to_wstring(GetCurrentProcessId()));
    appendArg(command, profile);
    appendArg(command, origin);
    STARTUPINFOW startup{};
    startup.cb = sizeof(startup);
    PROCESS_INFORMATION pi{};
    if (!CreateProcessW(worker.c_str(), command.data(), nullptr, nullptr, FALSE, CREATE_NO_WINDOW,
                        nullptr, home.c_str(), &startup, &pi)) return false;
    Handle process(pi.hProcess), thread(pi.hThread);
    DWORD code = 1;
    return WaitForSingleObject(process.value, INFINITE) == WAIT_OBJECT_0 &&
           GetExitCodeProcess(process.value, &code) && code == 0;
}

int run(int argc, wchar_t* argv[]) {
    if (argc != 6) return failure("Expected executable, entry, lock, profile and engine label.");
    std::filesystem::path exe(argv[1]), lock(argv[3]);
    exe.make_preferred();
    const std::wstring_view entry(argv[2]);
    const bool vodka = entry == L"vodka";
    if (!exe.is_absolute() || !lock.is_absolute() || lock.filename() != L"game.lock" ||
        _wcsicmp(exe.filename().c_str(), vodka ? L"vodka-launcher.exe" : L"larp.exe") ||
        (!vodka && (entry != L"series-s.cmd" && entry != L"series-x.cmd")))
        return failure("Unrecognized official entry.");
    wchar_t self[32768];
    const DWORD selfLength = GetModuleFileNameW(nullptr, self, 32768);
    if (!selfLength || selfLength >= 32768) return failure("Cannot locate launcher.");
    const auto home = std::filesystem::path(self).parent_path().parent_path();
    if (_wcsicmp((home / L"LauncherData" / L"game.lock").c_str(), lock.c_str()))
        return failure("Lock does not belong to this launcher.");
    const auto cwd = vodka ? exe.parent_path() : exe.parent_path().parent_path();
    if (vodka && !std::filesystem::is_regular_file(cwd / L"vodka.exe"))
        return failure("Missing VODKA runtime.");
    auto program = exe;
    if (!vodka) {
        if (_wcsicmp(exe.parent_path().filename().c_str(), L"bin") ||
            !std::filesystem::is_regular_file(cwd / entry)) return failure("Incomplete Windows FULL package.");
        wchar_t system[MAX_PATH];
        const auto length = GetSystemDirectoryW(system, MAX_PATH);
        if (!length || length >= MAX_PATH) return failure("System directory unavailable.");
        program = std::filesystem::path(system) / L"cmd.exe";
    }
    std::wstring line;
    appendArg(line, program.native());
    if (!vodka) {
        line += L" /d /c ";
        line.append(entry);
    }
    Handle lease(CreateFileW(lock.c_str(), GENERIC_WRITE, 0, nullptr, OPEN_EXISTING,
                             FILE_FLAG_OPEN_REPARSE_POINT, nullptr));
    if (lease.value == INVALID_HANDLE_VALUE) return winError("Game data busy", GetLastError());
    Handle job(CreateJobObjectW(nullptr, nullptr));
    if (!job.value) return winError("Cannot create game job", GetLastError());
    DWORD flags = CREATE_SUSPENDED | (vodka ? 0 : CREATE_NEW_CONSOLE);
    BOOL inJob = FALSE;
    if (!IsProcessInJob(GetCurrentProcess(), nullptr, &inJob)) return winError("Cannot check launcher job", GetLastError());
    if (inJob) flags |= CREATE_BREAKAWAY_FROM_JOB;
    STARTUPINFOW startup{};
    startup.cb = sizeof(startup);
    PROCESS_INFORMATION pi{};
    if (!CreateProcessW(program.c_str(), line.data(), nullptr, nullptr, FALSE, flags, nullptr, cwd.c_str(), &startup, &pi))
        return winError("Cannot start official entry", GetLastError());
    Handle child(pi.hProcess), thread(pi.hThread);
    if (!AssignProcessToJobObject(job.value, child.value) || ResumeThread(thread.value) == DWORD(-1)) {
        auto code = GetLastError();
        TerminateProcess(child.value, 1); // suspended, before any translator code ran
        return winError("Cannot supervise game", code);
    }
    const int status = monitor(job.value, exe, vodka);
    if (!backupAfterExit(home, argv[4], argv[5])) {
        const auto log = lock.parent_path() / L"exit-backup-error.txt";
        Handle file(CreateFileW(log.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_NEW,
                                FILE_ATTRIBUTE_NORMAL, nullptr));
        if (file.value != INVALID_HANDLE_VALUE) {
            constexpr char text[] = "退出备份进程未能完成，请检查运行环境、磁盘空间和存档。";
            DWORD written = 0;
            WriteFile(file.value, text, sizeof(text) - 1, &written, nullptr);
        }
        return failure("Exit backup failed.");
    }
    return status;
}
} // namespace

int wmain(int argc, wchar_t* argv[]) {
    try { return run(argc, argv); }
    catch (const std::exception&) { return failure("Cannot prepare launch (invalid path or insufficient memory)."); }
}
