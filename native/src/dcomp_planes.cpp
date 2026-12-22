#include "dcomp_host_internal.h"

#include <algorithm>
#include <cmath>
#include <new>

static IDCompositionVisual2* layer_root_for(DcompWindow* win, DcompPlaneLayer layer) {
    return (layer == DCOMP_PLANE_OVERLAY) ? win->overlay_root_visual.Get() : win->underlay_root_visual.Get();
}

static std::vector<DcompPlane*>& plane_list_for(DcompWindow* win, DcompPlaneLayer layer) {
    return (layer == DCOMP_PLANE_OVERLAY) ? win->overlay_planes : win->underlay_planes;
}

// A plane is in the tree only while it is visible and has bounds. Without a visual (graphics gone or being
// recreated) only the flags change; the rebuild applies them.
static DcompResult update_attachment(DcompPlane* plane) {
    const bool want = plane->visible && plane->has_bounds;
    if (!plane->visual || want == plane->attached) return DCOMP_OK;

    IDCompositionVisual2* root = layer_root_for(plane->owner, plane->layer);
    if (!want) {
        if (FAILED(root->RemoveVisual(plane->visual.Get()))) return DCOMP_ERR_DCOMP;
        plane->attached = false;
        return DCOMP_OK;
    }
    // Plane lists are kept sorted by z_order, with creation order breaking ties.
    IDCompositionVisual* below = nullptr;
    for (DcompPlane* other : plane_list_for(plane->owner, plane->layer)) {
        if (other == plane) break;
        if (other->attached) below = other->visual.Get();
    }
    // insertAbove = TRUE with a null reference means "above no sibling", i.e. at the bottom.
    if (FAILED(root->AddVisual(plane->visual.Get(), TRUE, below))) return DCOMP_ERR_DCOMP;
    plane->attached = true;
    return DCOMP_OK;
}

static HRESULT apply_plane_geometry(DcompPlane* plane) {
    if (!plane->visual || !plane->has_bounds) return S_OK;

    const float x = plane->bounds_x;
    const float y = plane->bounds_y;
    const float w = std::max(0.0f, plane->bounds_w);
    const float h = std::max(0.0f, plane->bounds_h);
    const float sx = (plane->content_width_px > 0 && w > 0.0f) ? w / static_cast<float>(plane->content_width_px) : 1.0f;
    const float sy = (plane->content_height_px > 0 && h > 0.0f) ? h / static_cast<float>(plane->content_height_px) : 1.0f;

    D2D_MATRIX_3X2_F transform{};
    transform._11 = sx;
    transform._22 = sy;
    transform._31 = x;
    transform._32 = y;
    HRESULT hr = plane->visual->SetTransform(transform);
    if (FAILED(hr)) return hr;

    // The visual's transform also applies to its clip, so the clip is expressed in content pixels.
    const float cl = std::max(plane->clip_l, x);
    const float ct = std::max(plane->clip_t, y);
    const float cr = std::min(plane->clip_r, x + w);
    const float cb = std::min(plane->clip_b, y + h);
    D2D_RECT_F clip{};
    if (cr > cl && cb > ct) {
        clip = D2D_RECT_F{(cl - x) / sx, (ct - y) / sy, (cr - x) / sx, (cb - y) / sy};
    }
    return plane->visual->SetClip(clip);
}

static HRESULT create_plane_visual(DcompWindow* win, DcompPlane* plane) {
    HRESULT hr = win->dcomp_device->CreateVisual(&plane->visual);
    if (FAILED(hr)) return hr;
    // The tree default is nearest neighbor, which is unusable for scaled video.
    hr = plane->visual->SetBitmapInterpolationMode(DCOMPOSITION_BITMAP_INTERPOLATION_MODE_LINEAR);
    if (FAILED(hr)) return hr;
    return apply_plane_geometry(plane);
}

static void release_plane_visual(DcompWindow* win, DcompPlane* plane) {
    if (plane->visual) {
        plane->visual->SetContent(nullptr);
        plane->visual->RemoveAllVisuals();
        if (plane->attached) {
            layer_root_for(win, plane->layer)->RemoveVisual(plane->visual.Get());
        }
        plane->visual.Reset();
    }
    plane->attached = false;
}

// Plane content belongs to the outgoing device and is dropped; owners re-attach after recreation.
void dcomp_planes_detach_all(DcompWindow* win) {
    for (DcompPlane* p : win->underlay_planes) release_plane_visual(win, p);
    for (DcompPlane* p : win->overlay_planes) release_plane_visual(win, p);
}

void dcomp_planes_orphan_all(DcompWindow* win) {
    dcomp_planes_detach_all(win);
    for (DcompPlane* p : win->underlay_planes) p->owner = nullptr;
    for (DcompPlane* p : win->overlay_planes) p->owner = nullptr;
    win->underlay_planes.clear();
    win->overlay_planes.clear();
}

