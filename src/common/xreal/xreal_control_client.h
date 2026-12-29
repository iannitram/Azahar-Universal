// Copyright 2026 Azahar-Universal Contributors
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

#pragma once

#include <atomic>
#include <condition_variable>
#include <functional>
#include <mutex>
#include <optional>
#include <thread>
#include "common/common_types.h"

namespace Common::Xreal {

struct ControlSnapshot {
    bool link_active = false;
    std::optional<u32> stereo_state;
    std::optional<u32> ultrawide_state;
    std::optional<u32> edid_mode;

    [[nodiscard]] bool operator==(const ControlSnapshot& other) const = default;
};

// Best-effort OS check for an attached XREAL USB device (VID 0x3318) without requiring root/libusb.
[[nodiscard]] bool DetectXrealUsbDevice();

// Read-only background TCP client for XREAL One-series control port (169.254.2.1:52999 /
// 169.254.1.1:52999). Never writes settings to the glasses; only reads stereo, ultrawide, and EDID
// states and listens for unsolicited display/button change notifications.
class ControlClient {
public:
    using SnapshotCallback = std::function<void(const ControlSnapshot&)>;

    ControlClient();
    ~ControlClient();

    ControlClient(const ControlClient&) = delete;
    ControlClient& operator=(const ControlClient&) = delete;

    void Start(SnapshotCallback callback);
    void Stop();
    void RequestImmediatePoll();

    [[nodiscard]] ControlSnapshot CurrentSnapshot() const;

private:
    void RunLoop();
    void PublishIfChanged(const ControlSnapshot& next);

    mutable std::mutex mutex;
    std::condition_variable wake_cv;
    SnapshotCallback on_snapshot;
    ControlSnapshot snapshot;

    std::atomic<bool> running{false};
    std::atomic<bool> stop_requested{false};
    std::atomic<bool> poll_requested{false};
    std::thread worker;
};

} // namespace Common::Xreal
