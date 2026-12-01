// Windows x64, MSVC /std:c++17 /EHsc /MT, Windows SDK 10.0.19041 or newer.
// Read-only. Do not load any vendor SDK or submit GPU work. Output: UTF-8 key=value.
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#include <d3d12.h>
#include <dxgi1_4.h>
#include <winternl.h> // NTSTATUS for d3dkmthk.h
#include <d3dkmthk.h>
#include <wrl/client.h>
#include <cstdio>
#include <string>

#pragma comment(lib, "dxgi.lib")
#pragma comment(lib, "d3d12.lib")
#pragma comment(lib, "gdi32.lib")

using Microsoft::WRL::ComPtr;

static int error(const char* stage, HRESULT hr) {
    std::printf("stage=%s\nhr=%08lX\n", stage, static_cast<unsigned long>(hr));
    return 1;
}

static std::string description(const DXGI_ADAPTER_DESC1& desc) {
    const auto len = static_cast<int>(wcsnlen_s(desc.Description, _countof(desc.Description)));
    char buf[sizeof(desc.Description) * 2] = {};
    const auto n = WideCharToMultiByte(CP_UTF8, 0, desc.Description, len, buf, sizeof(buf), nullptr, nullptr);
    std::string name(buf, n);
    for (char& c : name) if (static_cast<unsigned char>(c) < 0x20) c = ' ';
    return name;
}

// Probe only as high as the translator's required model. At the ceiling the
// value means "at least 6.6", not "maximum 6.6". Older runtimes may reject
// an unknown input enumerant. Other errors must not masquerade as a low SM.
static HRESULT shader_model(ID3D12Device* device, unsigned& result) {
    const unsigned requests[] = {0x66, 0x65, 0x64, 0x63, 0x62, 0x61, 0x60, 0x51};
    for (auto req : requests) {
        D3D12_FEATURE_DATA_SHADER_MODEL sm{static_cast<D3D_SHADER_MODEL>(req)};
        const HRESULT hr = device->CheckFeatureSupport(D3D12_FEATURE_SHADER_MODEL, &sm, sizeof(sm));
        if (hr == E_INVALIDARG) continue;
        if (FAILED(hr)) return hr;
        const auto value = static_cast<unsigned>(sm.HighestShaderModel);
        if (value > req || (value != 0x51 && (value < 0x60 || value > 0x66))) return E_UNEXPECTED;
        result = value;
        return S_OK;
    }
    return E_INVALIDARG;
}

// Query effective HAGS state on this LUID, not a machine-wide registry preference.
static const char* scheduling(LUID luid) {
#if (DXGKDDI_INTERFACE_VERSION >= DXGKDDI_INTERFACE_VERSION_WDDM2_7)
    D3DKMT_OPENADAPTERFROMLUID open{};
    open.AdapterLuid = luid;
    if (D3DKMTOpenAdapterFromLuid(&open) < 0) return "unknown";
    D3DKMT_WDDM_2_7_CAPS caps{};
    D3DKMT_QUERYADAPTERINFO query{};
    query.hAdapter = open.hAdapter;
    query.Type = KMTQAITYPE_WDDM_2_7_CAPS;
    query.pPrivateDriverData = &caps;
    query.PrivateDriverDataSize = sizeof(caps);
    const auto status = D3DKMTQueryAdapterInfo(&query);
    D3DKMT_CLOSEADAPTER close{open.hAdapter};
    D3DKMTCloseAdapter(&close);
    if (status >= 0) return caps.HwSchEnabled ? "on" : "off";
#endif
    return "unknown";
}

int main() {
    SetErrorMode(SEM_FAILCRITICALERRORS | SEM_NOGPFAULTERRORBOX | SEM_NOOPENFILEERRORBOX);
    std::puts("probe=1");
    // Match upstream's normal host.rs and play/adapter.rs: default adapter
    // and FL 12_0, then the exact device LUID. Never substitute a nicer GPU.
    ComPtr<ID3D12Device> device;
    HRESULT hr = D3D12CreateDevice(nullptr, D3D_FEATURE_LEVEL_12_0, IID_PPV_ARGS(&device));
    if (FAILED(hr)) return error("device", hr);
    const LUID luid = device->GetAdapterLuid();
    ComPtr<IDXGIFactory4> factory;
    hr = CreateDXGIFactory1(IID_PPV_ARGS(&factory));
    if (FAILED(hr)) return error("factory", hr);
    ComPtr<IDXGIAdapter1> adapter;
    hr = factory->EnumAdapterByLuid(luid, IID_PPV_ARGS(&adapter));
    if (FAILED(hr)) return error("adapter", hr);
    DXGI_ADAPTER_DESC1 desc{};
    hr = adapter->GetDesc1(&desc);
    if (FAILED(hr)) return error("description", hr);
    std::printf("luid=%08lX%08lX\nname=%s\nflags=%u\n", static_cast<unsigned long>(luid.HighPart),
                luid.LowPart, description(desc).c_str(), desc.Flags);
    std::printf("pci=PCI\\VEN_%04X&DEV_%04X&SUBSYS_%08X&REV_%02X\n", desc.VendorId,
                desc.DeviceId, desc.SubSysId, desc.Revision);
    unsigned sm = 0;
    hr = shader_model(device.Get(), sm);
    if (SUCCEEDED(hr)) std::printf("sm=%02X\n", sm);
    else std::printf("sm=unknown\nsmhr=%08lX\n", static_cast<unsigned long>(hr));
    std::printf("hags=%s\nstage=done\n", scheduling(luid));
    return 0;
}
