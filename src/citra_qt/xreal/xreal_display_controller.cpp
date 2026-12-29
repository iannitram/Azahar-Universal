// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

#include <algorithm>
#include <cmath>
#include <QCoreApplication>
#include <QGuiApplication>
#include <QMetaObject>
#include <QScreen>
#include <QWidget>
#include <QWindow>
#include "citra_qt/uisettings.h"
#include "citra_qt/xreal/xreal_display_controller.h"
#include "common/logging/log.h"
#include "common/settings.h"
#include "common/xreal/xreal_protocol.h"

namespace {

std::pair<u32, u32> EffectiveScreenSize(const QScreen* screen) {
    if (!screen) {
        return {0, 0};
    }
    const qreal dpr = std::max<qreal>(1.0, screen->devicePixelRatio());
    const QSize logical = screen->size();
    const auto width = static_cast<u32>(std::max<long>(0, std::lround(logical.width() * dpr)));
    const auto height = static_cast<u32>(std::max<long>(0, std::lround(logical.height() * dpr)));
    return {width, height};
}

bool MatchesXrealName(const QScreen* screen) {
    if (!screen) {
        return false;
    }
    return Common::Xreal::IsXrealDisplayName(screen->name().toStdString()) ||
           Common::Xreal::IsXrealDisplayName(screen->manufacturer().toStdString()) ||
           Common::Xreal::IsXrealDisplayName(screen->model().toStdString()) ||
           Common::Xreal::IsXrealDisplayName(screen->serialNumber().toStdString());
}

bool LooksLikeXrealResolution(u32 width, u32 height) {
    if (width == 0 || height == 0) {
        return false;
    }
    if (Common::Xreal::IsFullSbsResolution(width, height)) {
        return true;
    }
    // 1920x1080 / 1920x1200 (also tolerates fractional HiDPI logical scaling like 1280x720 or
    // 1536x864 with 16:9 / 16:10 aspect ratio).
    const bool exact_fhd = (width >= 1900 && width <= 1940 && height >= 1060 && height <= 1220);
    const double ratio = static_cast<double>(width) / static_cast<double>(height);
    const bool scaled_16_9 = (width >= 1200 && width <= 2600 && ratio >= 1.55 && ratio <= 1.85);
    return exact_fhd || scaled_16_9;
}

} // namespace

XrealDisplayController::XrealDisplayController(Callbacks callbacks_, QObject* parent)
    : QObject(parent), callbacks(std::move(callbacks_)),
      tracker(UISettings::values.xreal_last_3d_depth) {
    evaluate_debounce.setSingleShot(true);
    evaluate_debounce.setInterval(120);
    connect(&evaluate_debounce, &QTimer::timeout, this, &XrealDisplayController::EvaluateNow);

    control_client.SetProbePredicate(
        [this]() { return has_multiple_screens.load() || Common::Xreal::DetectXrealUsbDevice(); });

    if (auto* app = qobject_cast<QGuiApplication*>(QCoreApplication::instance())) {
        connect(app, &QGuiApplication::screenAdded, this, &XrealDisplayController::OnScreenAdded);
        connect(app, &QGuiApplication::screenRemoved, this,
                &XrealDisplayController::OnScreenRemoved);
        connect(app, &QGuiApplication::primaryScreenChanged, this, [this](QScreen*) {
            RefreshScreenCount();
            evaluate_debounce.start();
        });
        QScreen* primary = QGuiApplication::primaryScreen();
        const bool usb_present_at_start = Common::Xreal::DetectXrealUsbDevice();
        for (QScreen* screen : app->screens()) {
            AttachScreenSignals(screen);
            if (!usb_present_at_start && screen != primary && !MatchesXrealName(screen)) {
                baseline_non_xreal_externals.insert(screen);
            }
        }
    }
    RefreshScreenCount();
}

XrealDisplayController::~XrealDisplayController() {
    Stop();
}

void XrealDisplayController::RefreshScreenCount() {
    has_multiple_screens.store(QGuiApplication::screens().size() > 1);
}

