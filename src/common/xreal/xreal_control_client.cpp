// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

#include <algorithm>
#include <chrono>
#include <cstring>
#include <limits>
#include <vector>
#include "common/logging/log.h"
#include "common/xreal/xreal_control_client.h"
#include "common/xreal/xreal_protocol.h"

#ifdef _WIN32
// clang-format off
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <setupapi.h>
// clang-format on
#else
#include <cerrno>
#include <arpa/inet.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>
#endif

#if defined(__linux__) && !defined(ANDROID)
#include <filesystem>
#include <fstream>
#include <string>
#endif

namespace Common::Xreal {

namespace {

#ifdef _WIN32
using SocketHandle = SOCKET;
constexpr SocketHandle INVALID_SOCK = INVALID_SOCKET;

void CloseSocket(SocketHandle sock) {
    if (sock != INVALID_SOCK) {
        closesocket(sock);
    }
}

bool SetNonBlocking(SocketHandle sock, bool non_blocking) {
    u_long mode = non_blocking ? 1UL : 0UL;
    return ioctlsocket(sock, FIONBIO, &mode) == 0;
}

bool IsConnectInProgress() {
    const int err = WSAGetLastError();
    return err == WSAEWOULDBLOCK || err == WSAEINPROGRESS;
}

struct WinsockGuard {
    bool ok = false;
    WinsockGuard() {
        WSADATA data{};
        ok = (WSAStartup(MAKEWORD(2, 2), &data) == 0);
    }
    ~WinsockGuard() {
        if (ok) {
            WSACleanup();
        }
    }
};
#else
using SocketHandle = int;
constexpr SocketHandle INVALID_SOCK = -1;

void CloseSocket(SocketHandle sock) {
    if (sock != INVALID_SOCK) {
        ::close(sock);
    }
}

bool SetNonBlocking(SocketHandle sock, bool non_blocking) {
    const int flags = ::fcntl(sock, F_GETFL, 0);
    if (flags < 0) {
        return false;
    }
    const int next = non_blocking ? (flags | O_NONBLOCK) : (flags & ~O_NONBLOCK);
    return ::fcntl(sock, F_SETFL, next) == 0;
}

bool IsConnectInProgress() {
    return errno == EINPROGRESS || errno == EWOULDBLOCK;
}

struct WinsockGuard {
    bool ok = true;
};
#endif

bool WaitSocket(SocketHandle sock, bool wait_write, int timeout_ms) {
#ifdef _WIN32
    fd_set rw_set;
    FD_ZERO(&rw_set);
    FD_SET(sock, &rw_set);
    fd_set err_set;
    FD_ZERO(&err_set);
    FD_SET(sock, &err_set);
    timeval tv{};
    tv.tv_sec = timeout_ms / 1000;
    tv.tv_usec = (timeout_ms % 1000) * 1000;
    const int rc = ::select(0, wait_write ? nullptr : &rw_set, wait_write ? &rw_set : nullptr,
                            wait_write ? &err_set : nullptr, &tv);
    return rc > 0;
#else
    pollfd pfd{};
    pfd.fd = sock;
    pfd.events = wait_write ? POLLOUT : POLLIN;
    const int rc = ::poll(&pfd, 1, timeout_ms);
    return rc > 0 && ((pfd.revents & (wait_write ? (POLLOUT | POLLERR | POLLHUP)
                                                 : (POLLIN | POLLHUP | POLLERR))) != 0);
#endif
}

SocketHandle ConnectWithTimeout(const char* host, u16 port, int timeout_ms,
                                const std::atomic<bool>& stop_requested) {
    SocketHandle sock = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (sock == INVALID_SOCK) {
        return INVALID_SOCK;
    }

    if (!SetNonBlocking(sock, true)) {
        CloseSocket(sock);
        return INVALID_SOCK;
    }

    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(port);
    if (::inet_pton(AF_INET, host, &addr.sin_addr) != 1) {
        CloseSocket(sock);
        return INVALID_SOCK;
    }

    const int rc = ::connect(sock, reinterpret_cast<const sockaddr*>(&addr), sizeof(addr));
    if (rc != 0) {
        if (!IsConnectInProgress()) {
            CloseSocket(sock);
            return INVALID_SOCK;
        }
        int remaining = timeout_ms;
        bool ready = false;
        while (remaining > 0 && !stop_requested.load()) {
            const int slice = std::min(remaining, 100);
            if (WaitSocket(sock, true, slice)) {
                ready = true;
                break;
            }
            remaining -= slice;
        }
        if (!ready || stop_requested.load()) {
            CloseSocket(sock);
            return INVALID_SOCK;
        }
        int sock_err = 0;
        socklen_t err_len = sizeof(sock_err);
        if (::getsockopt(sock, SOL_SOCKET, SO_ERROR, reinterpret_cast<char*>(&sock_err),
                         &err_len) != 0 ||
            sock_err != 0) {
            CloseSocket(sock);
            return INVALID_SOCK;
        }
    }

    return sock;
}

bool SendAll(SocketHandle sock, const std::vector<u8>& bytes) {
    std::size_t sent = 0;
    while (sent < bytes.size()) {
        const auto chunk = static_cast<int>(std::min<std::size_t>(bytes.size() - sent, 65536U));
#ifdef _WIN32
        const int rc = ::send(sock, reinterpret_cast<const char*>(bytes.data() + sent), chunk, 0);
        if (rc == SOCKET_ERROR) {
            if (WSAGetLastError() == WSAEWOULDBLOCK && WaitSocket(sock, true, 300)) {
                continue;
            }
            return false;
        }
#else
        const ssize_t rc =
            ::send(sock, bytes.data() + sent, static_cast<std::size_t>(chunk), MSG_NOSIGNAL);
        if (rc < 0) {
            if ((errno == EAGAIN || errno == EWOULDBLOCK) && WaitSocket(sock, true, 300)) {
                continue;
            }
            return false;
        }
#endif
        if (rc == 0) {
            return false;
        }
        sent += static_cast<std::size_t>(rc);
    }
    return true;
}

u32 ClampReplyValueToU32(u64 value) {
    if (value == 0) {
        return 0;
    }
    return static_cast<u32>(std::min<u64>(value, std::numeric_limits<u32>::max()));
}

#ifdef _WIN32
bool ParseHexU16(const std::wstring& s, std::size_t pos, u16& out) {
    if (pos + 4 > s.size()) {
        return false;
    }
    u16 value = 0;
    for (std::size_t i = 0; i < 4; ++i) {
        const wchar_t ch = s[pos + i];
        u16 nibble = 0;
        if (ch >= L'0' && ch <= L'9') {
            nibble = static_cast<u16>(ch - L'0');
        } else if (ch >= L'A' && ch <= L'F') {
            nibble = static_cast<u16>(ch - L'A' + 10);
        } else if (ch >= L'a' && ch <= L'f') {
            nibble = static_cast<u16>(ch - L'a' + 10);
        } else {
            return false;
        }
        value = static_cast<u16>((value << 4) | nibble);
    }
    out = value;
    return true;
}
#endif

} // namespace

bool DetectXrealUsbDevice() {
#if defined(__linux__) && !defined(ANDROID)
    std::error_code ec;
    const std::filesystem::path usb_root("/sys/bus/usb/devices");
    if (!std::filesystem::exists(usb_root, ec)) {
        return false;
    }
    for (const auto& entry : std::filesystem::directory_iterator(usb_root, ec)) {
        if (ec) {
            break;
        }
        const auto vid_path = entry.path() / "idVendor";
        const auto pid_path = entry.path() / "idProduct";
        std::ifstream vid_file(vid_path);
        std::ifstream pid_file(pid_path);
        if (!vid_file.is_open() || !pid_file.is_open()) {
            continue;
        }
        std::string vid_str;
        std::string pid_str;
        vid_file >> vid_str;
        pid_file >> pid_str;
        try {
            const auto vid = static_cast<u16>(std::stoul(vid_str, nullptr, 16));
            const auto pid = static_cast<u16>(std::stoul(pid_str, nullptr, 16));
            if (IsXrealUsbDevice(vid, pid)) {
                return true;
            }
        } catch (...) {
            continue;
        }
    }
#elif defined(_WIN32)
    HDEVINFO dev_info =
        SetupDiGetClassDevsW(nullptr, L"USB", nullptr, DIGCF_PRESENT | DIGCF_ALLCLASSES);
    if (dev_info == INVALID_HANDLE_VALUE) {
        return false;
    }
    bool found = false;
    SP_DEVINFO_DATA dev_data{};
    dev_data.cbSize = sizeof(dev_data);
    wchar_t instance_id[512]{};
    for (DWORD i = 0; SetupDiEnumDeviceInfo(dev_info, i, &dev_data); ++i) {
        if (!SetupDiGetDeviceInstanceIdW(dev_info, &dev_data, instance_id, 512, nullptr)) {
            continue;
        }
        const std::wstring id(instance_id);
        const std::size_t vid_pos = id.find(L"VID_");
        const std::size_t pid_pos = id.find(L"PID_");
        if (vid_pos == std::wstring::npos || pid_pos == std::wstring::npos) {
            continue;
        }
        u16 vid = 0;
        u16 pid = 0;
        if (ParseHexU16(id, vid_pos + 4, vid) && ParseHexU16(id, pid_pos + 4, pid) &&
            IsXrealUsbDevice(vid, pid)) {
            found = true;
            break;
        }
    }
    SetupDiDestroyDeviceInfoList(dev_info);
    return found;
#endif
    return false;
}

ControlClient::ControlClient() {
    control_hosts.assign(CONTROL_HOSTS.begin(), CONTROL_HOSTS.end());
    control_port = CONTROL_PORT;
}

ControlClient::~ControlClient() {
    Stop();
}

void ControlClient::SetEndpoints(std::vector<std::string> hosts, u16 port) {
    std::scoped_lock lock(mutex);
    control_hosts = std::move(hosts);
    control_port = port;
}

void ControlClient::SetProbePredicate(ProbePredicate predicate) {
    std::scoped_lock lock(mutex);
    should_probe = std::move(predicate);
}

void ControlClient::Start(SnapshotCallback callback) {
    Stop();
    {
        std::scoped_lock lock(mutex);
        on_snapshot = std::move(callback);
        snapshot = ControlSnapshot{};
    }
    stop_requested.store(false);
    poll_requested.store(false);
    running.store(true);
    worker = std::thread(&ControlClient::RunLoop, this);
}

void ControlClient::Stop() {
    if (!running.exchange(false)) {
        return;
    }
    stop_requested.store(true);
    wake_cv.notify_all();
    if (worker.joinable()) {
        worker.join();
    }
    std::scoped_lock lock(mutex);
    on_snapshot = nullptr;
}

void ControlClient::RequestImmediatePoll() {
    poll_requested.store(true);
    wake_cv.notify_all();
}

ControlSnapshot ControlClient::CurrentSnapshot() const {
    std::scoped_lock lock(mutex);
    return snapshot;
}

void ControlClient::PublishIfChanged(const ControlSnapshot& next) {
    SnapshotCallback callback_copy;
    {
        std::scoped_lock lock(mutex);
        if (snapshot == next) {
            return;
        }
        snapshot = next;
        callback_copy = on_snapshot;
    }
    if (callback_copy) {
        callback_copy(next);
    }
}

void ControlClient::RunLoop() {
    WinsockGuard winsock;
    if (!winsock.ok) {
        return;
    }

    constexpr auto RECONNECT_INTERVAL = std::chrono::milliseconds(1500);
    constexpr auto POLL_INTERVAL = std::chrono::milliseconds(1500);
    constexpr auto EVENT_DEBOUNCE = std::chrono::milliseconds(300);
    constexpr auto INITIAL_SETTLE = std::chrono::milliseconds(350);
    constexpr auto DEAD_LINK_TIMEOUT = std::chrono::milliseconds(4500);
    constexpr int CONNECT_TIMEOUT_MS = 600;
    constexpr int READ_POLL_MS = 100;

    u32 tx_counter = 0;

    while (!stop_requested.load()) {
        ProbePredicate predicate_copy;
        std::vector<std::string> hosts_copy;
        u16 port_copy = CONTROL_PORT;
        {
            std::scoped_lock lock(mutex);
            predicate_copy = should_probe;
            hosts_copy = control_hosts;
            port_copy = control_port;
        }

        if (predicate_copy && !predicate_copy()) {
            PublishIfChanged(ControlSnapshot{});
            std::unique_lock lock(mutex);
            wake_cv.wait_for(lock, RECONNECT_INTERVAL, [this] {
                return stop_requested.load() || poll_requested.exchange(false);
            });
            continue;
        }

        SocketHandle sock = INVALID_SOCK;
        for (const auto& host : hosts_copy) {
            if (stop_requested.load()) {
                break;
            }
            sock = ConnectWithTimeout(host.c_str(), port_copy, CONNECT_TIMEOUT_MS, stop_requested);
            if (sock != INVALID_SOCK) {
                LOG_INFO(Frontend, "XREAL control channel connected to {}:{}", host, port_copy);
                break;
            }
        }

        if (sock == INVALID_SOCK) {
            PublishIfChanged(ControlSnapshot{});
            std::unique_lock lock(mutex);
            wake_cv.wait_for(lock, RECONNECT_INTERVAL, [this] {
                return stop_requested.load() || poll_requested.exchange(false);
            });
            continue;
        }

        ControlSnapshot local;
        local.link_active = true;
        bool initial_published = false;
        const auto connected_at = std::chrono::steady_clock::now();
        auto last_rx_at = connected_at;

        ControlFramer framer;
        auto next_poll_at = connected_at;
        bool link_ok = true;

        auto send_queries = [&]() -> bool {
            return SendAll(sock, BuildRpcGetRequest(MAGIC_STEREO_GET, tx_counter++)) &&
                   SendAll(sock, BuildRpcGetRequest(MAGIC_ULTRAWIDE_GET, tx_counter++)) &&
                   SendAll(sock, BuildRpcGetRequest(MAGIC_EDID_GET, tx_counter++));
        };

        std::vector<u8> recv_buf(4096);

        while (!stop_requested.load() && link_ok) {
            const auto now = std::chrono::steady_clock::now();
            if (poll_requested.exchange(false) || now >= next_poll_at) {
                if (!send_queries()) {
                    link_ok = false;
                    break;
                }
                next_poll_at = now + POLL_INTERVAL;
            }

            if (!initial_published && (now - connected_at) >= INITIAL_SETTLE) {
                initial_published = true;
                PublishIfChanged(local);
            }

            if ((now - last_rx_at) >= DEAD_LINK_TIMEOUT) {
                LOG_WARNING(Frontend, "XREAL control channel timed out waiting for replies");
                link_ok = false;
                break;
            }

            if (!WaitSocket(sock, false, READ_POLL_MS)) {
                continue;
            }

#ifdef _WIN32
            const int n = ::recv(sock, reinterpret_cast<char*>(recv_buf.data()),
                                 static_cast<int>(recv_buf.size()), 0);
            if (n == SOCKET_ERROR) {
                if (WSAGetLastError() == WSAEWOULDBLOCK) {
                    continue;
                }
                link_ok = false;
                break;
            }
#else
            const ssize_t n = ::recv(sock, recv_buf.data(), recv_buf.size(), 0);
            if (n < 0) {
                if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) {
                    continue;
                }
                link_ok = false;
                break;
            }
#endif
            if (n == 0) {
                link_ok = false;
                break;
            }

            const auto frames = framer.Feed(recv_buf.data(), static_cast<std::size_t>(n));
            if (framer.DroppedBytes() > 0) {
                LOG_WARNING(Frontend, "XREAL control channel framing desync; reconnecting");
                link_ok = false;
                break;
            }
            if (!frames.empty()) {
                last_rx_at = std::chrono::steady_clock::now();
            }

            bool batch_updated = false;
            for (const auto& frame : frames) {
                if (frame.magic == MAGIC_DP_WORKING_STATE || frame.magic == MAGIC_ACTION_EVENT ||
                    frame.magic == MAGIC_KEY_STATE_CHANGE) {
                    const auto sooner = std::chrono::steady_clock::now() + EVENT_DEBOUNCE;
                    if (sooner < next_poll_at) {
                        next_poll_at = sooner;
                    }
                    continue;
                }

                if (frame.magic == MAGIC_STEREO_GET || frame.magic == MAGIC_ULTRAWIDE_GET ||
                    frame.magic == MAGIC_EDID_GET) {
                    const auto reply = ParseRpcNumericReply(frame);
                    if (!reply.has_value() || !reply->is_reply || reply->result != 0) {
                        continue;
                    }
                    const u32 val = ClampReplyValueToU32(reply->value);
                    if (frame.magic == MAGIC_STEREO_GET) {
                        local.stereo_state = val;
                        batch_updated = true;
                    } else if (frame.magic == MAGIC_ULTRAWIDE_GET) {
                        local.ultrawide_state = val;
                        batch_updated = true;
                    } else if (frame.magic == MAGIC_EDID_GET) {
                        local.edid_mode = val;
                        batch_updated = true;
                    }
                }
            }

            if (batch_updated && (initial_published || (local.stereo_state.has_value() &&
                                                        local.ultrawide_state.has_value()))) {
                initial_published = true;
                PublishIfChanged(local);
            }
        }

        CloseSocket(sock);
        LOG_INFO(Frontend, "XREAL control channel disconnected");
        PublishIfChanged(ControlSnapshot{});
    }
}

} // namespace Common::Xreal
