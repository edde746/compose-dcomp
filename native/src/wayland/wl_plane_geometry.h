#pragma once

#include <wayland-util.h>

#include <algorithm>
#include <cmath>
#include <cstdint>

struct WlPlaneRect {
    float l{0.0f};
    float t{0.0f};
    float r{0.0f};
    float b{0.0f};
};

struct WlPlaneGeometry {
    bool visible{false};
    int32_t x{0};
    int32_t y{0};
    int32_t w{0};
    int32_t h{0};
    // wp_viewport source rectangle; all -1 = whole buffer.
    wl_fixed_t src_x{wl_fixed_from_int(-1)};
    wl_fixed_t src_y{wl_fixed_from_int(-1)};
    wl_fixed_t src_w{wl_fixed_from_int(-1)};
    wl_fixed_t src_h{wl_fixed_from_int(-1)};

    bool operator==(const WlPlaneGeometry&) const = default;
};

// Maps [lo, hi) of a [0, extent) span onto a content axis, never leaving [0, content].
inline void wl_plane_crop_axis(float lo, float hi, float extent, uint32_t content, wl_fixed_t& out_pos, wl_fixed_t& out_len) {
    const wl_fixed_t max_fx = wl_fixed_from_int(static_cast<int>(content));
    const wl_fixed_t one = wl_fixed_from_int(1);
    const double to_content = static_cast<double>(content) / extent;
    out_pos = std::clamp(wl_fixed_from_double(lo * to_content), 0, max_fx - one);
    out_len = std::clamp(wl_fixed_from_double((hi - lo) * to_content), one, max_fx - out_pos);
}

// Physical px -> surface-local plane placement. Edges round outward so a hole punched at physical-px precision
// is always covered. Without a content size the plane cannot be cropped and keeps its full bounds.
inline WlPlaneGeometry wl_plane_geometry(
    const WlPlaneRect& bounds,
    const WlPlaneRect& clip,
    uint32_t content_w,
    uint32_t content_h,
    float scale
) {
    WlPlaneGeometry g;
    const WlPlaneRect vis{
        std::max(bounds.l, clip.l), std::max(bounds.t, clip.t),
        std::min(bounds.r, clip.r), std::min(bounds.b, clip.b),
    };
    if (vis.r - vis.l < 1.0f || vis.b - vis.t < 1.0f) return g;

    const bool clipped =
        vis.l - bounds.l > 0.5f || vis.t - bounds.t > 0.5f ||
        bounds.r - vis.r > 0.5f || bounds.b - vis.b > 0.5f;
    const bool crop = clipped && content_w > 0 && content_h > 0;
    const WlPlaneRect& dst = crop ? vis : bounds;

    // Absorbs float error in edge / scale so an exact logical edge does not round to its neighbour.
    constexpr float kEps = 0.01f;
    g.visible = true;
    g.x = static_cast<int32_t>(std::floor(dst.l / scale + kEps));
    g.y = static_cast<int32_t>(std::floor(dst.t / scale + kEps));
    g.w = std::max(1, static_cast<int32_t>(std::ceil(dst.r / scale - kEps)) - g.x);
    g.h = std::max(1, static_cast<int32_t>(std::ceil(dst.b / scale - kEps)) - g.y);
    if (crop) {
        wl_plane_crop_axis(vis.l - bounds.l, vis.r - bounds.l, bounds.r - bounds.l, content_w, g.src_x, g.src_w);
        wl_plane_crop_axis(vis.t - bounds.t, vis.b - bounds.t, bounds.b - bounds.t, content_h, g.src_y, g.src_h);
    }
    return g;
}
