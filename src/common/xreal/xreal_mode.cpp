// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

#include <algorithm>
#include "common/xreal/xreal_mode.h"

namespace Common::Xreal {

namespace {

u32 ClampNonZeroDepth(u32 depth) {
    if (depth == 0) {
        return DEFAULT_AUTO_3D_DEPTH;
    }
    return std::min(depth, MAX_3D_DEPTH);
}

} // namespace

bool IsFullSbsResolution(u32 width, u32 height) {
    // Full-SBS on XREAL One / One Pro / One Pro+ is 3840x1080 (or 3840x1200) (~32:9 aspect ratio).
    // Checking width >= 1920 and width >= 3 * height also handles fractional HiDPI logical sizes
    // (e.g. 3072x864 at 125% Windows Floor DPR or 2560x720 at 150%) while excluding 1920x1080.
    return width >= 1920 && height > 0 && static_cast<u64>(width) >= static_cast<u64>(height) * 3;
}

DisplayMode ResolveDisplayMode(const Observation& observation) {
    if (!observation.xreal_connected) {
        return DisplayMode::Disconnected;
    }

    const bool full_sbs_res =
        IsFullSbsResolution(observation.display_width, observation.display_height);

    if (observation.stereo_state.has_value()) {
        if (*observation.stereo_state == 0) {
            // Glasses explicitly report 2D (covers both 1920x1080 2D and 3840x1080 2D Ultrawide).
            return DisplayMode::Flat;
        }
        return full_sbs_res ? DisplayMode::FullSbs : DisplayMode::HalfSbs;
    }

    // Fallback when TCP control channel is unavailable (e.g. Developer TCP/IP disabled or Air
    // series): 2D ultrawide stays flat; 3840x1080 switches to Full-SBS; 1920x1080 stays flat.
    if (observation.ultrawide_state.has_value() && *observation.ultrawide_state != 0) {
        return DisplayMode::Flat;
    }
    if (full_sbs_res) {
        return DisplayMode::FullSbs;
    }
    return DisplayMode::Flat;
}

Settings::StereoRenderOption ToStereoRenderOption(DisplayMode mode) {
    switch (mode) {
    case DisplayMode::HalfSbs:
        return Settings::StereoRenderOption::SideBySide;
    case DisplayMode::FullSbs:
        return Settings::StereoRenderOption::SideBySideFull;
    case DisplayMode::Disconnected:
    case DisplayMode::Flat:
    default:
        return Settings::StereoRenderOption::Off;
    }
}

std::string_view DisplayModeName(DisplayMode mode) {
    switch (mode) {
    case DisplayMode::Disconnected:
        return "Disconnected";
    case DisplayMode::Flat:
        return "Flat";
    case DisplayMode::HalfSbs:
        return "Half-SBS";
    case DisplayMode::FullSbs:
        return "Full-SBS";
    default:
        return "Unknown";
    }
}

StateTracker::StateTracker(u32 initial_last_nonzero_depth)
    : last_nonzero_depth(ClampNonZeroDepth(initial_last_nonzero_depth)) {}

void StateTracker::ObserveCurrentDepth(u32 current_factor_3d) {
    if (current_factor_3d > 0) {
        last_nonzero_depth = std::min(current_factor_3d, MAX_3D_DEPTH);
    }
}

Transition StateTracker::Update(const Observation& observation,
                                Settings::StereoRenderOption current_stereo,
                                u32 current_factor_3d) {
    ObserveCurrentDepth(current_factor_3d);

    const DisplayMode next_mode = ResolveDisplayMode(observation);
    const bool next_connected = next_mode != DisplayMode::Disconnected;
    const Settings::StereoRenderOption target_stereo = ToStereoRenderOption(next_mode);

    Transition out;
    out.mode = next_mode;
    out.target_stereo = target_stereo;

    if (!connected && next_connected) {
        out.route_to_glasses = true;
        out.update_stereo = true;
        out.changed = true;
    } else if (connected && !next_connected) {
        out.route_to_primary = true;
        out.update_stereo = true;
        out.changed = true;
    } else if (next_connected && (next_mode != active_mode || current_stereo != target_stereo)) {
        out.update_stereo = true;
        out.changed = true;
    }

    const bool entering_3d =
        (next_mode == DisplayMode::HalfSbs || next_mode == DisplayMode::FullSbs);
    if (out.update_stereo && entering_3d && current_factor_3d == 0) {
        out.target_factor_3d = last_nonzero_depth;
    }

    connected = next_connected;
    active_mode = next_mode;
    return out;
}

void StateTracker::Reset() {
    connected = false;
    active_mode = DisplayMode::Disconnected;
}

} // namespace Common::Xreal
