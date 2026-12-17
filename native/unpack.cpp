// SPDX-License-Identifier: GPL-3.0-only
// The UI owns selection and consent. This process owns all archive handles from
// inspection through deletion. No password, or instruction to start, on disk.
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#include <winioctl.h>
#include <oleauto.h>
#include <bcrypt.h>
#include <filesystem>
#include <vector>
#include <string>
#include <algorithm>
#include <set>
#include <map>
#include <memory>
#include <functional>
#include <sstream>
#include <fstream>
#include <iostream>
#include <mutex>
#include <atomic>
#include <io.h>
#include <fcntl.h>
#include "win-handle.h"
#include "CPP/Common/MyWindows.h"
#include "CPP/Common/MyInitGuid.h"
#include "CPP/7zip/Archive/IArchive.h"
#include "CPP/7zip/IPassword.h"
#pragma comment(lib, "ole32.lib")
#pragma comment(lib, "oleaut32.lib")
#pragma comment(lib, "bcrypt.lib")
#pragma comment(lib, "user32.lib")

namespace {
using namespace std;
using victory::Handle;
namespace fs = std::filesystem;
using Path = fs::path;
using U = UInt64;
constexpr U MiB = 1048576, unit = MiB / 4, lag = 16 * MiB, stride = 8 * MiB;
constexpr U limit = 16ULL << 40;
struct Problem { wstring text; };
void check(bool ok, const wstring& message) { if (!ok) throw Problem{message}; }
wstring utf(const string& s) { return fs::u8path(s).wstring(); }
string bytes(const wstring& s) { return Path(s).u8string(); }
wstring line() {
    string s;
    check(bool(getline(cin, s)) && s.size() < 65536 && s.find('\0') == string::npos, L"任务已取消。");
    if (!s.empty() && s.back() == '\r') s.pop_back();
    return utf(s);
}
U number(U high) { U n = stoull(line()); check(n <= high, L"任务参数错误。"); return n; }
bool valid(HANDLE h) { return h != nullptr && h != INVALID_HANDLE_VALUE; }
void writeAll(HANDLE h, const void* data, DWORD n) {
    DWORD done;
    check(WriteFile(h, data, n, &done, nullptr) && done == n, L"无法写入。请检查剩余空间和目录权限。");
}
void flush(HANDLE h) { check(FlushFileBuffers(h) != 0, L"磁盘写入未完成，已停止释放空间。"); }
void save(const wchar_t* name, const string& data, bool durable = true) {
    const wstring tmp = wstring(name) + L".new";
    DeleteFileW(tmp.c_str());
    {
        Handle h(CreateFileW(tmp.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_NEW, FILE_ATTRIBUTE_NORMAL, nullptr));
        check(valid(h.value), L"无法创建解压任务记录。");
        writeAll(h.value, data.data(), DWORD(data.size()));
        if (durable) flush(h.value);
    }
    for (int i=0; i<15; ++i) {
        if (MoveFileExW(tmp.c_str(), name, MOVEFILE_REPLACE_EXISTING | (durable ? MOVEFILE_WRITE_THROUGH : 0))) return;
        Sleep(15);
    }
    throw Problem{L"无法更新解压任务记录。"};
}
struct Digest {
    BCRYPT_HASH_HANDLE state{};
    Digest() {
        check(BCryptCreateHash(BCRYPT_SHA256_ALG_HANDLE, &state, nullptr, 0, nullptr, 0, 0) == 0, L"无法创建校验记录。");
    }
    ~Digest() { if (state) BCryptDestroyHash(state); }
    void update(const void* p, ULONG n) {
        check(BCryptHashData(state, (PUCHAR)p, n, 0) == 0, L"无法校验文件。");
    }
    void add(const wstring& s) { update(s.c_str(), ULONG((s.size()+1)*sizeof(wchar_t))); }
    string finish() {
        UCHAR raw[32]; string s;
        check(BCryptFinishHash(state, raw, 32, 0) == 0, L"无法完成校验。");
        for (auto b : raw) { s += "0123456789abcdef"[b>>4]; s += "0123456789abcdef"[b&15]; }
        return s;
    }
};
wstring identity(HANDLE file, bool dir = false) {
    BY_HANDLE_FILE_INFORMATION info{};
    check(GetFileInformationByHandle(file, &info) &&
        !(info.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) &&
        (dir ? bool(info.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) :
         !(info.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) && info.nNumberOfLinks == 1),
        L"请使用独立的本地文件，不支持符号链接、联接和硬链接。");
    return to_wstring(info.dwVolumeSerialNumber)+L":"+to_wstring(info.nFileIndexHigh)+L":"+to_wstring(info.nFileIndexLow);
}
void plain(const Path& dir) {
    for (auto p=dir; !p.empty() && p!=p.root_path(); p=p.parent_path()) {
        DWORD a=GetFileAttributesW(p.c_str());
        check(a!=INVALID_FILE_ATTRIBUTES && (a & FILE_ATTRIBUTE_DIRECTORY) && !(a & FILE_ATTRIBUTE_REPARSE_POINT),
              L"目录不存在或经过了目录联接。请选择普通目录。\n"+p.wstring());
    }
}
void local(const Path& p) {
    wchar_t fsName[32]{};
    const auto root=p.root_path();
    check(p.is_absolute() && p==p.lexically_normal() && root.wstring().size()==3 && GetDriveTypeW(root.c_str())==DRIVE_FIXED &&
        GetVolumeInformationW(root.c_str(), nullptr, 0, nullptr, nullptr, nullptr, fsName, 32) &&
        !_wcsicmp(fsName,L"NTFS"), L"请使用本机的 NTFS 磁盘。");
    plain(p.parent_path());
}
void safePart(const wstring& s) {
    check(!s.empty() && s.size()<=255 && s.back()!=L'.' && s.back()!=L' ' &&
        s.find_first_of(L"/\\:*?\"<>|")==wstring::npos &&
        none_of(s.begin(),s.end(),[](wchar_t c){return c<32;}), L"压缩包包含非法路径。");
    auto base=s.substr(0,s.find(L'.'));
    while (!base.empty() && base.back()==L' ') base.pop_back();
    CharUpperBuffW(base.data(), DWORD(base.size()));
    check(base!=L"CON" && base!=L"AUX" && base!=L"NUL" && base!=L"PRN" && base!=L"CONIN$" && base!=L"CONOUT$" &&
        !(base.size()==4 && (base.substr(0,3)==L"COM" || base.substr(0,3)==L"LPT") &&
          wcschr(L"0123456789¹²³",base[3])), L"压缩包使用了 Windows 保留名称。");
}
struct Block {
    int last=-1;
    U output=0, reads=0, seen=0;
    bool header=false, freed=false;
};
struct Volume {
    Path path;
    Handle file;
    U size=0, initial=0;
    bool used=false, sparse=false;
    vector<Block> blocks;
    U allocated() const {
        FILE_STANDARD_INFO info{};
        check(GetFileInformationByHandleEx(file.value,FileStandardInfo,&info,sizeof(info))!=0,L"无法读取压缩包占用空间。");
        return U(info.AllocationSize.QuadPart);
    }
    Volume(Path p, bool resume) : path(p), file(CreateFileW(p.c_str(),GENERIC_READ|GENERIC_WRITE|DELETE,FILE_SHARE_READ,
                    nullptr,OPEN_EXISTING,FILE_FLAG_OPEN_REPARSE_POINT,nullptr)) {
        check(valid(file.value),L"压缩包被占用、只读或不存在。请关闭下载软件和其他解压程序。\n"+p.wstring());
        identity(file.value);
        BY_HANDLE_FILE_INFORMATION info{};
        check(GetFileInformationByHandle(file.value,&info) && !(info.dwFileAttributes &
            (FILE_ATTRIBUTE_COMPRESSED|FILE_ATTRIBUTE_ENCRYPTED|FILE_ATTRIBUTE_OFFLINE|FILE_ATTRIBUTE_READONLY)),
            L"不支持透明压缩、系统加密、脱机或只读文件。");
        size=(U(info.nFileSizeHigh)<<32)+info.nFileSizeLow;
        initial=allocated();
        sparse=(info.dwFileAttributes & FILE_ATTRIBUTE_SPARSE_FILE)!=0;
        check(size && size<=limit && (resume || initial>=size),L"压缩包为空、过大或尚未完整下载。");
        blocks.resize(size_t(size/unit));
    }
    void release(U begin, U end) {
        DWORD returned;
        if (!sparse) {
            check(DeviceIoControl(file.value,FSCTL_SET_SPARSE,nullptr,0,nullptr,0,&returned,nullptr)!=0,
                L"磁盘不支持释放文件区间，请确认磁盘为 NTFS。");
            sparse=true;
        }
        FILE_ZERO_DATA_INFORMATION z{};
        z.FileOffset.QuadPart=begin;
        z.BeyondFinalZero.QuadPart=end;
        check(DeviceIoControl(file.value,FSCTL_SET_ZERO_DATA,&z,sizeof(z),nullptr,0,&returned,nullptr)!=0,
            L"磁盘未能释放空间，已停止解压。");
    }
};
struct Entry {
    Path name;
    U size;
    bool dir;
};
struct Group {
    vector<UInt32> ids;
    U end=0;
};
struct Range {
    Volume* volume;
    U begin, end, at;
    int group;
};
struct Task {
    vector<unique_ptr<Volume>> parts;
    vector<Entry> entries;
    vector<Group> groups;
    vector<Range> plan;
    size_t next=0;
    mutable mutex io;
    atomic<U> done{0};
    U packed=0, total=0, stable=0, extreme=0, released=0, margin=0, tick=0, lastFlush=0;
    int group=-1, start=0;
    int format=0;
    bool joined=false, retry=false, testing=true, fast=false, risky=false, stopping=false;
    Path output;
    wstring password, name, error, game;
    string key, chain="-";
    vector<wstring> passwords;
    U available() const {
        ULARGE_INTEGER n{};
        check(GetDiskFreeSpaceExW(output.parent_path().c_str(),&n,nullptr,nullptr)!=0,L"无法读取磁盘可用空间。");
        return n.QuadPart;
    }
    void status(string phase, wstring text=L"") {
        for (auto& c : text) if (c<32) c=L' ';
        ostringstream s;
        s << phase << '\t' << packed << '\t' << total << '\t' << stable << '\t' << extreme << '\t'
          << done.load() << '\t' << released << '\t' << (output.empty() ? 0 : available())
          << '\t' << GetCurrentProcessId() << '\t' << bytes(text);
        save(L"status",s.str(),false);
    }
    void pulse(bool force=false) {
        if (!force && GetTickCount64()-tick<300) return;
        while (GetFileAttributesW(L"pause")!=INVALID_FILE_ATTRIBUTES && GetFileAttributesW(L"stop")==INVALID_FILE_ATTRIBUTES) {
            status("paused",name); Sleep(400);
        }
        if (GetFileAttributesW(L"stop")!=INVALID_FILE_ATTRIBUTES) {
            if (testing) throw Problem{L"已取消分析，原压缩包未更改。"};
            stopping=true;
        }
        tick=GetTickCount64();
        status(testing ? "testing" : (stopping ? "stopping" : "running"), name);
    }
    void checkpoint(int count, bool unsafe) {
        save(L"checkpoint",key+" "+to_string(count)+" "+chain+" "+to_string(unsafe));
    }
    void trace(Volume& part,U pos, U length) {
        const U end=pos+length;
        for (U i=pos/unit; i<part.blocks.size() && i*unit<end; ++i) {
            auto& b=part.blocks[size_t(i)];
            U n=min(end,(i+1)*unit)-max(pos,i*unit);
            check(!b.freed,L"压缩包需重新读取已释放区域，无法继续。");
            if (group<0) b.header=true;
            else if (testing) { b.last=group; b.output=done.load(); b.reads+=n; }
            else b.seen+=n;
        }
    }
    void schedule();
    void collect(bool boundary);
};

// The verification pass observes reads, including seeks and re-reads. Keep all
// units needed by Open(), even if they also contain compressed bytes.
void Task::schedule() {
    for (auto& p : parts) for (size_t i=0; i<p->blocks.size(); ++i) {
        auto& b=p->blocks[i];
        if (b.header || b.last<start || b.reads<unit) continue;
        U at=min(groups[b.last].end, ((b.output+lag+stride-1)/stride)*stride);
        plan.push_back({p.get(),i*unit,(i+1)*unit,at,b.last});
    }
    sort(plan.begin(),plan.end(),[](const Range& a,const Range& b){
        if (a.group!=b.group) return a.group<b.group;
        if (a.at!=b.at) return a.at<b.at;
        if (a.volume!=b.volume) return less<Volume*>()(a.volume,b.volume);
        return a.begin<b.begin;
    });
    U base=start ? groups[start-1].end : 0, unlocked=0;
    stable=extreme=0;
    for (auto& r : plan) {
        stable=max(stable,groups[r.group].end-base-min(unlocked,groups[r.group].end-base));
        extreme=max(extreme,r.at-base-min(unlocked,r.at-base));
        unlocked+=r.end-r.begin;
    }
    U final=total-base-min(total-base,unlocked);
    stable=max(stable,final)+margin;
    extreme=min(stable,max(extreme,final)+margin+stride);
    done=base;
}
void Task::collect(bool boundary) {
    if (next==plan.size() || (!boundary && (!fast || done<lastFlush+stride))) return;
    lock_guard<mutex> lock(io);
    size_t first=next;
    while (next<plan.size()) {
        auto& r=plan[next];
        if (r.group>group || (!boundary && r.at>done)) break;
        auto& b=r.volume->blocks[r.begin/unit];
        if (b.seen<b.reads && !boundary) break;
        ++next;
    }
    if (first==next) return;
    if (!boundary && !risky) { checkpoint(group,true); risky=true; }
    for (size_t i=first; i<next;) {
        auto r=plan[i++];
        while (i<next && plan[i].volume==r.volume && plan[i].begin==r.end) r.end=plan[i++].end;
        r.volume->release(r.begin,r.end);
        for (U j=r.begin/unit; j<r.end/unit; ++j) r.volume->blocks[j].freed=true;
    }
    released=0;
    for (auto& v : parts) if (v->sparse) released+=v->initial-min(v->initial,v->allocated());
    lastFlush=done.load();
}

// All callbacks are owned by the synchronous archive session and outlive Close().
#define SCOPED_COM \
    ULONG STDMETHODCALLTYPE AddRef() noexcept override { return 2; } \
    ULONG STDMETHODCALLTYPE Release() noexcept override { return 1; }
struct Input final : IInStream {
    Task& t;
    size_t part;
    U pos=0, length;
    explicit Input(Task& task,size_t i) : t(task),part(i),length(task.joined ? task.packed : task.parts[i]->size) {}
    SCOPED_COM
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID id,void** out) noexcept override {
        *out=nullptr;
        if (id!=IID_IUnknown && id!=IID_IInStream && id!=IID_ISequentialInStream) return E_NOINTERFACE;
        *out=static_cast<IInStream*>(this); return S_OK;
    }
    HRESULT STDMETHODCALLTYPE Seek(Int64 off,UInt32 origin,UInt64* where) noexcept override {
        U base=origin==0 ? 0 : (origin==1 ? pos : length);
        if (origin>2 || (off<0 && U(-(off+1))+1>base) || base+off>(1ULL<<62)) return STG_E_INVALIDFUNCTION;
        pos=base+off; if (where) *where=pos;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE Read(void* data,UInt32 size,UInt32* got) noexcept override {
        if (got) *got=0;
        if (pos>=length || !size) return S_OK;
        lock_guard<mutex> lock(t.io);
        try {
            U at=pos; size_t index=part;
            while (index<t.parts.size() && at>=t.parts[index]->size) at-=t.parts[index++]->size;
            if (index>=t.parts.size()) return E_FAIL;
            auto& p=*t.parts[index];
            p.used=true;
            DWORD n=DWORD(min<U>(size,p.size-at)), actual=0;
            LARGE_INTEGER offset{}; offset.QuadPart=at;
            if (!SetFilePointerEx(p.file.value,offset,nullptr,FILE_BEGIN) ||
                !ReadFile(p.file.value,data,n,&actual,nullptr) || actual!=n) return E_FAIL;
            t.trace(p,at,n); pos+=n;
            if (got) *got=n;
            return S_OK;
        } catch (...) { return E_FAIL; }
    }
};
struct Reader final : IArchiveOpenCallback, IArchiveOpenVolumeCallback, ICryptoGetTextPassword {
    Task& t;
    vector<unique_ptr<Input>> streams;
    IInArchive* arc=nullptr;
    bool asked=false;
    explicit Reader(Task& task): t(task) {
        for (size_t i=0;i<t.parts.size();++i) streams.push_back(make_unique<Input>(t,i));
    }
    ~Reader() { if (arc) { arc->Close(); arc->Release(); } }
    SCOPED_COM
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID id,void** out) noexcept override {
        if (id==IID_IUnknown || id==IID_IArchiveOpenCallback) *out=static_cast<IArchiveOpenCallback*>(this);
        else if (id==IID_ICryptoGetTextPassword) *out=static_cast<ICryptoGetTextPassword*>(this);
        else if (id==IID_IArchiveOpenVolumeCallback) *out=static_cast<IArchiveOpenVolumeCallback*>(this);
        else { *out=nullptr; return E_NOINTERFACE; }
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE SetTotal(const UInt64*,const UInt64*) noexcept override { return S_OK; }
    HRESULT STDMETHODCALLTYPE SetCompleted(const UInt64*,const UInt64*) noexcept override { return S_OK; }
    HRESULT STDMETHODCALLTYPE CryptoGetTextPassword(BSTR* pw) noexcept override {
        asked=true;
        if (t.password.empty()) return E_ABORT;
        *pw=SysAllocString(t.password.c_str()); return *pw ? S_OK : E_OUTOFMEMORY;
    }
    HRESULT STDMETHODCALLTYPE GetProperty(PROPID prop,PROPVARIANT* v) noexcept override {
        PropVariantInit(v);
        if (prop==kpidName) {
            v->vt=VT_BSTR; v->bstrVal=SysAllocString(t.parts.front()->path.filename().c_str());
        } else if (prop==kpidSize) { v->vt=VT_UI8; v->uhVal.QuadPart=streams[0]->length; }
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetStream(const wchar_t* name,IInStream** out) noexcept override {
        *out=nullptr;
        if (!t.joined) for (size_t i=0;i<t.parts.size();++i)
            if (name && !_wcsicmp(name,t.parts[i]->path.filename().c_str())) {
                streams[i]->pos=0; *out=streams[i].get(); return S_OK;
            }
        return S_FALSE;
    }
    void open();
    void inspect();
};
struct Value : PROPVARIANT {
    Value(IInArchive* arc,PROPID id,UInt32 i=UINT_MAX) {
        PropVariantInit(this);
        check((i==UINT_MAX ? arc->GetArchiveProperty(id,this) : arc->GetProperty(i,id,this))==S_OK,L"无法读取压缩包属性。");
    }
    ~Value() { PropVariantClear(this); }
    U num(U alt=0) const {
        switch(vt) {
        case VT_UI8: return uhVal.QuadPart;
        case VT_UI4: return ulVal;
        case VT_UI2: return uiVal;
        case VT_BOOL: return boolVal!=VARIANT_FALSE;
        default: return alt;
        }
    }
    wstring text() const { return vt==VT_BSTR && bstrVal ? wstring(bstrVal,SysStringLen(bstrVal)) : wstring(); }
};
void Reader::open() {
    wchar_t exe[32768]{};
    check(GetModuleFileNameW(nullptr,exe,32768)!=0,L"找不到解压工具目录。");
    static HMODULE dll=LoadLibraryExW((Path(exe).parent_path()/L"7z.dll").c_str(),nullptr,LOAD_LIBRARY_SEARCH_SYSTEM32|LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR);
    check(dll!=nullptr,L"缺少内置的 7z.dll，请重新安装完整启动器。");
    using Factory=HRESULT (WINAPI*)(const GUID*,const GUID*,void**);
    auto fn=GetProcAddress(dll,"CreateObject");
    Factory create=nullptr;
    memcpy(&create,&fn,sizeof(create));
    GUID clsid={0x23170F69,0x40C1,0x278A,{0x10,0,0,1,0x10,BYTE(t.format),0,0}};
    check(create && create(&clsid,&IID_IInArchive,(void**)&arc)==S_OK,L"解压引擎不支持此格式。");
    UInt64 offset=0;
    check(arc->Open(streams[0].get(),&offset,this)==S_OK,L"无法打开压缩包。请检查格式、密码和分卷。");
    check(!Value(arc,kpidErrorFlags).num() && !Value(arc,kpidWarningFlags).num() && !Value(arc,kpidTailSize).num() &&
        Value(arc,kpidError).text().empty(), L"压缩包可能损坏、有多余数据或分卷缺失。"+Value(arc,kpidError).text());
    if (t.joined) check(Value(arc,kpidPhySize).num()==t.packed,L"拼接分卷总长度与压缩包不一致。");
}
struct LessName {
    bool operator()(const wstring& a,const wstring& b) const { return CompareStringOrdinal(a.c_str(),-1,b.c_str(),-1,TRUE)==CSTR_LESS_THAN; }
};
void Reader::inspect() {
    UInt32 n=0;
    check(arc->GetNumberOfItems(&n)==S_OK && n && n<=500000,L"文件列表为空或超出 50 万项上限。");
    map<wstring,bool,LessName> paths;
    set<wstring,LessName> listed;
    Digest id;
    for (auto& v:t.parts) {
        id.add(v->path.wstring()); id.add(identity(v->file.value)); id.add(to_wstring(v->size));
    }
    U block=UINT64_MAX, groupBase=0;
    unsigned games=0;
    for (UInt32 i=0;i<n;++i) {
        auto s=Value(arc,kpidPath,i).text();
        replace(s.begin(),s.end(),L'/',L'\\');
        check(!s.empty() && s.front()!=L'\\' && s.size()<246 && listed.insert(s).second,
            L"压缩包路径过长、重复或非法。请尝试更短的解压位置。\n"+s);
        bool dir=Value(arc,kpidIsDir,i).num()!=0;
        U size=Value(arc,kpidSize,i).num(dir ? 0 : limit+1);
        check(size<=limit-t.total && (!dir || !size),L"文件大小未知或超过工具上限。");
        U attr=Value(arc,kpidAttrib,i).num();
        U mode=Value(arc,kpidPosixAttrib,i).num(attr>>16)&0170000;
        check(!Value(arc,kpidIsAnti,i).num() && !Value(arc,kpidIsAltStream,i).num() &&
            Value(arc,kpidSymLink,i).text().empty() && Value(arc,kpidHardLink,i).text().empty() &&
            !(attr & FILE_ATTRIBUTE_REPARSE_POINT) && (!mode || mode==0100000 || mode==0040000),
            L"不支持链接或特殊文件。\n"+s);
        size_t begin=0;
        for (;;) {
            auto end=s.find(L'\\',begin);
            safePart(s.substr(begin,end-begin));
            bool folder=dir || end!=wstring::npos;
            auto result=paths.emplace(s.substr(0,end),folder);
            check(result.second || (folder && result.first->second),L"解压后文件路径冲突。");
            if (end==wstring::npos) break;
            begin=end+1;
        }
        if (Value(arc,kpidEncrypted,i).num() && t.password.empty()) { asked=true; throw Problem{L"需要解压密码。"}; }
        Path rel(s);
        if (!dir && !_wcsicmp(rel.filename().c_str(),L"game_scarlett_master.exe")) { ++games; t.game=s; }
        auto b=Value(arc,kpidBlock,i).num(UINT64_MAX);
        const bool shared=(t.format==7 && b!=UINT64_MAX && b==block) || Value(arc,kpidSolid,i).num();
        if (t.groups.empty() || (!shared && t.total-groupBase>=32*MiB)) {
            t.groups.emplace_back(); groupBase=t.total;
        }
        if (b!=UINT64_MAX) block=b;
        t.total+=size;
        t.entries.push_back({rel,size,dir});
        t.groups.back().ids.push_back(i);
        t.groups.back().end=t.total;
        id.add(s); id.add(to_wstring(size)); id.add(to_wstring(Value(arc,kpidCRC,i).num()));
    }
    if (games!=1) t.game.clear();
    check(t.total>0,L"压缩包没有可解压的数据。");
    t.key=id.finish();
    DWORD perCluster=0, sector=0, freeClusters=0, clusters=0;
    check(GetDiskFreeSpaceW(t.output.root_path().c_str(),&perCluster,&sector,&freeClusters,&clusters)!=0,L"无法读取磁盘参数。");
    t.margin=16*MiB+paths.size()*max<U>(U(perCluster)*sector,4096);
}

string hashFile(const Path& path, U size) {
    Handle h(CreateFileW(path.c_str(),GENERIC_READ,FILE_SHARE_READ,nullptr,OPEN_EXISTING,FILE_FLAG_OPEN_REPARSE_POINT,nullptr));
    check(valid(h.value),L"无法读取待核对的文件。\n"+path.wstring());
    identity(h.value);
    Digest fileHash;
    vector<char> buf(MiB);
    DWORD got=0;
    do {
        check(ReadFile(h.value,buf.data(),DWORD(buf.size()),&got,nullptr) && got<=size,L"已有文件长度不符。");
        size-=got; fileHash.update(buf.data(),got);
    } while (got);
    check(!size,L"已有文件不完整，已保留现有文件。");
    return fileHash.finish();
}
void directory(const Path& root,const Path& dir) {
    if (root==dir) { plain(dir); return; }
    check(dir.has_parent_path() && dir!=dir.parent_path(),L"目标路径错误。");
    directory(root,dir.parent_path());
    check(CreateDirectoryW(dir.c_str(),nullptr) || GetLastError()==ERROR_ALREADY_EXISTS,L"无法创建目录。\n"+dir.wstring());
    plain(dir);
}
struct Writer final : IArchiveExtractCallback, ICryptoGetTextPassword, ISequentialOutStream {
    Reader& reader;
    Task& t;
    Handle dest;
    unique_ptr<Digest> fileHash;
    Digest batch;
    Path path,tmp;
    U left=0;
    size_t index=0;
    bool skip=false, existing=false;
    explicit Writer(Reader& r): reader(r), t(r.t) {}
    SCOPED_COM
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID id,void** out) noexcept override {
        if (id==IID_IUnknown || id==IID_IArchiveExtractCallback || id==IID_IProgress) *out=static_cast<IArchiveExtractCallback*>(this);
        else if (id==IID_ICryptoGetTextPassword) *out=static_cast<ICryptoGetTextPassword*>(this);
        else if (id==IID_ISequentialOutStream) *out=static_cast<ISequentialOutStream*>(this);
        else { *out=nullptr; return E_NOINTERFACE; }
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE CryptoGetTextPassword(BSTR* pw) noexcept override { return reader.CryptoGetTextPassword(pw); }
    HRESULT STDMETHODCALLTYPE SetTotal(UInt64) noexcept override { return S_OK; }
    HRESULT STDMETHODCALLTYPE SetCompleted(const UInt64*) noexcept override { return S_OK; }
    HRESULT STDMETHODCALLTYPE PrepareOperation(Int32) noexcept override { return S_OK; }
    template<class F> HRESULT attempt(F work) noexcept {
        if (!t.error.empty()) return E_ABORT;
        try { work(); return S_OK; }
        catch (const Problem& e) { t.error=e.text; }
        catch (...) { t.error=L"无法处理此压缩包中的文件。"; }
        return E_ABORT;
    }
    HRESULT STDMETHODCALLTYPE GetStream(UInt32 i,ISequentialOutStream** out,Int32 ask) noexcept override {
        *out=nullptr;
        return attempt([&] {
            skip=ask!=0;
            if (skip) return;
            auto& ids=t.groups[t.group].ids;
            check(index<ids.size() && ids[index++]==i,L"压缩包不支持按此顺序解压。");
            auto& e=t.entries.at(i);
            t.name=e.name.wstring();
            t.pulse();
            left=e.size;
            path=t.output/e.name;
            if (!t.testing) directory(t.output,e.dir ? path : path.parent_path());
            if (e.dir) return;
            fileHash=make_unique<Digest>();
            if (!t.testing) {
                existing=GetFileAttributesW(path.c_str())!=INVALID_FILE_ATTRIBUTES;
                check(!existing || t.retry,L"目标文件已存在，已停止以免覆盖。\n"+path.wstring());
                if (!existing) {
                    tmp=t.output/(L".vic-"+to_wstring(GetCurrentProcessId())+L"-"+to_wstring(i)+L".part");
                    dest.value=CreateFileW(tmp.c_str(),GENERIC_WRITE|DELETE,0,nullptr,CREATE_NEW,FILE_ATTRIBUTE_NORMAL,nullptr);
                    check(valid(dest.value),L"无法创建临时文件，请检查目标目录。");
                    FILE_DISPOSITION_INFO discard{TRUE};
                    check(SetFileInformationByHandle(dest.value,FileDispositionInfo,&discard,sizeof(discard))!=0,L"无法保护临时文件。");
                }
            }
            *out=static_cast<ISequentialOutStream*>(this);
        });
    }
    HRESULT STDMETHODCALLTYPE Write(const void* data,UInt32 n,UInt32* wrote) noexcept override {
        if (wrote) *wrote=0;
        return attempt([&] {
            check(fileHash && n<=left,L"解压数据长度超过文件清单。");
            if (valid(dest.value)) writeAll(dest.value,data,n);
            fileHash->update(data,n);
            t.done+=n; left-=n;
            if (wrote) *wrote=n;
            if (!t.testing && t.fast && t.next<t.plan.size() && t.done>=t.lastFlush+stride &&
                t.plan[t.next].at<=t.done) {
                if (valid(dest.value)) flush(dest.value);
                t.collect(false);
            }
            t.pulse();
        });
    }
    HRESULT STDMETHODCALLTYPE SetOperationResult(Int32 result) noexcept override {
        return attempt([&] {
            check(result==0,L"文件解码或完整性检查失败。请检查分卷和密码。\n"+t.name);
            if (skip) return;
            check(!left,L"解压数据不完整。\n"+t.name);
            if (!fileHash) return;
            auto digest=fileHash->finish();
            fileHash.reset();
            batch.add(utf(digest));
            if (!t.testing) {
                if (existing) check(hashFile(path,t.entries[t.groups[t.group].ids[index-1]].size)==digest,
                    L"已解压的文件发生变化，停止以免覆盖。");
                else {
                    flush(dest.value);
                    FILE_DISPOSITION_INFO keep{FALSE};
                    check(SetFileInformationByHandle(dest.value,FileDispositionInfo,&keep,sizeof(keep))!=0,L"无法保存解压文件。");
                    CloseHandle(dest.release());
                    check(MoveFileExW(tmp.c_str(),path.c_str(),MOVEFILE_WRITE_THROUGH)!=0,L"无法保存解压文件，请检查路径和空间。\n"+path.wstring());
                }
            }
        });
    }
    string run() {
        auto& g=t.groups[t.group];
        auto hr=reader.arc->Extract(g.ids.data(),UInt32(g.ids.size()),0,this);
        check(t.error.empty(),t.error);
        check(hr==S_OK && index==g.ids.size() && t.done==g.end && !fileHash,L"解压引擎无法完整读取文件组。请检查密码和分卷。");
        return batch.finish();
    }
};
string link(const string& prev,const string& next) {
    Digest d; d.add(utf(prev)); d.add(utf(next)); return d.finish();
}
void recover(Task& t) {
    if (!t.retry) return;
    string key,expected;
    int unsafe=1;
    ifstream record("checkpoint");
    check(bool(record>>key>>t.start>>expected>>unsafe) && key==t.key && t.start>=0 && size_t(t.start)<=t.groups.size(),
          L"任务记录与原压缩包不匹配，已保留所有文件。");
    check(!unsafe,L"极限模式在不可恢复的位置中断。请保留已解压文件，重新获取原压缩包。");
    plain(t.output);
    for (int i=0;i<t.start;++i) {
        Digest d;
        for (auto j:t.groups[i].ids) {
            const auto& e=t.entries[j];
            auto p=t.output/e.name;
            plain(e.dir ? p : p.parent_path());
            if (!e.dir) d.add(utf(hashFile(p,e.size)));
            t.done+=e.size;
            t.name=L"核对已解压文件 · "+e.name.wstring(); t.pulse();
        }
        t.chain=link(t.chain,d.finish());
    }
    check(t.chain==expected,L"已解压的文件被改动，无法自动续解。");
}
void process(Reader& reader) {
    Task& t=reader.t;
    reader.open(); reader.inspect();
    auto bindOutput=[&] {
        Digest d; d.add(t.output.wstring());
        t.key=link(t.key,d.finish());
    };
    if (t.retry) bindOutput();
    recover(t);
    vector<string> expected(t.groups.size());
    for (t.group=t.start;t.group<int(t.groups.size());++t.group) {
        Writer writer(reader);
        expected[t.group]=writer.run();
    }
    for (auto& v : t.parts) check(v->used,L"以下文件未被识别为本包分卷，已停止。\n"+v->path.wstring());
    t.schedule();
    t.testing=false;
    t.status("ready");
    wstring command=line(); // The only transition that can authorize source mutation.
    // A different parent on the same volume doesn't invalidate the read trace.
    auto separator=command.find(L'\t');
    if (separator!=wstring::npos) {
        Path chosen(command.substr(separator+1));
        check(!t.retry && !_wcsicmp(chosen.root_path().c_str(),t.output.root_path().c_str()),
              L"更改解压位置时必须使用同一个磁盘。");
        safePart(chosen.filename().wstring());
        t.output=chosen;
        command.resize(separator);
    }
    check(command==L"GO STABLE" || command==L"GO EXTREME",L"已取消，原压缩包未更改。");
    t.fast=command==L"GO EXTREME";
    local(t.output);
    if (!t.retry) bindOutput();
    for (const auto& e:t.entries)
        check(t.output.native().size()+e.name.native().size()<246,L"路径过长，请选择更短的解压位置。\n"+e.name.wstring());
    check(t.available()>=(t.fast?t.extreme:t.stable),L"可用空间不足，请腾出更多空间后重试。");
    if (!t.retry) check(CreateDirectoryW(t.output.c_str(),nullptr)!=0,L"目标目录已存在或无法创建，请选择新的位置。");
    Handle root(CreateFileW(t.output.c_str(),GENERIC_READ,FILE_SHARE_READ|FILE_SHARE_WRITE,nullptr,OPEN_EXISTING,
        FILE_FLAG_BACKUP_SEMANTICS|FILE_FLAG_OPEN_REPARSE_POINT,nullptr));
    check(valid(root.value),L"无法打开解压目录。");
    identity(root.value,true);
    t.checkpoint(t.start,false);
    t.lastFlush=t.done.load();
    for (t.group=t.start;t.group<int(t.groups.size());++t.group) {
        t.pulse(true);
        if (t.stopping) { t.status("stopped",L"已在可恢复的位置停止。"); return; }
        Writer writer(reader);
        string digest=writer.run();
        check(digest==expected[t.group],L"文件与预检内容不同，已停止释放空间。");
        t.chain=link(t.chain,digest);
        t.checkpoint(t.group+1,false);
        t.risky=false;
        t.collect(true);
    }
    check(reader.arc->Close()==S_OK,L"解压已完成，但无法关闭原压缩包。");
    reader.arc->Release(); reader.arc=nullptr;
    bool clean=true;
    for (auto& v:t.parts) {
        FILE_DISPOSITION_INFO del{TRUE};
        if (!SetFileInformationByHandle(v->file.value,FileDispositionInfo,&del,sizeof(del))) clean=false;
        else { CloseHandle(v->file.release()); }
    }
    if (clean) t.released=t.packed;
    t.status(clean?"done":"leftover",t.game);
}

void start(Task& t) {
    auto request=line();
    check(request==L"new" || request==L"resume",L"未知任务。");
    t.retry=request==L"resume";
    wstring type=line();
    t.joined=type==L"zip.001" || type==L"7z.001";
    t.format=(type==L"zip" || type==L"zip.001")?1:(type==L"7z" || type==L"7z.001")?7:type==L"rar"?3:0;
    check(t.format!=0,L"仅支持 ZIP、7z、RAR。");
    t.output=Path(line()); local(t.output); safePart(t.output.filename().wstring());
    check(t.retry || GetFileAttributesW(t.output.c_str())==INVALID_FILE_ATTRIBUTES,L"目标文件夹已存在。请使用一个新名称，避免覆盖已有文件。");
    U count=number(10000);
    check(count!=0,L"没有选择压缩包。");
    for (U i=0;i<count;++i) {
        Path p(line());
        local(p); safePart(p.filename().wstring());
        check(!_wcsicmp(p.root_path().c_str(),t.output.root_path().c_str()) &&
              (!i || t.parts[0]->path.parent_path()==p.parent_path()),L"压缩包、所有分卷与解压目录必须在同一个 NTFS 卷。");
        auto v=make_unique<Volume>(p,t.retry);
        t.packed+=v->size;
        check(t.packed<=limit,L"超出 16 TiB 支持范围。");
        t.parts.push_back(move(v));
    }
    if (t.format==3) {
        unsigned char sig[8]{}; DWORD got=0;
        check(ReadFile(t.parts[0]->file.value,sig,8,&got,nullptr) && got==8,L"无法读取 RAR 文件头。");
        if (sig[6]==1) t.format=0xcc;
    }
    auto n=number(64);
    for (U i=0;i<n;++i) t.passwords.push_back(line());
    if (!n) t.passwords.push_back(L"");
    for (auto& pw:t.passwords) {
        t.password=pw;
        t.status("testing",L"读取目录和分卷");
        Reader reader(t);
        try { process(reader); return; }
        catch (const Problem&) {
            if (!t.testing || !reader.asked || GetFileAttributesW(L"stop")!=INVALID_FILE_ATTRIBUTES) throw;
            t.entries.clear(); t.groups.clear(); t.error.clear(); t.plan.clear();
            t.total=0; t.done=0; t.group=-1; t.chain="-";
            for (auto& v:t.parts) { fill(v->blocks.begin(),v->blocks.end(),Block{}); v->used=false; }
        }
    }
    t.status("password",n?L"密码不正确或加密包不完整，请检查后重试。":L"此压缩包需要密码。");
}
}
int wmain(int argc,wchar_t** argv) {
    if (argc!=2 || wcscmp(argv[1],L"--unpack")) return 2;
    _setmode(_fileno(stdin),_O_BINARY);
    Handle lock(CreateFileW(L"worker.lock",GENERIC_WRITE,0,nullptr,OPEN_ALWAYS,FILE_FLAG_OPEN_REPARSE_POINT,nullptr));
    if (!valid(lock.value)) return 2;
    Task task;
    try {
        try { start(task); return 0; }
        catch (const Problem& e) {
            task.output.clear();
            task.status(task.risky?"lost":"error",e.text+(task.risky?L" 本组已释放部分原数据，可能需要重新下载。":L""));
        } catch (...) {
            task.output.clear(); task.status("error",L"解压工具运行失败，已保留现有文件。");
        }
    } catch (...) {}
    return 1;
}
