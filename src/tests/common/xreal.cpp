// Copyright 2026 Azahar-Universal Contributors
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

#include <catch2/catch_test_macros.hpp>
#include "common/xreal/xreal_mode.h"
#include "common/xreal/xreal_protocol.h"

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

TEST_CASE("XrealProtocol RPC framing and proto3 reply parsing", "[common][xreal]") {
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
    // Feed in fragmented chunks to verify stream reassembly.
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

    // Rejected command reply (status = 10001 = 0x2711 -> varint 91 4E).
    ControlFrame rejected;
    rejected.magic = MAGIC_EDID_GET;
    rejected.body = {0x00, 0x00, 0x00, 0x03, 0x22, 0x03, 0x08, 0x91, 0x4E};
    const auto parsed_rejected = ParseRpcNumericReply(rejected);
    REQUIRE(parsed_rejected.has_value());
    REQUIRE(parsed_rejected->result == 10001);

    // Oversized frame body is dropped safely.
    const std::vector<u8> bogus{0x28, 0x21, 0x7F, 0xFF, 0xFF, 0xFF};
    REQUIRE(framer.Feed(bogus.data(), bogus.size()).empty());
    REQUIRE(framer.DroppedBytes() == bogus.size());
}

TEST_CASE("XrealMode resolution covers 2D, Ultrawide, Half-SBS, Full-SBS, and fallback",
          "[common][xreal]") {
    REQUIRE(ResolveDisplayMode(Observation{}) == DisplayMode::Disconnected);

    // Control link active: stereo=0 is always Flat (including 3840x1080 2D Ultrawide).
    REQUIRE(ResolveDisplayMode(MakeObs(true, 1920, 1080, 0)) == DisplayMode::Flat);
    REQUIRE(ResolveDisplayMode(MakeObs(true, 3840, 1080, 0, 1)) == DisplayMode::Flat);

    // Control link active: stereo!=0 disambiguates Half-SBS (1920x1080) vs Full-SBS (3840x1080).
    REQUIRE(ResolveDisplayMode(MakeObs(true, 1920, 1080, 1)) == DisplayMode::HalfSbs);
    REQUIRE(ResolveDisplayMode(MakeObs(true, 3840, 1080, 1)) == DisplayMode::FullSbs);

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

} // namespace Common::Xreal
