// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <mutex>
#include <thread>
#include <catch2/catch_test_macros.hpp>
#include "common/xreal/xreal_control_client.h"
#include "common/xreal/xreal_mode.h"
#include "common/xreal/xreal_protocol.h"

#ifndef _WIN32
#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <unistd.h>
#endif

namespace Common::Xreal {

namespace {

Observation MakeObs(bool connected, u32 width, u32 height, std::optional<u32> stereo = std::nullopt,
                    std::optional<u32> ultrawide = std::nullopt,
                    std::optional<u32> edid = std::nullopt) {
    Observation obs;
    obs.xreal_connected = connected;
    obs.display_width = width;
    obs.display_height = height;
    obs.stereo_state = stereo;
    obs.ultrawide_state = ultrawide;
    obs.edid_mode = edid;
    return obs;
}

} // namespace

TEST_CASE("XrealProtocol USB and display identification", "[common][xreal]") {
    REQUIRE(IsXrealUsbDevice(USB_VENDOR_ID, PID_ONE_PRO_PLUS));
    REQUIRE(IsXrealOneFamilyUsbDevice(USB_VENDOR_ID, PID_ONE_PRO_PLUS));
    REQUIRE(IsXrealOneFamilyUsbDevice(USB_VENDOR_ID, PID_ONE_PRO));
    REQUIRE(IsXrealOneFamilyUsbDevice(USB_VENDOR_ID, PID_ONE));
    REQUIRE(IsXrealOneFamilyUsbDevice(USB_VENDOR_ID, PID_ONE_S));
    REQUIRE(IsXrealOneFamilyUsbDevice(USB_VENDOR_ID, PID_AURA));
    REQUIRE(IsXrealUsbDevice(USB_VENDOR_ID, PID_AIR_2_PRO));
    REQUIRE_FALSE(IsXrealOneFamilyUsbDevice(USB_VENDOR_ID, PID_AIR_2_PRO));
    REQUIRE_FALSE(IsXrealUsbDevice(0x1234, PID_ONE_PRO_PLUS));
    REQUIRE(XrealModelName(PID_ONE_PRO_PLUS) == "XREAL One Pro+");

    REQUIRE(IsXrealDisplayName("XREAL One Pro+"));
    REQUIRE(IsXrealDisplayName("xreal one pro"));
    REQUIRE(IsXrealDisplayName("Nreal Air"));
    REQUIRE(IsXrealDisplayName("XRL-0444"));
    REQUIRE(IsXrealDisplayName("NRL"));
    REQUIRE_FALSE(IsXrealDisplayName(""));
    REQUIRE_FALSE(IsXrealDisplayName("HDMI Screen"));
    REQUIRE_FALSE(IsXrealDisplayName("Samsung OLED"));
    REQUIRE_FALSE(IsXrealDisplayName("curl-display"));
}

TEST_CASE("XrealProtocol RPC framing, txid wrap, and proto3 validation", "[common][xreal]") {
    // txid never wraps to 0 (always in [1, 0x7FFFFFFF] with MSB set).
    REQUIRE(MakeRequestTxId(0) == 0x80000001U);
    REQUIRE(MakeRequestTxId(0x7FFFFFFEU) == 0xFFFFFFFFU);
    REQUIRE(MakeRequestTxId(0x7FFFFFFFU) == 0x80000001U);

    const auto req = BuildRpcGetRequest(MAGIC_STEREO_GET, 0);
    const std::vector<u8> expected{
        0x28, 0x21,             // magic 10273 (STEREO_GET)
        0x00, 0x00, 0x00, 0x06, // payload length = 6
        0x80, 0x00, 0x00, 0x01, // txid = 1 | MSB
        0x1A, 0x00,             // field 3, empty length-delimited message
    };
    REQUIRE(req == expected);

    // Build two back-to-back replies:
    // 1) STEREO_GET reply with proto3 omitted-zero fields (2D: result=0, value=0): 22 00
    // 2) STEREO_GET reply with value=1 (3D SBS): 22 02 10 01
    const std::vector<u8> stream{
        0x28, 0x21, 0x00, 0x00, 0x00, 0x06, 0x00, 0x00, 0x00, 0x01, 0x22, 0x00, 0x28,
        0x21, 0x00, 0x00, 0x00, 0x08, 0x00, 0x00, 0x00, 0x02, 0x22, 0x02, 0x10, 0x01,
    };

    ControlFramer framer;
    REQUIRE(framer.Feed(stream.data(), 5).empty());
    const auto first_batch = framer.Feed(stream.data() + 5, 10);
    REQUIRE(first_batch.size() == 1);
    const auto reply_2d = ParseRpcNumericReply(first_batch[0]);
    REQUIRE(reply_2d.has_value());
    REQUIRE(reply_2d->is_reply);
    REQUIRE(reply_2d->tx_id == 1);
    REQUIRE(reply_2d->result == 0);
    REQUIRE(reply_2d->value == 0);

    const auto second_batch = framer.Feed(stream.data() + 15, stream.size() - 15);
    REQUIRE(second_batch.size() == 1);
    const auto reply_3d = ParseRpcNumericReply(second_batch[0]);
    REQUIRE(reply_3d.has_value());
    REQUIRE(reply_3d->is_reply);
    REQUIRE(reply_3d->tx_id == 2);
    REQUIRE(reply_3d->result == 0);
    REQUIRE(reply_3d->value == 1);

    // Request frame (MSB=1) parses with is_reply == false.
    ControlFrame req_frame;
    req_frame.magic = MAGIC_STEREO_GET;
    req_frame.body = {0x80, 0x00, 0x00, 0x01, 0x22, 0x00};
    const auto parsed_req = ParseRpcNumericReply(req_frame);
    REQUIRE(parsed_req.has_value());
    REQUIRE_FALSE(parsed_req->is_reply);

    // Rejected command reply (status = 10001 = 0x2711 -> varint 91 4E).
    ControlFrame rejected;
    rejected.magic = MAGIC_EDID_GET;
    rejected.body = {0x00, 0x00, 0x00, 0x03, 0x22, 0x03, 0x08, 0x91, 0x4E};
    const auto parsed_rejected = ParseRpcNumericReply(rejected);
    REQUIRE(parsed_rejected.has_value());
    REQUIRE(parsed_rejected->result == 10001);

    // Malformed protobufs are rejected cleanly.
    ControlFrame truncated_varint{MAGIC_STEREO_GET, {0x00, 0x00, 0x00, 0x01, 0x22, 0x80}};
    REQUIRE_FALSE(ParseRpcNumericReply(truncated_varint).has_value());

    ControlFrame unknown_wire_type{MAGIC_STEREO_GET, {0x00, 0x00, 0x00, 0x01, 0x23}};
    REQUIRE_FALSE(ParseRpcNumericReply(unknown_wire_type).has_value());

    // 10-byte overflowing varint (10th byte = 0x02 > 0x01) is rejected.
    ControlFrame overflow_varint{MAGIC_STEREO_GET,
                                 {0x00, 0x00, 0x00, 0x01, 0x22, 0x0B, 0x10, 0x80, 0x80, 0x80, 0x80,
                                  0x80, 0x80, 0x80, 0x80, 0x80, 0x02}};
    REQUIRE_FALSE(ParseRpcNumericReply(overflow_varint).has_value());

    // Field number > 29-bit max is rejected.
    ControlFrame huge_field{
        MAGIC_STEREO_GET, {0x00, 0x00, 0x00, 0x01, 0x22, 0x06, 0x80, 0x80, 0x80, 0x80, 0x10, 0x01}};
    REQUIRE_FALSE(ParseRpcNumericReply(huge_field).has_value());

    // Oversized frame body is dropped safely and Reset clears dropped counter.
    const std::vector<u8> bogus{0x28, 0x21, 0x7F, 0xFF, 0xFF, 0xFF};
    REQUIRE(framer.Feed(bogus.data(), bogus.size()).empty());
    REQUIRE(framer.DroppedBytes() == bogus.size());
    framer.Reset();
    REQUIRE(framer.DroppedBytes() == 0);
}

TEST_CASE("XrealMode resolution covers 2D, Ultrawide, Half-SBS, Full-SBS, HiDPI, and fallback",
          "[common][xreal]") {
    REQUIRE(ResolveDisplayMode(Observation{}) == DisplayMode::Disconnected);

    // Scaled HiDPI Full-SBS resolutions (e.g. Windows 125% Floor DPR -> 3072x864, 150% -> 2560x720)
    // still classify as Full-SBS while 1920x1080 remains Half-SBS.
    REQUIRE(IsFullSbsResolution(3840, 1080));
    REQUIRE(IsFullSbsResolution(3840, 1200));
    REQUIRE(IsFullSbsResolution(3072, 864));
    REQUIRE(IsFullSbsResolution(2560, 720));
    REQUIRE_FALSE(IsFullSbsResolution(1920, 1080));
    REQUIRE_FALSE(IsFullSbsResolution(1920, 1200));

    // Control link active: stereo=0 is always Flat (including 3840x1080 2D Ultrawide).
    REQUIRE(ResolveDisplayMode(MakeObs(true, 1920, 1080, 0)) == DisplayMode::Flat);
    REQUIRE(ResolveDisplayMode(MakeObs(true, 3840, 1080, 0, 1)) == DisplayMode::Flat);

    // Control link active: stereo!=0 disambiguates Half-SBS (1920x1080) vs Full-SBS (3840x1080).
    REQUIRE(ResolveDisplayMode(MakeObs(true, 1920, 1080, 1)) == DisplayMode::HalfSbs);
    REQUIRE(ResolveDisplayMode(MakeObs(true, 3840, 1080, 1)) == DisplayMode::FullSbs);
    REQUIRE(ResolveDisplayMode(MakeObs(true, 3072, 864, 1)) == DisplayMode::FullSbs);

    // Control link unavailable fallback: 3840x1080 -> Full-SBS unless ultrawide=1; 1920x1080 ->
    // Flat.
    REQUIRE(ResolveDisplayMode(MakeObs(true, 3840, 1080)) == DisplayMode::FullSbs);
    REQUIRE(ResolveDisplayMode(MakeObs(true, 3840, 1080, std::nullopt, 1)) == DisplayMode::Flat);
    REQUIRE(ResolveDisplayMode(MakeObs(true, 1920, 1080)) == DisplayMode::Flat);
}

TEST_CASE("XrealStateTracker handles plug-in, Half-SBS, Full-SBS, Flat, disconnect, and depth",
          "[common][xreal]") {
    StateTracker tracker(0); // defaults to 50%
    REQUIRE(tracker.LastNonZeroDepth() == DEFAULT_AUTO_3D_DEPTH);

    // 1. Plug in in 2D flat mode -> route to glasses in Flat mode, depth left untouched.
    const auto t1 =
        tracker.Update(MakeObs(true, 1920, 1080, 0), Settings::StereoRenderOption::Off, 0);
    REQUIRE(t1.changed);
    REQUIRE(t1.route_to_glasses);
    REQUIRE_FALSE(t1.route_to_primary);
    REQUIRE(t1.mode == DisplayMode::Flat);
    REQUIRE(t1.target_stereo == Settings::StereoRenderOption::Off);
    REQUIRE_FALSE(t1.target_factor_3d.has_value());

    // 2. Switch to Half-SBS while depth is 0 -> SideBySide + restore default 50% depth.
    const auto t2 =
        tracker.Update(MakeObs(true, 1920, 1080, 1), Settings::StereoRenderOption::Off, 0);
    REQUIRE(t2.changed);
    REQUIRE_FALSE(t2.route_to_glasses);
    REQUIRE(t2.update_stereo);
    REQUIRE(t2.mode == DisplayMode::HalfSbs);
    REQUIRE(t2.target_stereo == Settings::StereoRenderOption::SideBySide);
    REQUIRE(t2.target_factor_3d == 50U);

    // 3. User raises depth to 75% and switches to Full-SBS -> SideBySideFull, keeps 75%.
    const auto t3 =
        tracker.Update(MakeObs(true, 3840, 1080, 1), Settings::StereoRenderOption::SideBySide, 75);
    REQUIRE(t3.changed);
    REQUIRE(t3.mode == DisplayMode::FullSbs);
    REQUIRE(t3.target_stereo == Settings::StereoRenderOption::SideBySideFull);
    REQUIRE_FALSE(t3.target_factor_3d.has_value());
    REQUIRE(tracker.LastNonZeroDepth() == 75U);

    // 4. Switch out of 3D mode -> Flat (Off), depth stays unchanged.
    const auto t4 = tracker.Update(MakeObs(true, 1920, 1080, 0),
                                   Settings::StereoRenderOption::SideBySideFull, 75);
    REQUIRE(t4.changed);
    REQUIRE(t4.mode == DisplayMode::Flat);
    REQUIRE(t4.target_stereo == Settings::StereoRenderOption::Off);
    REQUIRE_FALSE(t4.target_factor_3d.has_value());

    // 4b. Re-enter Half-SBS after depth was set to 0 -> restores remembered 75%.
    const auto t4b =
        tracker.Update(MakeObs(true, 1920, 1080, 1), Settings::StereoRenderOption::Off, 0);
    REQUIRE(t4b.changed);
    REQUIRE(t4b.mode == DisplayMode::HalfSbs);
    REQUIRE(t4b.target_factor_3d == 75U);

    // 5. Disconnect glasses -> route back to primary monitor in Flat mode, depth preserved.
    const auto t5 = tracker.Update(Observation{}, Settings::StereoRenderOption::SideBySide, 75);
    REQUIRE(t5.changed);
    REQUIRE(t5.route_to_primary);
    REQUIRE_FALSE(t5.route_to_glasses);
    REQUIRE(t5.mode == DisplayMode::Disconnected);
    REQUIRE(t5.target_stereo == Settings::StereoRenderOption::Off);
    REQUIRE_FALSE(t5.target_factor_3d.has_value());
}

#ifndef _WIN32
TEST_CASE("XrealControlClient loopback receives stereo, ultrawide, and DP transition updates",
          "[common][xreal]") {
    const int server_fd = ::socket(AF_INET, SOCK_STREAM, 0);
    REQUIRE(server_fd >= 0);

    int opt = 1;
    ::setsockopt(server_fd, SOL_SOCKET, SO_REUSEADDR, &opt, sizeof(opt));

    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = 0;
    REQUIRE(::bind(server_fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) == 0);
    REQUIRE(::listen(server_fd, 2) == 0);

    socklen_t len = sizeof(addr);
    REQUIRE(::getsockname(server_fd, reinterpret_cast<sockaddr*>(&addr), &len) == 0);
    const u16 port = ntohs(addr.sin_port);

    std::atomic<int> stereo_value{0};
    std::atomic<int> ultrawide_value{1};
    std::atomic<bool> send_dp_event{false};
    std::atomic<bool> server_stop{false};
    std::atomic<int> accepted_client_fd{-1};

    std::thread server([&]() {
        const int client_fd = ::accept(server_fd, nullptr, nullptr);
        if (client_fd < 0) {
            return;
        }
        accepted_client_fd.store(client_fd);
        ControlFramer req_framer;
        u8 buf[512];
        while (!server_stop.load()) {
            const ssize_t n = ::recv(client_fd, buf, sizeof(buf), 0);
            if (n <= 0) {
                break;
            }
            for (const auto& frame : req_framer.Feed(buf, static_cast<std::size_t>(n))) {
                if (frame.body.size() < 4) {
                    continue;
                }
                const u32 tx =
                    ((static_cast<u32>(frame.body[0]) << 24) |
                     (static_cast<u32>(frame.body[1]) << 16) |
                     (static_cast<u32>(frame.body[2]) << 8) | static_cast<u32>(frame.body[3])) &
                    0x7FFFFFFFU;
                int val = 0;
                if (frame.magic == MAGIC_STEREO_GET) {
                    val = stereo_value.load();
                } else if (frame.magic == MAGIC_ULTRAWIDE_GET) {
                    val = ultrawide_value.load();
                } else if (frame.magic == MAGIC_EDID_GET) {
                    val = 5;
                }
                std::vector<u8> pb;
                if (val == 0) {
                    pb = {0x22, 0x00};
                } else {
                    pb = {0x22, 0x02, 0x10, static_cast<u8>(val)};
                }
                const u32 body_len = static_cast<u32>(4 + pb.size());
                std::vector<u8> resp{
                    static_cast<u8>(frame.magic >> 8),
                    static_cast<u8>(frame.magic & 0xFF),
                    static_cast<u8>(body_len >> 24),
                    static_cast<u8>((body_len >> 16) & 0xFF),
                    static_cast<u8>((body_len >> 8) & 0xFF),
                    static_cast<u8>(body_len & 0xFF),
                    static_cast<u8>(tx >> 24),
                    static_cast<u8>((tx >> 16) & 0xFF),
                    static_cast<u8>((tx >> 8) & 0xFF),
                    static_cast<u8>(tx & 0xFF),
                };
                resp.insert(resp.end(), pb.begin(), pb.end());
                (void)::send(client_fd, resp.data(), resp.size(), MSG_NOSIGNAL);
            }
            if (send_dp_event.exchange(false)) {
                const std::vector<u8> dp_ev{0x27, 0x66, 0x00, 0x00, 0x00, 0x02, 0x18, 0x02};
                (void)::send(client_fd, dp_ev.data(), dp_ev.size(), MSG_NOSIGNAL);
            }
        }
        accepted_client_fd.store(-1);
        ::close(client_fd);
    });

    struct ServerGuard {
        std::atomic<bool>& stop;
        std::atomic<int>& client_fd;
        int server_fd;
        std::thread& thread;
        ~ServerGuard() {
            stop.store(true);
            const int cfd = client_fd.load();
            if (cfd >= 0) {
                ::shutdown(cfd, SHUT_RDWR);
            }
            ::shutdown(server_fd, SHUT_RDWR);
            ::close(server_fd);
            if (thread.joinable()) {
                thread.join();
            }
        }
    } guard{server_stop, accepted_client_fd, server_fd, server};

    std::mutex cv_m;
    std::condition_variable cv;
    ControlSnapshot latest;
    bool got_initial_without_false_3d = false;

    ControlClient client;
    client.SetEndpoints({"127.0.0.1"}, port);
    client.Start([&](const ControlSnapshot& snap) {
        std::scoped_lock lk(cv_m);
        if (!got_initial_without_false_3d && snap.link_active) {
            // Initial publish must already include stereo_state (never a premature link_active=true
            // with stereo_state=nullopt that would flash 2D Ultrawide into Full-SBS).
            got_initial_without_false_3d = snap.stereo_state.has_value();
        }
        latest = snap;
        cv.notify_all();
    });

    {
        std::unique_lock lk(cv_m);
        REQUIRE(cv.wait_for(lk, std::chrono::seconds(3), [&]() {
            return latest.link_active && latest.stereo_state == 0U && latest.ultrawide_state == 1U;
        }));
        REQUIRE(got_initial_without_false_3d);
    }

    // Flip server to 3D mode and trigger unsolicited DP_WORKING_STATE -> immediate re-poll.
    stereo_value.store(1);
    ultrawide_value.store(0);
    send_dp_event.store(true);
    client.RequestImmediatePoll();

    {
        std::unique_lock lk(cv_m);
        REQUIRE(cv.wait_for(lk, std::chrono::seconds(3), [&]() {
            return latest.link_active && latest.stereo_state == 1U && latest.ultrawide_state == 0U;
        }));
    }

    client.Stop();
}
#endif

} // namespace Common::Xreal
