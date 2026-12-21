#include <windows.h>

extern HMODULE swiftshare_get_webview2_loader(void);

typedef HRESULT (__stdcall *PFN_CompareBrowserVersions)(LPCWSTR, LPCWSTR, int*);
typedef HRESULT (__stdcall *PFN_CreateEnv)(void*);
typedef HRESULT (__stdcall *PFN_CreateEnvOpts)(LPCWSTR, LPCWSTR, void*, void*);
typedef HRESULT (__stdcall *PFN_GetVer)(LPCWSTR, LPWSTR*);
typedef HRESULT (__stdcall *PFN_GetVerOpts)(LPCWSTR, void*, LPWSTR*);

static FARPROC resolve_fn(const char* name) {
    HMODULE mod = swiftshare_get_webview2_loader();
    if (!mod) return NULL;
    return GetProcAddress(mod, name);
}

HRESULT __stdcall CompareBrowserVersions(LPCWSTR v1, LPCWSTR v2, int* result) {
    PFN_CompareBrowserVersions fn = (PFN_CompareBrowserVersions)resolve_fn("CompareBrowserVersions");
    if (!fn) return E_FAIL;
    return fn(v1, v2, result);
}

HRESULT __stdcall CreateCoreWebView2Environment(void* handler) {
    PFN_CreateEnv fn = (PFN_CreateEnv)resolve_fn("CreateCoreWebView2Environment");
    if (!fn) return E_FAIL;
    return fn(handler);
}

HRESULT __stdcall CreateCoreWebView2EnvironmentWithOptions(LPCWSTR browser, LPCWSTR userData, void* opts, void* handler) {
    PFN_CreateEnvOpts fn = (PFN_CreateEnvOpts)resolve_fn("CreateCoreWebView2EnvironmentWithOptions");
    if (!fn) return E_FAIL;
    return fn(browser, userData, opts, handler);
}

HRESULT __stdcall GetAvailableCoreWebView2BrowserVersionString(LPCWSTR browser, LPWSTR* ver) {
    PFN_GetVer fn = (PFN_GetVer)resolve_fn("GetAvailableCoreWebView2BrowserVersionString");
    if (!fn) return E_FAIL;
    return fn(browser, ver);
}

HRESULT __stdcall GetAvailableCoreWebView2BrowserVersionStringWithOptions(LPCWSTR browser, void* opts, LPWSTR* ver) {
    PFN_GetVerOpts fn = (PFN_GetVerOpts)resolve_fn("GetAvailableCoreWebView2BrowserVersionStringWithOptions");
    if (!fn) return E_FAIL;
    return fn(browser, opts, ver);
}
