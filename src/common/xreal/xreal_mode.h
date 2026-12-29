// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

#pragma once

#include <optional>
#include <string_view>
#include "common/common_types.h"
#include "common/settings.h"

namespace Common::Xreal {

inline constexpr u32 DEFAULT_AUTO_3D_DEPTH = 50;
inline constexpr u32 MAX_3D_DEPTH = 255;

enum class DisplayMode : u8 {
    Disconnected = 0,
    Flat = 1,
    HalfSbs = 2,
    FullSbs = 3,
};

struct Observation {
    bool xreal_connected = false;
    u32 display_width = 0;
    u32 display_height = 0;
    // Value from STEREO_GET (0x2821): 0 = 2D, non-zero = 3D SBS; nullopt if control link absent.
    std::optional<u32> stereo_state;
    // Value from ULTRAWIDE_GET (0x2825): 0 = off, 1 = 2D ultrawide; nullopt if unavailable.
    std::optional<u32> ultrawide_state;
    // Value from EDID_GET (0x275E): diagnostic/raw firmware EDID index.
    std::optional<u32> edid_mode;
};

struct Transition {
    bool changed = false;
    bool route_to_glasses = false;
    bool route_to_primary = false;
    bool update_stereo = false;
    DisplayMode mode = DisplayMode::Disconnected;
    Settings::StereoRenderOption target_stereo = Settings::StereoRenderOption::Off;
    std::optional<u32> target_factor_3d;
};

[[nodiscard]] bool IsFullSbsResolution(u32 width, u32 height);
[[nodiscard]] DisplayMode ResolveDisplayMode(const Observation& observation);
[[nodiscard]] Settings::StereoRenderOption ToStereoRenderOption(DisplayMode mode);
[[nodiscard]] std::string_view DisplayModeName(DisplayMode mode);

// Stateful tracker for XREAL connection/disconnection, stereo mode transitions, and 3D depth.
class StateTracker {
public:
    explicit StateTracker(u32 initial_last_nonzero_depth = DEFAULT_AUTO_3D_DEPTH);

    void ObserveCurrentDepth(u32 current_factor_3d);
    [[nodiscard]] Transition Update(const Observation& observation,
                                    Settings::StereoRenderOption current_stereo,
                                    u32 current_factor_3d);
    void Reset();

    [[nodiscard]] bool IsConnected() const {
        return connected;
    }
    [[nodiscard]] DisplayMode ActiveMode() const {
        return active_mode;
    }
    [[nodiscard]] u32 LastNonZeroDepth() const {
        return last_nonzero_depth;
    }

private:
    u32 last_nonzero_depth;
    bool connected = false;
    DisplayMode active_mode = DisplayMode::Disconnected;
};

} // namespace Common::Xreal
