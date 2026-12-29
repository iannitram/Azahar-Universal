// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

#pragma once

#include <atomic>
#include <functional>
#include <QByteArray>
#include <QObject>
#include <QPointer>
#include <QRect>
#include <QScreen>
#include <QSet>
#include <QTimer>
#include "common/settings.h"
#include "common/xreal/xreal_control_client.h"
#include "common/xreal/xreal_mode.h"

class QWidget;

class XrealDisplayController : public QObject {
    Q_OBJECT

public:
    struct WindowTarget {
        QWidget* widget = nullptr;
        bool single_window_mode = true;
    };

    struct Callbacks {
        std::function<bool()> is_emulation_running;
        std::function<WindowTarget()> game_window_target;
        std::function<QByteArray(QWidget* target, bool single_window_mode, bool is_fullscreen)>
            capture_window_geometry;
        std::function<void(QWidget* target, bool single_window_mode, bool enabled,
                           QScreen* target_screen)>
            set_fullscreen_on_screen;
        std::function<void(QWidget* target, bool single_window_mode,
                           const QByteArray& saved_geometry, bool restore_fullscreen,
                           bool preserve_fullscreen_action, QScreen* primary_screen)>
            restore_to_primary;
        std::function<void()> apply_stereo_settings;
    };

    explicit XrealDisplayController(Callbacks callbacks, QObject* parent = nullptr);
    ~XrealDisplayController() override;

    void Start();
    void Stop();

    void OnEmulationStarted();
    void OnEmulationStopped();
    void PrepareForConfigSave();
    void SuspendStereoForConfigDialog();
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
    void RefreshScreenCount();
    [[nodiscard]] QScreen* FindXrealScreen(const Common::Xreal::ControlSnapshot& snapshot) const;
    void ApplyTransition(const Common::Xreal::Transition& transition, QScreen* xreal_screen);
    void MoveGameToGlasses(QScreen* xreal_screen);
    void MoveGameToPrimary(bool allow_restore_fullscreen, bool preserve_fullscreen_action);
    void CaptureStereoBaselineIfNeeded();
    void RestoreStereoBaseline(bool apply_immediately);

    Callbacks callbacks;
    Common::Xreal::ControlClient control_client;
    Common::Xreal::StateTracker tracker;

    QTimer evaluate_debounce;
    QPointer<QScreen> active_xreal_screen;
    QPointer<QWidget> routed_window;
    QSet<QScreen*> baseline_non_xreal_externals;

    std::atomic<bool> has_multiple_screens{false};
    bool started = false;
    bool routed_to_glasses = false;
    bool routed_was_single_window = true;
    bool has_saved_window_state = false;
    bool saved_was_fullscreen = false;
    QByteArray saved_window_geometry;

    bool has_saved_stereo = false;
    Settings::StereoRenderOption saved_render_3d = Settings::StereoRenderOption::Off;
    bool saved_render_3d_using_global = true;

    u32 last_applied_width = 0;
    u32 last_applied_height = 0;
};