DcompResult dcomp_planes_rebuild_visual_tree(DcompWindow* win) {
    for (std::vector<DcompPlane*>* list : {&win->underlay_planes, &win->overlay_planes}) {
        for (DcompPlane* p : *list) {
            if (FAILED(create_plane_visual(win, p))) return DCOMP_ERR_DCOMP;
            DcompResult res = update_attachment(p);
            if (res != DCOMP_OK) return res;
        }
    }
    return DCOMP_OK;
}

extern "C" {

DCOMP_API DcompResult dcomp_plane_create(DcompWindow* win, int32_t layer, int32_t z_order, DcompPlane** out_plane) {
    if (!win || !out_plane || !win->dcomp_device) {
        return DCOMP_ERR_INVALID_ARG;
    }
    *out_plane = nullptr;

    auto* plane = new (std::nothrow) DcompPlane();
    if (!plane) return DCOMP_ERR_OUT_OF_MEMORY;
    plane->owner = win;
    plane->layer = (layer == DCOMP_PLANE_OVERLAY) ? DCOMP_PLANE_OVERLAY : DCOMP_PLANE_UNDERLAY;
    plane->z_order = z_order;

    auto& list = plane_list_for(win, plane->layer);
    list.insert(
        std::upper_bound(list.begin(), list.end(), z_order,
                         [](int32_t z, const DcompPlane* other) { return z < other->z_order; }),
        plane
    );

    if (FAILED(create_plane_visual(win, plane))) {
        dcomp_plane_destroy(plane);
        return DCOMP_ERR_DCOMP;
    }
    *out_plane = plane;
    return DCOMP_OK;
}

// Takes effect with the next commit, together with the frame that no longer shows the plane.
DCOMP_API void dcomp_plane_destroy(DcompPlane* plane) {
    if (!plane) return;
    if (DcompWindow* win = plane->owner) {
        release_plane_visual(win, plane);
        auto& list = plane_list_for(win, plane->layer);
        list.erase(std::remove(list.begin(), list.end(), plane), list.end());
    }
    delete plane;
}

DCOMP_API DcompResult dcomp_plane_set_content_swapchain(DcompPlane* plane, uint64_t idxgi_swapchain_ptr) {
    if (!plane) return DCOMP_ERR_INVALID_ARG;
    if (!plane->visual) {
        // No graphics (mid-recreation or window gone): there is no content left to clear.
        return idxgi_swapchain_ptr == 0 ? DCOMP_OK : DCOMP_ERR_INVALID_ARG;
    }
    HRESULT hr = plane->visual->SetContent(u64_to_ptr<IUnknown>(idxgi_swapchain_ptr));
    return SUCCEEDED(hr) ? DCOMP_OK : DCOMP_ERR_DCOMP;
}

DCOMP_API DcompResult dcomp_plane_set_content_size(DcompPlane* plane, uint32_t width_px, uint32_t height_px) {
    if (!plane || (width_px == 0) != (height_px == 0)) return DCOMP_ERR_INVALID_ARG;
    plane->content_width_px = width_px;
    plane->content_height_px = height_px;
    return SUCCEEDED(apply_plane_geometry(plane)) ? DCOMP_OK : DCOMP_ERR_DCOMP;
}

DCOMP_API DcompResult dcomp_plane_set_bounds(
    DcompPlane* plane,
    float x,
    float y,
    float width,
    float height,
    float clip_left,
    float clip_top,
    float clip_right,
    float clip_bottom
) {
    if (!plane) return DCOMP_ERR_INVALID_ARG;
    for (float v : {x, y, width, height, clip_left, clip_top, clip_right, clip_bottom}) {
        if (!std::isfinite(v)) return DCOMP_ERR_INVALID_ARG;
    }
    plane->has_bounds = true;
    plane->bounds_x = x;
    plane->bounds_y = y;
    plane->bounds_w = width;
    plane->bounds_h = height;
    plane->clip_l = clip_left;
    plane->clip_t = clip_top;
    plane->clip_r = clip_right;
    plane->clip_b = clip_bottom;
    if (FAILED(apply_plane_geometry(plane))) return DCOMP_ERR_DCOMP;
    return update_attachment(plane);
}

DCOMP_API DcompResult dcomp_plane_set_visible(DcompPlane* plane, int32_t visible) {
    if (!plane || !plane->owner) return DCOMP_ERR_INVALID_ARG;
    plane->visible = visible != 0;
    return update_attachment(plane);
}

DCOMP_API uint64_t dcomp_plane_get_native_visual(DcompPlane* plane) {
    return plane ? ptr_to_u64(plane->visual.Get()) : 0;
}

} // extern "C"
