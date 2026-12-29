// Copyright 2026 Azahar-Universal Contributors
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

#pragma once

#include <functional>
#include <memory>
#include <QByteArray>
#include <QObject>
#include <QPointer>
#include <QScreen>
#include <QTimer>
#include "common/xreal/xreal_control_client.h"
#include "common/xreal/xreal_mode.h"

class QWidget;

namespace Core {
class System;
}

class GMainWindow;
class GRenderWindow;

class XrealDisplayController : public QObject {
    Q_OBJECT

public:
    struct Callbacks {
        std::function<bool()> is_emulation_running;
        std::function<bool()> is_single_window_mode;
        std::function<QWidget*()> game_window;
        std::function<void(bool enabled, QScreen* target_screen)> set_fullscreen_on_screen;
        std::function<void(const QByteArray& saved_geometry, bool restore_fullscreen,
                           QScreen* primary_screen)>
            restore_to_primary;
        std::function<void()> apply_stereo_settings;
    };

    explicit XrealDisplayController(Callbacks callbacks, QObject* parent = nullptr);
    ~XrealDisplayController() override;

    void Start();
    void Stop();

    void OnEmulationStarted();
    void OnEmulationStopped();
    void OnSettingsChanged();

    [[nodiscard]] bool IsRoutedToGlasses() const {
        return routed_to_glasses;
    }

private slots:
    void OnScreenAdded(QScreen* screen);
    void OnScreenRemoved(QScreen* screen);
    void OnScreenGeometryChanged(const QRect& geometry);
    void EvaluateNow();

private:
    void AttachScreenSignals(QScreen* screen);
    [[nodiscard]] QScreen* FindXrealScreen(const Common::Xreal::ControlSnapshot& snapshot) const;
    void ApplyTransition(const Common::Xreal::Transition& transition, QScreen* xreal_screen);
    void MoveGameToGlasses(QScreen* xreal_screen);
    void MoveGameToPrimary(bool allow_restore_fullscreen);

    Callbacks callbacks;
    Common::Xreal::ControlClient control_client;
    Common::Xreal::StateTracker tracker;

    QTimer evaluate_debounce;
    QPointer<QScreen> active_xreal_screen;

    bool started = false;
    bool routed_to_glasses = false;
    bool has_saved_window_state = false;
    bool saved_was_fullscreen = false;
    QByteArray saved_window_geometry;
    u32 last_applied_width = 0;
    u32 last_applied_height = 0;
};
