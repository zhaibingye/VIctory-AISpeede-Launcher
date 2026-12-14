// SPDX-License-Identifier: GPL-3.0-only
#pragma once
#include <windows.h>
#include <utility>

namespace victory {
// For CloseHandle resources only. JNI can explicitly assume ownership via release().
struct Handle {
    HANDLE value;
    explicit Handle(HANDLE handle = nullptr) noexcept : value(handle) {}
    Handle(const Handle&) = delete;
    Handle& operator=(const Handle&) = delete;
    ~Handle() { if (value && value != INVALID_HANDLE_VALUE) CloseHandle(value); }
    HANDLE release() noexcept { return std::exchange(value, nullptr); }
};
}
