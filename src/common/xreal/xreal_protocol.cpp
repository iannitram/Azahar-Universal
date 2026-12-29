// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

#include <algorithm>
#include <cctype>
#include <string>
#include "common/xreal/xreal_protocol.h"

namespace Common::Xreal {

namespace {

bool IsAsciiAlnum(unsigned char c) {
    return std::isalnum(c) != 0;
}

std::string ToLowerAscii(std::string_view text) {
    std::string lowered;
    lowered.reserve(text.size());
    for (const char ch : text) {
        lowered.push_back(static_cast<char>(std::tolower(static_cast<unsigned char>(ch))));
    }
    return lowered;
}

bool ContainsBoundedToken(const std::string& lowered, std::string_view token) {
    std::size_t pos = 0;
    while ((pos = lowered.find(token, pos)) != std::string::npos) {
        const bool left_ok =
            (pos == 0) || !IsAsciiAlnum(static_cast<unsigned char>(lowered[pos - 1]));
        const std::size_t end = pos + token.size();
        const bool right_ok =
            (end >= lowered.size()) || !IsAsciiAlnum(static_cast<unsigned char>(lowered[end]));
        if (left_ok && right_ok) {
            return true;
        }
        pos += 1;
    }
    return false;
}

bool ReadVarint(const u8* data, std::size_t size, std::size_t& offset, u64& out) {
    u64 value = 0;
    unsigned int shift = 0;
    while (offset < size && shift < 64) {
        const u8 byte = data[offset++];
        if (shift == 63 && (byte & 0xFEU) != 0) {
            // 10th byte of a 64-bit varint may only carry bit 0 (no continuation or overflow bits).
            return false;
        }
        value |= static_cast<u64>(byte & 0x7FU) << shift;
        if ((byte & 0x80U) == 0) {
            out = value;
            return true;
        }
        shift += 7;
    }
    return false;
}

bool SkipProtoField(u64 wire_type, const u8* data, std::size_t size, std::size_t& offset) {
    switch (wire_type) {
    case 0: { // Varint
        u64 dummy = 0;
        return ReadVarint(data, size, offset, dummy);
    }
    case 1: { // 64-bit
        if (size - offset < 8) {
            return false;
        }
        offset += 8;
        return true;
    }
    case 2: { // Length-delimited
        u64 len = 0;
        if (!ReadVarint(data, size, offset, len) || len > size - offset) {
            return false;
        }
        offset += static_cast<std::size_t>(len);
        return true;
    }
    case 5: { // 32-bit
        if (size - offset < 4) {
            return false;
        }
        offset += 4;
        return true;
    }
    default:
        return false;
    }
}

u16 ReadBe16(const u8* p) {
    return static_cast<u16>((static_cast<u16>(p[0]) << 8) | static_cast<u16>(p[1]));
}

u32 ReadBe32(const u8* p) {
    return (static_cast<u32>(p[0]) << 24) | (static_cast<u32>(p[1]) << 16) |
           (static_cast<u32>(p[2]) << 8) | static_cast<u32>(p[3]);
}

void AppendBe16(std::vector<u8>& out, u16 value) {
    out.push_back(static_cast<u8>((value >> 8) & 0xFFU));
    out.push_back(static_cast<u8>(value & 0xFFU));
}

void AppendBe32(std::vector<u8>& out, u32 value) {
    out.push_back(static_cast<u8>((value >> 24) & 0xFFU));
    out.push_back(static_cast<u8>((value >> 16) & 0xFFU));
    out.push_back(static_cast<u8>((value >> 8) & 0xFFU));
    out.push_back(static_cast<u8>(value & 0xFFU));
}

} // namespace

bool IsXrealOneFamilyProductId(u16 product_id) {
    switch (product_id) {
    case PID_ONE_PRO_ALT:
    case PID_ONE_PRO:
    case PID_ONE_ALT:
    case PID_ONE:
    case PID_AURA:
    case PID_ONE_S_ALT:
    case PID_ONE_S:
    case PID_ONE_PRO_PLUS:
        return true;
    default:
        return false;
    }
}

bool IsXrealUsbDevice(u16 vendor_id, u16 product_id) {
    if (vendor_id != USB_VENDOR_ID) {
        return false;
    }
    if (IsXrealOneFamilyProductId(product_id)) {
        return true;
    }
    switch (product_id) {
    case PID_AIR:
    case PID_AIR_2_ULTRA:
    case PID_AIR_2:
    case PID_AIR_2_PRO:
    case PID_XBX_A01:
    case PID_XBX_A01_PLUS:
        return true;
    default:
        return false;
    }
}

bool IsXrealOneFamilyUsbDevice(u16 vendor_id, u16 product_id) {
    return vendor_id == USB_VENDOR_ID && IsXrealOneFamilyProductId(product_id);
}

std::string_view XrealModelName(u16 product_id) {
    switch (product_id) {
    case PID_ONE_PRO_PLUS:
        return "XREAL One Pro+";
    case PID_ONE_PRO_ALT:
    case PID_ONE_PRO:
        return "XREAL One Pro";
    case PID_ONE_ALT:
    case PID_ONE:
        return "XREAL One";
    case PID_ONE_S_ALT:
    case PID_ONE_S:
        return "XREAL 1S";
    case PID_AURA:
        return "XREAL Aura";
    case PID_AIR:
        return "XREAL Air";
    case PID_AIR_2:
        return "XREAL Air 2";
    case PID_AIR_2_PRO:
        return "XREAL Air 2 Pro";
    case PID_AIR_2_ULTRA:
        return "XREAL Air 2 Ultra";
    case PID_XBX_A01:
        return "XREAL XBX A01";
    case PID_XBX_A01_PLUS:
        return "XREAL XBX A01+";
    default:
        return "XREAL Glasses";
    }
}

bool IsXrealDisplayName(std::string_view text) {
    if (text.empty()) {
        return false;
    }
    const std::string lowered = ToLowerAscii(text);
    if (lowered.find("xreal") != std::string::npos || lowered.find("nreal") != std::string::npos) {
        return true;
    }
    return ContainsBoundedToken(lowered, "xrl") || ContainsBoundedToken(lowered, "nrl");
}

u32 MakeRequestTxId(u32 counter) {
    // Keep transaction ids strictly in [1, 0x7FFFFFFF] so 0 is never emitted on wrap.
    const u32 seq = (counter % 0x7FFFFFFFU) + 1U;
    return seq | 0x80000000U;
}

std::vector<u8> BuildRpcGetRequest(u16 magic, u32 tx_counter) {
    // Payload: 4-byte tx_id (MSB set) + proto3 field 3 empty submessage (0x1A, 0x00).
    constexpr u32 payload_length = 6;
    std::vector<u8> frame;
    frame.reserve(FRAME_HEADER_BYTES + payload_length);
    AppendBe16(frame, magic);
    AppendBe32(frame, payload_length);
    AppendBe32(frame, MakeRequestTxId(tx_counter));
    frame.push_back(0x1A); // field 3, wire type 2 (length-delimited)
    frame.push_back(0x00); // length 0
    return frame;
}

std::optional<RpcNumericReply> ParseRpcNumericReply(const ControlFrame& frame) {
    if (frame.body.size() < 4) {
        return std::nullopt;
    }

    const u32 raw_tx_id = ReadBe32(frame.body.data());
    RpcNumericReply reply;
    reply.is_reply = (raw_tx_id & 0x80000000U) == 0;
    reply.tx_id = raw_tx_id & 0x7FFFFFFFU;

    const u8* pb_data = frame.body.data() + 4;
    const std::size_t pb_size = frame.body.size() - 4;
    std::size_t offset = 0;

    bool found_response_submessage = false;
    const u8* inner_data = nullptr;
    std::size_t inner_size = 0;

    while (offset < pb_size) {
        u64 key = 0;
        if (!ReadVarint(pb_data, pb_size, offset, key)) {
            return std::nullopt;
        }
        const u64 field_num = key >> 3;
        const u64 wire_type = key & 0x7U;
        if (field_num == 0 || field_num > MAX_PROTO_FIELD_NUMBER) {
            return std::nullopt;
        }
        if (field_num == 4 && wire_type == 2) {
            u64 len = 0;
            if (!ReadVarint(pb_data, pb_size, offset, len) || len > pb_size - offset) {
                return std::nullopt;
            }
            inner_data = pb_data + offset;
            inner_size = static_cast<std::size_t>(len);
            offset += inner_size;
            found_response_submessage = true;
        } else {
            if (!SkipProtoField(wire_type, pb_data, pb_size, offset)) {
                return std::nullopt;
            }
        }
    }

    if (!found_response_submessage) {
        return std::nullopt;
    }

    // Proto3 omits zero-valued scalar fields, so result and value default to 0.
    std::size_t inner_offset = 0;
    while (inner_offset < inner_size) {
        u64 key = 0;
        if (!ReadVarint(inner_data, inner_size, inner_offset, key)) {
            return std::nullopt;
        }
        const u64 field_num = key >> 3;
        const u64 wire_type = key & 0x7U;
        if (field_num == 0 || field_num > MAX_PROTO_FIELD_NUMBER) {
            return std::nullopt;
        }
        if (field_num == 1 && wire_type == 0) {
            if (!ReadVarint(inner_data, inner_size, inner_offset, reply.result)) {
                return std::nullopt;
            }
        } else if (field_num == 2 && wire_type == 0) {
            if (!ReadVarint(inner_data, inner_size, inner_offset, reply.value)) {
                return std::nullopt;
            }
        } else {
            if (!SkipProtoField(wire_type, inner_data, inner_size, inner_offset)) {
                return std::nullopt;
            }
        }
    }

    return reply;
}

ControlFramer::ControlFramer(std::size_t max_body_bytes_) : max_body_bytes(max_body_bytes_) {}

std::vector<ControlFrame> ControlFramer::Feed(const u8* data, std::size_t size) {
    std::vector<ControlFrame> out;
    if (data == nullptr || size == 0) {
        return out;
    }
    buffer.insert(buffer.end(), data, data + size);

    std::size_t pos = 0;
    while (buffer.size() - pos >= FRAME_HEADER_BYTES) {
        const u16 magic = ReadBe16(buffer.data() + pos);
        const u32 body_len = ReadBe32(buffer.data() + pos + 2);
        if (body_len > max_body_bytes) {
            // Corrupt/desynchronized stream; drop remaining buffered bytes to avoid unbounded
            // growth.
            dropped_bytes += static_cast<u64>(buffer.size() - pos);
            buffer.clear();
            return out;
        }
        const std::size_t frame_bytes = FRAME_HEADER_BYTES + static_cast<std::size_t>(body_len);
        if (buffer.size() - pos < frame_bytes) {
            break;
        }
        ControlFrame frame;
        frame.magic = magic;
        frame.body.assign(buffer.begin() + static_cast<std::ptrdiff_t>(pos + FRAME_HEADER_BYTES),
                          buffer.begin() + static_cast<std::ptrdiff_t>(pos + frame_bytes));
        out.push_back(std::move(frame));
        pos += frame_bytes;
    }

    if (pos > 0) {
        buffer.erase(buffer.begin(), buffer.begin() + static_cast<std::ptrdiff_t>(pos));
    }
    return out;
}

void ControlFramer::Reset() {
    buffer.clear();
    dropped_bytes = 0;
}

} // namespace Common::Xreal
