// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

#pragma once

#include <array>
#include <cstddef>
#include <optional>
#include <string_view>
#include <vector>
#include "common/common_types.h"

namespace Common::Xreal {

// USB Vendor ID for XREAL (formerly Nreal).
inline constexpr u16 USB_VENDOR_ID = 0x3318;

// USB Product IDs for XREAL One-series (X1 chip, USB CDC-NCM/ECM TCP control on port 52999).
inline constexpr u16 PID_ONE_PRO_ALT = 0x0435;
inline constexpr u16 PID_ONE_PRO = 0x0436;
inline constexpr u16 PID_ONE_ALT = 0x0437;
inline constexpr u16 PID_ONE = 0x0438;
inline constexpr u16 PID_AURA = 0x043A;
inline constexpr u16 PID_ONE_S_ALT = 0x043D;
inline constexpr u16 PID_ONE_S = 0x043E;
inline constexpr u16 PID_ONE_PRO_PLUS = 0x0444;

// USB Product IDs for XREAL Air-series (display-only EDID detection fallback).
inline constexpr u16 PID_AIR = 0x0424;
inline constexpr u16 PID_AIR_2_ULTRA = 0x0426;
inline constexpr u16 PID_AIR_2 = 0x0428;
inline constexpr u16 PID_AIR_2_PRO = 0x0432;
inline constexpr u16 PID_XBX_A01 = 0x0440;
inline constexpr u16 PID_XBX_A01_PLUS = 0x0442;

// XREAL One-series link-local control channel endpoints.
// 169.254.2.1 is standard CDC-NCM; 169.254.1.1 is used on ECM-only hosts.
inline constexpr std::array<const char*, 2> CONTROL_HOSTS = {"169.254.2.1", "169.254.1.1"};
inline constexpr u16 CONTROL_PORT = 52999;

// 6-byte big-endian frame header: magic (u16 BE) + body length (u32 BE).
inline constexpr std::size_t FRAME_HEADER_BYTES = 6;
inline constexpr std::size_t MAX_FRAME_BODY_BYTES = 1024 * 1024;
inline constexpr u64 MAX_PROTO_FIELD_NUMBER = 0x1FFFFFFFULL;

// Control channel message magics (big-endian u16).
inline constexpr u16 MAGIC_HEARTBEAT = 0x2710;        // 10000
inline constexpr u16 MAGIC_ACTION_EVENT = 0x2712;     // 10002 (unsolicited OSD/button action)
inline constexpr u16 MAGIC_KEY_STATE_CHANGE = 0x272E; // 10030 (unsolicited button press/release)
inline constexpr u16 MAGIC_EDID_GET = 0x275E;         // 10078 (read current EDID index)
inline constexpr u16 MAGIC_DP_WORKING_STATE = 0x2766; // 10086 (unsolicited DP mode transition)
inline constexpr u16 MAGIC_STEREO_GET = 0x2821;       // 10273 (read 2D/3D stereo state)
inline constexpr u16 MAGIC_ULTRAWIDE_GET = 0x2825;    // 10277 (read 2D ultrawide state)

struct ControlFrame {
    u16 magic = 0;
    std::vector<u8> body;
};

struct RpcNumericReply {
    u32 tx_id = 0;
    bool is_reply = false;
    u64 result = 0;
    u64 value = 0;
};

[[nodiscard]] bool IsXrealOneFamilyProductId(u16 product_id);
[[nodiscard]] bool IsXrealUsbDevice(u16 vendor_id, u16 product_id);
[[nodiscard]] bool IsXrealOneFamilyUsbDevice(u16 vendor_id, u16 product_id);
[[nodiscard]] std::string_view XrealModelName(u16 product_id);

// Matches display names, manufacturers, models, or EDID PNP IDs belonging to XREAL glasses.
[[nodiscard]] bool IsXrealDisplayName(std::string_view text);

// Encodes a non-zero RPC transaction id (1..0x7FFFFFFF) with the request MSB set.
[[nodiscard]] u32 MakeRequestTxId(u32 counter);

// Builds a read-only proto3 RPC GET frame: header + tx_id (MSB set) + field 3 empty submessage.
[[nodiscard]] std::vector<u8> BuildRpcGetRequest(u16 magic, u32 tx_counter);

// Parses an RPC numeric response (field 4 submessage: optional field 1 result, field 2 value).
[[nodiscard]] std::optional<RpcNumericReply> ParseRpcNumericReply(const ControlFrame& frame);

// Incremental stream parser for 6-byte big-endian framed control messages.
class ControlFramer {
public:
    explicit ControlFramer(std::size_t max_body_bytes = MAX_FRAME_BODY_BYTES);

    std::vector<ControlFrame> Feed(const u8* data, std::size_t size);
    void Reset();
    [[nodiscard]] u64 DroppedBytes() const {
        return dropped_bytes;
    }

private:
    std::size_t max_body_bytes;
    std::vector<u8> buffer;
    u64 dropped_bytes = 0;
};

} // namespace Common::Xreal