void XrealDisplayController::Start() {
    if (started) {
        return;
    }
    if (!UISettings::values.xreal_auto_display) {
        return;
    }
    started = true;
    control_client.Start([this](const Common::Xreal::ControlSnapshot&) {
        QMetaObject::invokeMethod(
            this, [this]() { evaluate_debounce.start(); }, Qt::QueuedConnection);
    });
    evaluate_debounce.start();
}

void XrealDisplayController::Stop() {
    evaluate_debounce.stop();
    if (!started) {
        return;
    }
    started = false;
    control_client.Stop();
}

void XrealDisplayController::OnEmulationStarted() {
    tracker.ObserveCurrentDepth(Settings::values.factor_3d.GetValue());
    if (tracker.LastNonZeroDepth() != UISettings::values.xreal_last_3d_depth) {
        UISettings::values.xreal_last_3d_depth = tracker.LastNonZeroDepth();
    }
    if (!UISettings::values.xreal_auto_display) {
        return;
    }
    if (!started) {
        Start();
    } else {
        control_client.RequestImmediatePoll();
    }
    // Reset connection edge so starting a game while glasses are already plugged in routes it.
    tracker.Reset();
    routed_to_glasses = false;
    routed_window = nullptr;
    has_saved_window_state = false;
    has_saved_stereo = false;
    EvaluateNow();
}

void XrealDisplayController::OnEmulationStopped() {
    if (routed_to_glasses) {
        MoveGameToPrimary(false, true);
    }
    RestoreStereoBaseline(false);
    tracker.Reset();
    routed_to_glasses = false;
    routed_window = nullptr;
    has_saved_window_state = false;
    active_xreal_screen = nullptr;
    last_applied_width = 0;
    last_applied_height = 0;
}

void XrealDisplayController::PrepareForConfigSave() {
    if (routed_to_glasses) {
        MoveGameToPrimary(false, true);
    }
    RestoreStereoBaseline(false);
    tracker.Reset();
    active_xreal_screen = nullptr;
    last_applied_width = 0;
    last_applied_height = 0;
}

void XrealDisplayController::SuspendStereoForConfigDialog() {
    RestoreStereoBaseline(false);
}

void XrealDisplayController::OnSettingsChanged() {
    tracker.ObserveCurrentDepth(Settings::values.factor_3d.GetValue());
    if (tracker.LastNonZeroDepth() != UISettings::values.xreal_last_3d_depth) {
        UISettings::values.xreal_last_3d_depth = tracker.LastNonZeroDepth();
    }

    if (UISettings::values.xreal_auto_display) {
        if (!started) {
            Start();
        } else {
            control_client.RequestImmediatePoll();
            evaluate_debounce.start();
        }
    } else {
        if (routed_to_glasses) {
            MoveGameToPrimary(true, false);
        }
        RestoreStereoBaseline(true);
        Stop();
        tracker.Reset();
        routed_to_glasses = false;
        routed_window = nullptr;
        has_saved_window_state = false;
        active_xreal_screen = nullptr;
    }
}

void XrealDisplayController::AttachScreenSignals(QScreen* screen) {
    if (!screen) {
        return;
    }
    connect(screen, &QScreen::geometryChanged, this,
            &XrealDisplayController::OnScreenGeometryChanged, Qt::UniqueConnection);
    connect(
        screen, &QScreen::physicalSizeChanged, this,
        [this](const QSizeF&) {
            control_client.RequestImmediatePoll();
            evaluate_debounce.start();
        },
        Qt::UniqueConnection);
}

void XrealDisplayController::OnScreenAdded(QScreen* screen) {
    AttachScreenSignals(screen);
    RefreshScreenCount();
    if (!UISettings::values.xreal_auto_display) {
        return;
    }
    control_client.RequestImmediatePoll();
    evaluate_debounce.start();
}

