// LinkHelm tunnel manager (beta1.0.85) — pure C++ connect flow.
// Engine (hev-socks5-tunnel) runs inside OUR job object: UI dies -> engines
// die, kernel-guaranteed. netsh/route calls are direct ANSI-safe captures.

#include "tun_manager.h"
#include "net_control.h"
#include "share_policy.h"

#include <winsock2.h>
#include <ws2tcpip.h>
#include <iphlpapi.h>
#include <shellapi.h>
#include <shlobj.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cstdio>
#include <fstream>

#pragma comment(lib, "ws2_32.lib")
#pragma comment(lib, "iphlpapi.lib")

namespace linkhelm {
namespace {

constexpr wchar_t kAdapterName[] = L"LinkHelm-IwIP";
constexpr char kTunGateway[] = "10.0.0.1";
constexpr char kTunLocalIp[] = "10.0.0.2";

std::string Utf8(const std::wstring& w) {
    if (w.empty()) return {};
    int n = WideCharToMultiByte(CP_UTF8, 0, w.data(), (int)w.size(),
                                nullptr, 0, nullptr, nullptr);
    std::string out((size_t)n, '\0');
    WideCharToMultiByte(CP_UTF8, 0, w.data(), (int)w.size(), &out[0], n,
                        nullptr, nullptr);
    return out;
}
std::wstring Utf16(const std::string& s) {
    if (s.empty()) return {};
    int n = MultiByteToWideChar(CP_UTF8, 0, s.data(), (int)s.size(),
                                nullptr, 0);
    std::wstring out((size_t)n, L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.data(), (int)s.size(), &out[0], n);
    return out;
}
std::string AnsiToUtf8(const std::string& a) {
    if (a.empty()) return {};
    int w = MultiByteToWideChar(CP_ACP, 0, a.c_str(), -1, nullptr, 0);
    std::wstring ws((size_t)w, L'\0');
    if (w) {MultiByteToWideChar(CP_ACP, 0, a.c_str(), -1, ws.data(), w);ws.resize((size_t)(w-1));}
    return Utf8(ws);
}

int RunCapture(const std::wstring& cmdline, std::string& out, DWORD timeoutMs = 8000) {
    DWORD code=STILL_ACTIVE;
    return linkhelm::RunChild(cmdline,true,timeoutMs,&out,&code) ? (int)code : -1;
}

int Run(const std::wstring& c) {
    std::string out;
    return RunCapture(c, out);
}

std::wstring Q(const std::wstring& s) { return L"\"" + s + L"\""; }

// Read the native route table: no localized route-print parsing.
bool ReadRoutes(std::vector<MIB_IPFORWARDROW>& rows) {
    ULONG bytes=0;
    if(GetIpForwardTable(nullptr,&bytes,FALSE)!=ERROR_INSUFFICIENT_BUFFER)return false;
    std::vector<unsigned char> storage(bytes);
    auto* table=reinterpret_cast<MIB_IPFORWARDTABLE*>(storage.data());
    if(GetIpForwardTable(table,&bytes,FALSE)!=NO_ERROR)return false;
    rows.assign(table->table,table->table+table->dwNumEntries);return true;
}
DWORD TunnelIndex(std::wstring* friendly=nullptr){
    ULONG bytes=0;
    if(GetAdaptersAddresses(AF_INET,0,nullptr,nullptr,&bytes)!=ERROR_BUFFER_OVERFLOW)return 0;
    std::vector<unsigned char> storage(bytes);
    auto* addrs=reinterpret_cast<IP_ADAPTER_ADDRESSES*>(storage.data());
    if(GetAdaptersAddresses(AF_INET,0,nullptr,addrs,&bytes)!=NO_ERROR)return 0;
    for(auto* a=addrs;a;a=a->Next){
        if(!a->AdapterName)continue;
        std::string id=a->AdapterName, normalized;
        for(unsigned char c:id)if(c!='{'&&c!='}')normalized+=char(toupper(c));
        if(normalized==sharing::kTunnelGuid){
            if(friendly)*friendly=a->FriendlyName?a->FriendlyName:L"";
            return a->IfIndex;
        }
    }
    return 0;
}
std::wstring IPv4Text(DWORD address){
    IN_ADDR a{};a.S_un.S_addr=address;
    wchar_t text[INET_ADDRSTRLEN]{};
    return InetNtopW(AF_INET,&a,text,INET_ADDRSTRLEN)?text:L"";
}

std::wstring EngineDir() {
    wchar_t lad[MAX_PATH]{};
    if (SUCCEEDED(SHGetFolderPathW(nullptr, CSIDL_LOCAL_APPDATA, nullptr, 0,
                                   lad))) {
        std::wstring d = std::wstring(lad) + L"\\LinkHelm\\engine";
        CreateDirectoryW(d.c_str(), nullptr);
        return d;
    }
    return L".";
}

// beta1.1.2: "TUN adapter did not appear (engine may have exited)" used to
// be a dead end -- the engine's own stderr was sitting in a file nobody read.
// Surface its last lines so the real reason (bad config / SOCKS5 refused /
// wintun busy) is visible in the UI log.
void DumpEngineLogTail(const std::function<void(const std::wstring&)>& log) {
    std::wstring p = EngineDir() + L"\\engine_stdout.log";
    FILE* f = _wfopen(p.c_str(), L"rb");
    if (!f) return;
    std::string data;
    char b[4096];
    size_t n;
    while ((n = fread(b, 1, sizeof(b), f)) > 0) data.append(b, n);
    fclose(f);
    if (data.size() > 1600) data = data.substr(data.size() - 1600);
    std::vector<std::string> lines;
    size_t s = 0;
    while (s < data.size()) {
        size_t e = data.find('\n', s);
        if (e == std::string::npos) e = data.size();
        std::string ln = data.substr(s, e - s);
        while (!ln.empty() && (ln.back() == '\r' || ln.back() == '\n'))
            ln.pop_back();
        if (!ln.empty()) lines.push_back(ln);
        s = e + 1;
    }
    int from = lines.size() > 8 ? (int)lines.size() - 8 : 0;
    if (from == (int)lines.size()) log(L"[engine] stdout log is empty");
    for (int i = from; i < (int)lines.size(); ++i)
        log(L"[engine] " + Utf16(AnsiToUtf8(lines[i])));
}

}  // namespace

struct TunnelManager::Impl {
    HANDLE job = nullptr;   // kill-on-close; engine lives inside
    HANDLE stop_evt = nullptr;  // beta1.1.2: interruptible monitor sleep
    Impl() {
        stop_evt = CreateEventW(nullptr, TRUE, FALSE, nullptr);  // manual reset
    }
    ~Impl() {
        if (stop_evt) CloseHandle(stop_evt);
    }
};

TunnelManager::TunnelManager(LogFn log, StateFn status)
    : log_(std::move(log)), status_(std::move(status)), impl_(new Impl) {}

TunnelManager::~TunnelManager() {
    Stop();
    if (impl_->job) CloseHandle(impl_->job);
    delete impl_;
}

bool TunnelManager::PrecheckSocks5(const TunnelConfig& cfg,
                                   std::wstring* error) {
    WSADATA wsa;
    WSAStartup(MAKEWORD(2, 2), &wsa);
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons((u_short)cfg.phone_port);
    inet_pton(AF_INET, Utf8(cfg.phone_ip).c_str(), &addr.sin_addr);
    // beta1.1.2: ICS/hotspot switching rebuilds the phone link for a few
    // hundred ms; a single 5s attempt reported "phone proxy precheck failed"
    // for a purely transient flap (screenshots: two failed prechecks right
    // after "hotspot: ..."). Try 3 short attempts before declaring failure.
    // beta1.1.3: 1.5s -> 0.8s per attempt and 250 -> 150ms between them;
    // a healthy LAN connect answers in <50ms, so this only speeds up the
    // genuinely-down case (WLAN dropped) without losing flap tolerance.
    for (int attempt = 0; attempt < 3; ++attempt) {
        SOCKET s = socket(AF_INET, SOCK_STREAM, 0);
        u_long nb = 1;
        ioctlsocket(s, FIONBIO, &nb);
        connect(s, (sockaddr*)&addr, sizeof(addr));
        fd_set w;
        FD_ZERO(&w);
        FD_SET(s, &w);
        timeval tv{0, 800000};
        // beta1.0.86 fix: writability alone is NOT success — a failed connect
        // also marks the socket writable. Read SO_ERROR for the real verdict.
        bool ok = false;
        if (select(0, nullptr, &w, nullptr, &tv) > 0) {
            int soerr = 0;
            int len = sizeof(soerr);
            getsockopt(s, SOL_SOCKET, SO_ERROR, (char*)&soerr, &len);
            ok = (soerr == 0);
        }
        closesocket(s);
        if (ok) return true;
        if (attempt < 2) Sleep(150);
    }
    if (error) {
        *error = L"phone proxy precheck failed (" + cfg.phone_ip + L":" +
                 std::to_wstring(cfg.phone_port) +
                 L"): Wi-Fi / hotspot link may be down (check WLAN), or credentials wrong";
    }
    return false;
}

bool TunnelManager::WriteEngineConfig(const TunnelConfig& cfg,
                                      std::wstring* path) {
    std::wstring dir = EngineDir();
    *path = dir + L"\\main.yml";
    std::wstring yaml = L"tunnel:\n  name: " + std::wstring(kAdapterName) +
        L"\n  guid: " + Utf16(sharing::kTunnelGuid) +
        L"\n  mtu: 1420\n  ipv4: 10.0.0.1\n  ipv6: 'fc00::1'\n  icmp: 'off'\n"
        L"socks5:\n  address: '" + cfg.phone_ip + L"'\n  port: " +
        std::to_wstring(cfg.phone_port) +
        L"\n  udp: 'udp'\n  udp-address: '" + cfg.phone_ip + L"'\n";
    if (!cfg.socks_user.empty())
        yaml += L"  username: '" + cfg.socks_user + L"'\n";
    if (!cfg.socks_pass.empty())
        yaml += L"  password: '" + cfg.socks_pass + L"'\n";
    yaml += L"misc:\n  connect-timeout: 25000\n"
            L"  tcp-read-write-timeout: 300000\n"
            L"  udp-read-write-timeout: 900000\n  max-session-count: 0\n  log-level: info\n";
    FILE* f = _wfopen(path->c_str(), L"wb");
    if (!f) return false;
    std::string yaml8 = Utf8(yaml);
    fwrite(yaml8.c_str(), 1, yaml8.size(), f);
    fclose(f);
    return true;
}

bool TunnelManager::LaunchEngine(const std::wstring& cfg_path,
                                 std::wstring* error) {
    if (!impl_->job) {
        JOBOBJECT_EXTENDED_LIMIT_INFORMATION jli{};
        jli.BasicLimitInformation.LimitFlags =
            JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
        impl_->job = CreateJobObjectW(nullptr, nullptr);
        SetInformationJobObject(impl_->job,
                                JobObjectExtendedLimitInformation, &jli,
                                sizeof(jli));
    }
    // engine exe: next to this exe, engine\hev-socks5-tunnel.exe
    wchar_t self[MAX_PATH]{};
    GetModuleFileNameW(nullptr, self, MAX_PATH);
    std::wstring d(self);
    auto slash = d.rfind(L'\\');
    if (slash != std::wstring::npos) d = d.substr(0, slash);
    std::wstring exe = d + L"\\engine\\hev-socks5-tunnel.exe";
    std::wstring cmd = L"\"" + exe + L"\" \"" + cfg_path + L"\"";
    // engine stdout -> log
    std::wstring logp = EngineDir() + L"\\engine_stdout.log";
    HANDLE lf = CreateFileW(logp.c_str(), GENERIC_WRITE, FILE_SHARE_READ,
                            nullptr, OPEN_ALWAYS, FILE_ATTRIBUTE_NORMAL,
                            nullptr);
    if (lf != INVALID_HANDLE_VALUE)
        SetFilePointer(lf, 0, nullptr, FILE_END);
    STARTUPINFOW si{};
    si.cb = sizeof(si);
    si.dwFlags = STARTF_USESTDHANDLES | STARTF_USESHOWWINDOW;
    si.wShowWindow = SW_HIDE;
    si.hStdOutput = lf;
    si.hStdError = lf;
    PROCESS_INFORMATION pi{};
    BOOL ok = CreateProcessW(nullptr, &cmd[0], nullptr, nullptr, TRUE,
                             CREATE_SUSPENDED | CREATE_NO_WINDOW, nullptr,
                             EngineDir().c_str(), &si, &pi);
    if (lf != INVALID_HANDLE_VALUE) CloseHandle(lf);
    if (!ok) {
        if (error) *error = L"engine start failed (hev-socks5-tunnel)";
        return false;
    }
    AssignProcessToJobObject(impl_->job, pi.hProcess);
    ResumeThread(pi.hThread);
    CloseHandle(pi.hThread);
    engine_ = pi.hProcess;
    engine_pid_ = pi.dwProcessId;
    return true;
}

bool TunnelManager::WaitAdapter(int seconds, std::wstring* conn_name) {
    for(int i=0;i<seconds*5;++i){
        if(engine_ && WaitForSingleObject(engine_,0)==WAIT_OBJECT_0)return false;
        if(TunnelIndex(conn_name) && !conn_name->empty())return true;
        Sleep(200);
    }
    return false;
}

bool TunnelManager::ConfigureAdapter(const std::wstring& conn_name) {
    std::wstring n = Q(conn_name);
    if (Run(L"netsh interface ipv4 set address name=" + n +
        L" static 10.0.0.2 255.255.255.0 none") != 0) return false;
    // beta1.0.88: user order 119/223/114 as statics; then PROBE the phone
    // side: query each candidate via the phone SOCKS5 UDP relay and REORDER
    // primary to the first that answers (host-consistent on networks whose
    // DHCP DNS hijacks/redirects - the field instability source).
    Run(L"netsh interface ipv4 set dns name=" + n +
        L" static 119.29.29.29 primary validate=no");
    Run(L"netsh interface ipv4 add dns name=" + n +
        L" 223.5.5.5 index=2 validate=no");
    Run(L"netsh interface ipv4 add dns name=" + n +
        L" 114.114.114.114 index=3 validate=no");
    Run(L"ipconfig /flushdns");
    // beta1.0.9: STRICT order per user — 119 primary, 223 second, 114
    // third. beta1.0.92: netsh set dns is asynchronous on some builds — the
    // immediate readback can still show the OLD primary (the field "DNS
    // still 223 primary" report). Retry the readback up to 3x, and RE-SET
    // the static order if the readback disagrees.
    if (log_) log_(L"DNS set: 119.29.29.29 (primary), 223.5.5.5, 114.114.114.114");
    for (int attempt = 0; attempt < 3; ++attempt) {
        std::string chk;
        RunCapture(L"netsh interface ipv4 show dnsservers name=" + n, chk);
        std::string txt = AnsiToUtf8(chk);
        if (txt.find("119.29.29.29") != std::string::npos &&
            txt.find("119.29.29.29") < txt.find("223.5.5.5")) {
            break;  // order verified
        }
        if (log_) log_(L"DNS verify: retrying (" + std::to_wstring(attempt + 1) + L")");
        Sleep(250);   // beta1.1.3: was 700; netsh readback settles in <200ms
        Run(L"netsh interface ipv4 set dns name=" + n +
            L" static 119.29.29.29 primary validate=no");
        Run(L"netsh interface ipv4 add dns name=" + n +
            L" 223.5.5.5 index=2 validate=no");
        Run(L"netsh interface ipv4 add dns name=" + n +
            L" 114.114.114.114 index=3 validate=no");
    }

    // verify (a drifted name makes every netsh call a silent no-op)
    std::string out;
    RunCapture(L"netsh interface ipv4 show dnsservers name=" + n, out);
    std::string txt = AnsiToUtf8(out);
    if (txt.find("223.5.5.5") == std::string::npos &&
        txt.find("119.29.29.29") == std::string::npos &&
        txt.find("114.114.114.114") == std::string::npos) {
        if (log_)
            log_(L"WARNING: no DNS active on the tunnel adapter - name "
                 L"resolution will fail (drifted connection name?)");
        return false;
    }
    return true;
}

bool TunnelManager::AddRoutes(const std::wstring& conn_name, std::wstring* error) {
    const DWORD index=TunnelIndex();
    auto fail=[&](const wchar_t* message){if(error)*error=message;CleanRoutes();return false;};
    if(!index)return fail(L"LinkHelm adapter GUID not found");
    std::vector<MIB_IPFORWARDROW> rows;
    if(!ReadRoutes(rows))return fail(L"IPv4 route table unavailable");
    const DWORD mask=inet_addr("128.0.0.0"), gateway=inet_addr(kTunGateway);
    // Reject concurrent split-default tunnels instead of reporting connected.
    for(auto& row:rows)if(row.dwForwardMask==mask && (row.dwForwardDest==0 || row.dwForwardDest==inet_addr("128.0.0.0")) && row.dwForwardIfIndex!=index)
        return fail(L"Another VPN owns a /1 route; disconnect it before connecting LinkHelm");
    // Preserve the actual phone route, not the first unrelated default gateway.
    IN_ADDR peer{}; MIB_IPFORWARDROW best{};
    if(InetPtonW(AF_INET,phone_ip_.c_str(),&peer)!=1 || GetBestRoute(peer.S_un.S_addr,0,&best)!=NO_ERROR || best.dwForwardIfIndex==index)
        return fail(L"No direct route to the phone");
    if(best.dwForwardMask==0 || best.dwForwardMask==mask){
        auto hop=IPv4Text(best.dwForwardNextHop);
        if(hop.empty()||best.dwForwardNextHop==0)return fail(L"Phone route cannot be pinned safely");
        std::wstring command=L"route add "+phone_ip_+L" mask 255.255.255.255 "+hop+L" metric 1 IF "+std::to_wstring(best.dwForwardIfIndex);
        if(Run(command)!=0)return fail(L"Phone return route failed");
        owned_routes_.push_back(L"route delete "+phone_ip_+L" mask 255.255.255.255 "+hop+L" IF "+std::to_wstring(best.dwForwardIfIndex));
    }
    // Remove only stale default routes on the exact LinkHelm adapter.
    for(auto& row:rows)if(row.dwForwardDest==0&&row.dwForwardMask==0&&row.dwForwardIfIndex==index&&row.dwForwardNextHop==gateway){
        if(DeleteIpForwardEntry(&row)!=NO_ERROR)return fail(L"Stale LinkHelm default route could not be removed");
    }
    for(const auto* dest:{L"0.0.0.0",L"128.0.0.0"}){
        const DWORD address=dest[0]==L'0'?0:inet_addr("128.0.0.0");
        bool exists=false;
        for(auto& row:rows)if(row.dwForwardDest==address&&row.dwForwardMask==mask&&row.dwForwardIfIndex==index){
            if(row.dwForwardNextHop!=gateway)return fail(L"Unexpected route on LinkHelm adapter");
            exists=true;
        }
        if(!exists){
            std::wstring command=std::wstring(L"route add ")+dest+L" mask 128.0.0.0 10.0.0.1 metric 1 IF "+std::to_wstring(index);
            if(Run(command)!=0)return fail(L"LinkHelm /1 route add failed");
        }
        // Existing rows on our stable adapter are LinkHelm's stale rows only.
        owned_routes_.push_back(std::wstring(L"route delete ")+dest+L" mask 128.0.0.0 10.0.0.1 IF "+std::to_wstring(index));
        bool verified=false;
        for(int attempt=0;attempt<4&&!verified;++attempt){
            if(!ReadRoutes(rows))return fail(L"Route readback failed");
            for(auto& row:rows)if(row.dwForwardDest==address&&row.dwForwardMask==mask){
                if(row.dwForwardIfIndex!=index)return fail(L"Concurrent VPN route detected");
                verified=true;
            }
            if(!verified)Sleep(150);
        }
        if(!verified)return fail(L"LinkHelm /1 route readback failed");
    }
    return true;
}

void TunnelManager::CleanRoutes(){
    for(auto it=owned_routes_.rbegin();it!=owned_routes_.rend();++it){
        if(Run(*it)!=0&&log_)log_(L"[tun] route cleanup not confirmed: "+*it);
    }
    owned_routes_.clear();
}

void TunnelManager::MonitorLoop() {
    WSADATA wsa;
    WSAStartup(MAKEWORD(2, 2), &wsa);
    while (monitoring_.load()) {
        // beta1.1.2: an interruptible wait. The old Sleep(5000) made Stop()
        // (and therefore app exit) block for up to 5s in monitor_.join().
        if (impl_->stop_evt &&
            WaitForSingleObject(impl_->stop_evt, 5000) == WAIT_OBJECT_0)
            break;
        if (!monitoring_.load()) break;
        if (engine_ && WaitForSingleObject(engine_, 0) == WAIT_OBJECT_0) {
            if (status_) status_(L"Status: engine exited unexpectedly");
            continue;
        }
        sockaddr_in addr{};
        addr.sin_family = AF_INET;
        addr.sin_port = htons((u_short)_wtoi(phone_port_.c_str()));
        inet_pton(AF_INET, Utf8(phone_ip_).c_str(), &addr.sin_addr);
        SOCKET s = socket(AF_INET, SOCK_STREAM, 0);
        u_long nb = 1;
        ioctlsocket(s, FIONBIO, &nb);
        connect(s, (sockaddr*)&addr, sizeof(addr));
        fd_set w;
        FD_ZERO(&w);
        FD_SET(s, &w);
        timeval tv{2, 0};
        bool ok = select(0, nullptr, &w, nullptr, &tv) > 0;
        if (ok) {
            // same SO_ERROR discipline as the precheck: writable != connected
            int soerr = 0;
            int len = sizeof(soerr);
            getsockopt(s, SOL_SOCKET, SO_ERROR, (char*)&soerr, &len);
            ok = (soerr == 0);
        }
        closesocket(s);
        if (status_) status_(ok ? L"Status: connected"
                                : L"Status: link flap, monitoring...");
    }
}

bool TunnelManager::Start(const TunnelConfig& cfg, std::wstring* error) {
    if (up_.load()) {
        if (error) *error = L"already connected";
        return false;
    }
    if (log_) log_(L"precheck phone SOCKS5 " + cfg.phone_ip + L":" +
                   std::to_wstring(cfg.phone_port) + L"…");
    if (!PrecheckSocks5(cfg, error)) return false;
    phone_ip_ = cfg.phone_ip;
    phone_port_ = std::to_wstring(cfg.phone_port);
    std::wstring cfgPath;
    if (!WriteEngineConfig(cfg, &cfgPath)) {
        if (error) *error = L"failed to write engine config";
        return false;
    }
    if (log_) log_(L"starting lwIP engine (Job Object managed)...");
    if (!LaunchEngine(cfgPath, error)) return false;
    // From here on we have touched the system: the engine owns a wintun
    // adapter and the route table may be modified. Stop() must clean it up.
    touched_.store(true);
    stopped_.store(false);
    if (impl_->stop_evt) ResetEvent(impl_->stop_evt);
    if (log_) log_(L"waiting for the TUN adapter...");
    if (!WaitAdapter(15, &conn_name_)) {
        if (error) *error = L"TUN adapter did not appear (engine may have exited)";
        if (log_) DumpEngineLogTail(log_);
        Stop();
        return false;
    }
    if (!ConfigureAdapter(conn_name_)) {
        if(error)*error=L"LinkHelm adapter configuration failed";
        Stop();return false;
    }
    if (log_) log_(L"adapter " + conn_name_ + L" configured; adding /1 routes...");
    if (!AddRoutes(conn_name_, error)) {
        Stop();
        return false;
    }
    up_.store(true);
    monitoring_.store(true);
    monitor_ = std::thread(&TunnelManager::MonitorLoop, this);
    if (log_) log_(L"tunnel established.");
    return true;
}

void TunnelManager::Stop() {
    // beta1.1.2: idempotent. A failed connect used to run the FULL cleanup
    // here (Start's failure path), then AGAIN in ~TunnelManager via
    // tun.reset(). Each pass spawned 4+ child processes and logged
    // "disconnected; routes cleaned." -- that is the repeated line in the
    // screenshots and a big part of the "slow / laggy" feel.
    if (stopped_.exchange(true)) return;
    monitoring_.store(false);
    up_.store(false);
    if (impl_->stop_evt) SetEvent(impl_->stop_evt);  // wake monitor instantly
    if (monitor_.joinable()) monitor_.join();
    if(touched_.load())CleanRoutes();
    if (engine_) {
        if (impl_->job) TerminateJobObject(impl_->job, 0);
        CloseHandle(engine_);
        engine_ = nullptr;
        engine_pid_ = 0;
    }
    if (!touched_.exchange(false)) return;  // precheck-only failure: nothing to undo
    Run(L"netsh interface set interface " + Q(kAdapterName) + L" disable");
    if (log_) log_(L"disconnected; routes cleaned.");
}

}  // namespace linkhelm
