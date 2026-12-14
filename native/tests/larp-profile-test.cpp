// SPDX-License-Identifier: GPL-3.0-only
// Exercise the production DRS state machine against an in-memory function table.
// No driver calls, real application launches, or administrator prompts.
#define wmain unusedProductionEntry
#include "../larp-profile.cpp"
#undef wmain
#include <cassert>

namespace {
int localId, globalId, baseId, sessionId;
constexpr U32 low = 1u << 30, high = 2u << 30;
constexpr wchar_t exe[] = L"D:\\中文 目录\\bin\\larp.exe";
struct Fixture {
    Handle associated = nullptr;
    std::vector<wstring> names;
    U32 bytes = 0;
    int creates = 0, sets = 0, saves = 0;
    int failEnum = 0, failSave = 0;
} db;

int find(Handle, const wchar_t*, Handle* result, App* app) {
    if (!db.associated) return noExe;
    *result = db.associated;
    wcscpy_s(app->name, L"larp.exe");
    return 0;
}
int info(Handle, Handle h, Profile* p) {
    assert(h == &localId);
    wcscpy_s(p->name, L"Test");
    p->applications = static_cast<U32>(db.names.size());
    return 0;
}
int enumerate(Handle, Handle h, U32 index, U32* count, App* app) {
    assert(h == &localId && *count == 1);
    wcscpy_s(app->name, db.names.at(index).c_str());
    return db.failEnum;
}
int read(Handle, Handle h, U32 id, Setting* setting) {
    assert(id == 0x001abc0f && h == (db.associated ? db.associated : &globalId));
    if (!db.bytes) return noSetting;
    setting->id = id;
    setting->value = db.bytes;
    return 0;
}
int create(Handle, Profile* p, Handle* result) {
    assert(!db.associated && p->name[0] && !p->predefined);
    ++db.creates;
    *result = &localId;
    return 0;
}
int attach(Handle, Handle h, App* app) {
    assert(h == &localId && wstring(app->name) == L"larp.exe");
    db.associated = h;
    db.names.push_back(app->name);
    return 0;
}
int set(Handle, Handle h, Setting* setting) {
    assert(h == &localId && h == db.associated);
    assert(setting->id == 0x001abc0f && setting->type == 0);
    assert(setting->value == low || setting->value == high);
    ++db.sets;
    db.bytes = setting->value;
    return 0;
}
void* __cdecl fake(U32 id) {
    switch (id) {
    case 0x0150E828: return +[]() { return 0; };
    case 0x0694D52E: return +[](Handle* s) { *s = &sessionId; return 0; };
    case 0xDAD9CFF8:
    case 0x375DBD6B: return +[](Handle) { return 0; };
    case 0xDA8466A0: return +[](Handle, Handle* h) { *h = &baseId; return 0; };
    case 0x617BFF9F: return +[](Handle, Handle* h) { *h = &globalId; return 0; };
    case 0xEEE566B2: return find;
    case 0x61CD6FD6: return info;
    case 0x7FA2173A: return enumerate;
    case 0x73BF8338: return read;
    case 0xCC176068: return create;
    case 0x4347A9DE: return attach;
    case 0x577DD202: return set;
    case 0xFCBC7E14: return +[](Handle) { ++db.saves; return db.failSave; };
    default: assert(false); return nullptr;
    }
}
Snapshot inspect() { return Drs(fake).inspect(exe); }
void reject(int reason) {
    try {
        inspect();
        assert(false);
    } catch (int error) { assert(error == reason); }
}
}

int main() {
    assert(!inspect().hasValue);
    db.bytes = high; // inherited; equal value must not create a profile
    assert(Drs(fake).commit(exe, high, inspect().stamp(exe)) == 0);
    assert(!db.creates && !db.sets && !db.saves);
    assert(Drs(fake).commit(exe, low, inspect().stamp(exe)) == 0);
    assert(db.creates == 1 && db.sets == 1 && db.saves == 1 && inspect().bytes == low);
    db.names.push_back(L"E:\\v2\\bin\\LARP.EXE");
    const auto before = inspect();
    assert(before.others.empty());
    db.names.push_back(L"其他程序.exe");
    assert(Drs(fake).commit(exe, high, before.stamp(exe)) == changed);
    assert(db.saves == 1 && db.sets == 1);
    const auto shared = inspect();
    assert(shared.others.size() == 1 && shared.others.front() == L"其他程序.exe");
    db.bytes = 123;
    assert(Drs(fake).commit(exe, high, shared.stamp(exe)) == changed);
    assert(Drs(fake).commit(exe, high, inspect().stamp(exe)) == 0);
    assert(db.saves == 2 && db.sets == 2 && db.creates == 1 && inspect().bytes == high);
    db.failSave = -137;
    try {
        Drs(fake).commit(exe, low, inspect().stamp(exe));
        assert(false);
    } catch (int status) { assert(status == -137); }
    db.failEnum = -7;
    reject(-7);
    db.associated = &globalId;
    reject(unsafeProfile);
    db.associated = &baseId;
    reject(unsafeProfile);
    std::puts("PASS: isolated NVIDIA profile tests.");
}