void XrealDisplayController::OnScreenRemoved(QScreen* screen) {
    baseline_non_xreal_externals.remove(screen);
    if (screen == active_xreal_screen) {
        active_xreal_screen = nullptr;
    }
    RefreshScreenCount();
    if (!UISettings::values.xreal_auto_display) {
        return;
    }
    control_client.RequestImmediatePoll();
    evaluate_debounce.start();
}

void XrealDisplayController::OnScreenGeometryChanged(const QRect&) {
    if (!UISettings::values.xreal_auto_display) {
        return;
    }
    control_client.RequestImmediatePoll();
    evaluate_debounce.start();
}

QScreen* XrealDisplayController::FindXrealScreen(
    const Common::Xreal::ControlSnapshot& snapshot) const {
    const auto screens = QGuiApplication::screens();
    for (QScreen* screen : screens) {
        if (MatchesXrealName(screen)) {
            return screen;
        }
    }

    // Fallback: if XREAL USB or the One-series TCP control link is active, match a non-primary
    // external display that was NOT already a pre-existing non-XREAL desk monitor.
    if (!snapshot.link_active && !Common::Xreal::DetectXrealUsbDevice()) {
        return nullptr;
    }

    QScreen* primary = QGuiApplication::primaryScreen();
    QList<QScreen*> candidates;
    for (QScreen* screen : screens) {
        if (screen != primary && !baseline_non_xreal_externals.contains(screen)) {
            candidates.push_back(screen);
        }
    }
    if (candidates.isEmpty()) {
        return nullptr;
    }
    for (QScreen* screen : candidates) {
        const auto [w, h] = EffectiveScreenSize(screen);
        if (LooksLikeXrealResolution(w, h)) {
            return screen;
        }
    }
    if (candidates.size() == 1) {
        return candidates.front();
    }
    return nullptr;
}

void XrealDisplayController::EvaluateNow() {
    if (!UISettings::values.xreal_auto_display) {
        return;
    }
    if (!callbacks.is_emulation_running || !callbacks.is_emulation_running()) {
        return;
    }

    const auto snapshot = control_client.CurrentSnapshot();
    QScreen* xreal_screen = FindXrealScreen(snapshot);

    Common::Xreal::Observation obs;
    obs.xreal_connected = (xreal_screen != nullptr);
    if (xreal_screen != nullptr) {
        const auto [w, h] = EffectiveScreenSize(xreal_screen);
        obs.display_width = w;
        obs.display_height = h;
    }
    obs.stereo_state = snapshot.stereo_state;
    obs.ultrawide_state = snapshot.ultrawide_state;
    obs.edid_mode = snapshot.edid_mode;

    const auto current_stereo = Settings::values.render_3d.GetValue();
    const u32 current_depth = Settings::values.factor_3d.GetValue();

    const auto transition = tracker.Update(obs, current_stereo, current_depth);
    if (tracker.LastNonZeroDepth() != UISettings::values.xreal_last_3d_depth) {
        UISettings::values.xreal_last_3d_depth = tracker.LastNonZeroDepth();
    }

    const bool resolution_changed =
        routed_to_glasses && xreal_screen != nullptr &&
        (obs.display_width != last_applied_width || obs.display_height != last_applied_height);

    if (transition.changed) {
        LOG_INFO(Frontend,
                 "XREAL mode transition -> {} (display={}x{}, stereo_raw={}, ultrawide_raw={}, "
                 "edid_raw={})",
                 Common::Xreal::DisplayModeName(transition.mode), obs.display_width,
                 obs.display_height,
                 obs.stereo_state.has_value() ? static_cast<int>(*obs.stereo_state) : -1,
                 obs.ultrawide_state.has_value() ? static_cast<int>(*obs.ultrawide_state) : -1,
                 obs.edid_mode.has_value() ? static_cast<int>(*obs.edid_mode) : -1);
        ApplyTransition(transition, xreal_screen);
    } else if (resolution_changed) {
        MoveGameToGlasses(xreal_screen);
        if (callbacks.apply_stereo_settings) {
            callbacks.apply_stereo_settings();
        }
    }

    if (xreal_screen != nullptr) {
        active_xreal_screen = xreal_screen;
        last_applied_width = obs.display_width;
        last_applied_height = obs.display_height;
    } else {
        active_xreal_screen = nullptr;
        last_applied_width = 0;
        last_applied_height = 0;
    }
}

