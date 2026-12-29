// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

#pragma once

#include <atomic>
#include <condition_variable>
#include <functional>
#include <mutex>
#include <optional>
#include <string>
#include <thread>
#include <vector>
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
    using ProbePredicate = std::function<bool()>;

    ControlClient();
    ~ControlClient();

    ControlClient(const ControlClient&) = delete;
    ControlClient& operator=(const ControlClient&) = delete;

    // Optional test/override endpoints (defaults to 169.254.2.1 / 169.254.1.1 port 52999).
    void SetEndpoints(std::vector<std::string> hosts, u16 port);

    // Optional predicate gating whether TCP probing should run when disconnected (e.g. only when
    // >1 screen or an XREAL USB device is attached).
    void SetProbePredicate(ProbePredicate predicate);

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
    ProbePredicate should_probe;
    std::vector<std::string> control_hosts;
    u16 control_port = 52999;
    ControlSnapshot snapshot;

    std::atomic<bool> running{false};
    std::atomic<bool> stop_requested{false};
    std::atomic<bool> poll_requested{false};
    std::thread worker;
};

} // namespace Common::Xreal