void XrealDisplayController::CaptureStereoBaselineIfNeeded() {
    if (has_saved_stereo) {
        return;
    }
    saved_render_3d = Settings::values.render_3d.GetValue();
    saved_render_3d_using_global = Settings::values.render_3d.UsingGlobal();
    has_saved_stereo = true;
}

void XrealDisplayController::RestoreStereoBaseline(bool apply_immediately) {
    if (!has_saved_stereo) {
        return;
    }
    Settings::values.render_3d.SetGlobal(saved_render_3d_using_global);
    Settings::values.render_3d = saved_render_3d;
    has_saved_stereo = false;
    if (apply_immediately && callbacks.apply_stereo_settings) {
        callbacks.apply_stereo_settings();
    }
}

void XrealDisplayController::ApplyTransition(const Common::Xreal::Transition& transition,
                                             QScreen* xreal_screen) {
    if (transition.route_to_glasses && xreal_screen != nullptr) {
        CaptureStereoBaselineIfNeeded();
        MoveGameToGlasses(xreal_screen);
    }

    if (transition.update_stereo) {
        if (!transition.route_to_primary) {
            CaptureStereoBaselineIfNeeded();
        }
        Settings::values.render_3d = transition.target_stereo;
        if (transition.target_factor_3d.has_value()) {
            Settings::values.factor_3d = *transition.target_factor_3d;
        }
        if (callbacks.apply_stereo_settings) {
            callbacks.apply_stereo_settings();
        }
    }

    if (transition.route_to_primary) {
        has_saved_stereo = false;
        MoveGameToPrimary(true, false);
    }
}

void XrealDisplayController::MoveGameToGlasses(QScreen* xreal_screen) {
    if (!xreal_screen || !callbacks.game_window_target) {
        return;
    }
    const WindowTarget wt = callbacks.game_window_target();
    QWidget* target = wt.widget;
    if (!target) {
        return;
    }

    if (!has_saved_window_state) {
        saved_was_fullscreen = target->isFullScreen();
        if (callbacks.capture_window_geometry) {
            saved_window_geometry = callbacks.capture_window_geometry(target, wt.single_window_mode,
                                                                      saved_was_fullscreen);
        } else if (!saved_was_fullscreen) {
            saved_window_geometry = target->saveGeometry();
        }
        routed_window = target;
        routed_was_single_window = wt.single_window_mode;
        has_saved_window_state = true;
    }

    if (target->isFullScreen() && callbacks.set_fullscreen_on_screen) {
        callbacks.set_fullscreen_on_screen(target, wt.single_window_mode, false, xreal_screen);
    }

    target->winId();
    if (QWindow* wh = target->windowHandle()) {
        wh->setScreen(xreal_screen);
    }
    target->setGeometry(xreal_screen->geometry());

    if (UISettings::values.xreal_auto_fullscreen && callbacks.set_fullscreen_on_screen) {
        callbacks.set_fullscreen_on_screen(target, wt.single_window_mode, true, xreal_screen);
    }
    routed_to_glasses = true;
}

void XrealDisplayController::MoveGameToPrimary(bool allow_restore_fullscreen,
                                               bool preserve_fullscreen_action) {
    QScreen* primary = QGuiApplication::primaryScreen();
    if (callbacks.restore_to_primary) {
        QWidget* target = routed_window.data();
        if (!target && callbacks.game_window_target) {
            target = callbacks.game_window_target().widget;
        }
        callbacks.restore_to_primary(target, routed_was_single_window, saved_window_geometry,
                                     allow_restore_fullscreen && saved_was_fullscreen,
                                     preserve_fullscreen_action && saved_was_fullscreen, primary);
    }
    routed_to_glasses = false;
    routed_window = nullptr;
    has_saved_window_state = false;
    saved_was_fullscreen = false;
    saved_window_geometry.clear();
}
