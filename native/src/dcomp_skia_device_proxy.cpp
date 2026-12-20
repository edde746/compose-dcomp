#include "dcomp_host_internal.h"

#include <atomic>
#include <utility>
#include <vector>

namespace {

// Private internal GUID used strictly within dcomp_host.dll to unwrap NonShaderVisibleDescriptorHeapProxy
// back to its real ID3D12DescriptorHeap* when forwarded to MakeResident / Evict / CreateSharedHandle.
// {4A72D98E-2A77-4F8A-8F6D-8477B14A63B1}
static constexpr GUID kIidUnwrapInnerHeap = {
    0x4a72d98e, 0x2a77, 0x4f8a, {0x8f, 0x6d, 0x84, 0x77, 0xb1, 0x4a, 0x63, 0xb1}
};

class SkiaD3D12DeviceProxy;

// Wraps non-shader-visible ID3D12DescriptorHeap objects created by Skia's Ganesh D3D12 backend.
// Upstream Skia calls GetGPUDescriptorHandleForHeapStart() unconditionally in GrD3DDescriptorHeap::Make()
// even for RTV/DSV heaps, which triggers D3D12 Debug Layer error 1315 on Windows 11.
// Non-shader-visible heaps are never passed to ID3D12GraphicsCommandList::SetDescriptorHeaps;
// returning {0} avoids the invalid runtime call while delegating every valid method directly.
class NonShaderVisibleDescriptorHeapProxy final : public ID3D12DescriptorHeap {
public:
    NonShaderVisibleDescriptorHeapProxy(
        ComPtr<ID3D12DescriptorHeap> inner,
        ComPtr<ID3D12Device> parent_proxy
    ) : inner_(std::move(inner)), parent_proxy_(std::move(parent_proxy)) {}

    ~NonShaderVisibleDescriptorHeapProxy() = default;

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppvObject) override {
        if (!ppvObject) return E_POINTER;
        *ppvObject = nullptr;
        if (riid == kIidUnwrapInnerHeap) {
            inner_->AddRef();
            *ppvObject = inner_.Get();
            return S_OK;
        }
        if (riid == __uuidof(IUnknown) ||
            riid == __uuidof(ID3D12Object) ||
            riid == __uuidof(ID3D12DeviceChild) ||
            riid == __uuidof(ID3D12Pageable) ||
            riid == __uuidof(ID3D12DescriptorHeap)) {
            AddRef();
            *ppvObject = static_cast<ID3D12DescriptorHeap*>(this);
            return S_OK;
        }
        return E_NOINTERFACE;
    }

    ULONG STDMETHODCALLTYPE AddRef() override {
        return ref_count_.fetch_add(1, std::memory_order_relaxed) + 1;
    }

    ULONG STDMETHODCALLTYPE Release() override {
        const ULONG n = ref_count_.fetch_sub(1, std::memory_order_acq_rel) - 1;
        if (n == 0) {
            delete this;
        }
        return n;
    }

    HRESULT STDMETHODCALLTYPE GetPrivateData(REFGUID guid, UINT* pDataSize, void* pData) override {
        return inner_->GetPrivateData(guid, pDataSize, pData);
    }

    HRESULT STDMETHODCALLTYPE SetPrivateData(REFGUID guid, UINT DataSize, const void* pData) override {
        return inner_->SetPrivateData(guid, DataSize, pData);
    }

    HRESULT STDMETHODCALLTYPE SetPrivateDataInterface(REFGUID guid, const IUnknown* pData) override {
        return inner_->SetPrivateDataInterface(guid, pData);
    }

    HRESULT STDMETHODCALLTYPE SetName(LPCWSTR Name) override {
        return inner_->SetName(Name);
    }

    HRESULT STDMETHODCALLTYPE GetDevice(REFIID riid, void** ppvDevice) override {
        if (parent_proxy_) {
            return parent_proxy_->QueryInterface(riid, ppvDevice);
        }
        return inner_->GetDevice(riid, ppvDevice);
    }

    D3D12_DESCRIPTOR_HEAP_DESC STDMETHODCALLTYPE GetDesc() override {
        return inner_->GetDesc();
    }

    D3D12_CPU_DESCRIPTOR_HANDLE STDMETHODCALLTYPE GetCPUDescriptorHandleForHeapStart() override {
        return inner_->GetCPUDescriptorHandleForHeapStart();
    }

    D3D12_GPU_DESCRIPTOR_HANDLE STDMETHODCALLTYPE GetGPUDescriptorHandleForHeapStart() override {
        return D3D12_GPU_DESCRIPTOR_HANDLE{0};
    }

private:
    ComPtr<ID3D12DescriptorHeap> inner_;
    ComPtr<ID3D12Device> parent_proxy_;
    std::atomic<ULONG> ref_count_{1};
};

// Unwraps an object if it is our NonShaderVisibleDescriptorHeapProxy, otherwise returns it unchanged.
// Returned pointer is borrowed (lifetime kept alive by caller's object or `keep_alive` holder).
static ID3D12Pageable* unwrap_pageable(ID3D12Pageable* obj, std::vector<ComPtr<ID3D12DescriptorHeap>>& keep_alive) {
    if (!obj) return nullptr;
    ComPtr<ID3D12DescriptorHeap> raw;
    if (SUCCEEDED(obj->QueryInterface(kIidUnwrapInnerHeap, reinterpret_cast<void**>(raw.GetAddressOf())))) {
        ID3D12Pageable* res = raw.Get();
        keep_alive.push_back(std::move(raw));
        return res;
    }
    return obj;
}

static ID3D12DeviceChild* unwrap_device_child(ID3D12DeviceChild* obj, ComPtr<ID3D12DescriptorHeap>& keep_alive) {
    if (!obj) return nullptr;
    if (SUCCEEDED(obj->QueryInterface(kIidUnwrapInnerHeap, reinterpret_cast<void**>(keep_alive.GetAddressOf())))) {
        return keep_alive.Get();
    }
    return obj;
}

// Thin COM proxy around ID3D12Device passed exclusively to Skiko's DirectContext.makeDirect3D().
// Corrects two upstream Skiko 0.156.1 / Skia Ganesh D3D12 spec violations at the root:
//   1. Skiko's BackendRenderTarget.makeDirect3D leaves GrD3DTextureResourceInfo::fSampleQualityPattern
//      at DXGI_STANDARD_MULTISAMPLE_QUALITY_PATTERN (0xFFFFFFFF) even when SampleCount == 1,
//      causing invalid PSOs (D3D12 error 614). We normalize SampleDesc.Quality = 0 when Count <= 1.
//   2. Skia calls GetGPUDescriptorHandleForHeapStart() on non-shader-visible RTV/DSV heaps
//      (D3D12 error 1315). We wrap non-shader-visible heaps with NonShaderVisibleDescriptorHeapProxy.
// Strict COM identity: unknown/newer ID3D12Device1..14 IIDs return E_NOINTERFACE rather than
// leaking unwrapped `inner_` pointers that would bypass the proxy or break IUnknown identity.
class SkiaD3D12DeviceProxy final : public ID3D12Device {
public:
    explicit SkiaD3D12DeviceProxy(ComPtr<ID3D12Device> inner)
        : inner_(std::move(inner)) {}

    ~SkiaD3D12DeviceProxy() = default;

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppvObject) override {
        if (!ppvObject) return E_POINTER;
        *ppvObject = nullptr;
        if (riid == __uuidof(IUnknown) ||
            riid == __uuidof(ID3D12Object) ||
            riid == __uuidof(ID3D12Device)) {
            AddRef();
            *ppvObject = static_cast<ID3D12Device*>(this);
            return S_OK;
        }
        return E_NOINTERFACE;
    }

    ULONG STDMETHODCALLTYPE AddRef() override {
        return ref_count_.fetch_add(1, std::memory_order_relaxed) + 1;
    }

    ULONG STDMETHODCALLTYPE Release() override {
        const ULONG n = ref_count_.fetch_sub(1, std::memory_order_acq_rel) - 1;
        if (n == 0) {
            delete this;
        }
        return n;
    }

    HRESULT STDMETHODCALLTYPE GetPrivateData(REFGUID guid, UINT* pDataSize, void* pData) override {
        return inner_->GetPrivateData(guid, pDataSize, pData);
    }

    HRESULT STDMETHODCALLTYPE SetPrivateData(REFGUID guid, UINT DataSize, const void* pData) override {
        return inner_->SetPrivateData(guid, DataSize, pData);
    }

    HRESULT STDMETHODCALLTYPE SetPrivateDataInterface(REFGUID guid, const IUnknown* pData) override {
        return inner_->SetPrivateDataInterface(guid, pData);
    }

    HRESULT STDMETHODCALLTYPE SetName(LPCWSTR Name) override {
        return inner_->SetName(Name);
    }

    UINT STDMETHODCALLTYPE GetNodeCount() override {
        return inner_->GetNodeCount();
    }

    HRESULT STDMETHODCALLTYPE CreateCommandQueue(
        const D3D12_COMMAND_QUEUE_DESC* pDesc,
        REFIID riid,
        void** ppCommandQueue
    ) override {
        return inner_->CreateCommandQueue(pDesc, riid, ppCommandQueue);
    }

    HRESULT STDMETHODCALLTYPE CreateCommandAllocator(
        D3D12_COMMAND_LIST_TYPE type,
        REFIID riid,
        void** ppCommandAllocator
    ) override {
        return inner_->CreateCommandAllocator(type, riid, ppCommandAllocator);
    }

    HRESULT STDMETHODCALLTYPE CreateGraphicsPipelineState(
        const D3D12_GRAPHICS_PIPELINE_STATE_DESC* pDesc,
        REFIID riid,
        void** ppPipelineState
    ) override {
        if (pDesc && pDesc->SampleDesc.Count <= 1 && pDesc->SampleDesc.Quality != 0) {
            D3D12_GRAPHICS_PIPELINE_STATE_DESC fixed = *pDesc;
            fixed.SampleDesc.Count = 1;
            fixed.SampleDesc.Quality = 0;
            return inner_->CreateGraphicsPipelineState(&fixed, riid, ppPipelineState);
        }
        return inner_->CreateGraphicsPipelineState(pDesc, riid, ppPipelineState);
    }

    HRESULT STDMETHODCALLTYPE CreateComputePipelineState(
        const D3D12_COMPUTE_PIPELINE_STATE_DESC* pDesc,
        REFIID riid,
        void** ppPipelineState
    ) override {
        return inner_->CreateComputePipelineState(pDesc, riid, ppPipelineState);
    }

    HRESULT STDMETHODCALLTYPE CreateCommandList(
        UINT nodeMask,
        D3D12_COMMAND_LIST_TYPE type,
        ID3D12CommandAllocator* pCommandAllocator,
        ID3D12PipelineState* pInitialState,
        REFIID riid,
        void** ppCommandList
    ) override {
        return inner_->CreateCommandList(nodeMask, type, pCommandAllocator, pInitialState, riid, ppCommandList);
    }

    HRESULT STDMETHODCALLTYPE CheckFeatureSupport(
        D3D12_FEATURE Feature,
        void* pFeatureSupportData,
        UINT FeatureSupportDataSize
    ) override {
        return inner_->CheckFeatureSupport(Feature, pFeatureSupportData, FeatureSupportDataSize);
    }

    HRESULT STDMETHODCALLTYPE CreateDescriptorHeap(
        const D3D12_DESCRIPTOR_HEAP_DESC* pDescriptorHeapDesc,
        REFIID riid,
        void** ppvHeap
    ) override {
        if (pDescriptorHeapDesc && ppvHeap &&
            (pDescriptorHeapDesc->Flags & D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE) == 0 &&
            (riid == __uuidof(IUnknown) ||
             riid == __uuidof(ID3D12Object) ||
             riid == __uuidof(ID3D12DeviceChild) ||
             riid == __uuidof(ID3D12Pageable) ||
             riid == __uuidof(ID3D12DescriptorHeap))) {
            ComPtr<ID3D12DescriptorHeap> inner_heap;
            HRESULT hr = inner_->CreateDescriptorHeap(pDescriptorHeapDesc, IID_PPV_ARGS(&inner_heap));
            if (FAILED(hr)) {
                *ppvHeap = nullptr;
                return hr;
            }
            ComPtr<ID3D12Device> self_ref(this);
            auto* proxy = new (std::nothrow) NonShaderVisibleDescriptorHeapProxy(std::move(inner_heap), std::move(self_ref));
            if (!proxy) {
                *ppvHeap = nullptr;
                return E_OUTOFMEMORY;
            }
            hr = proxy->QueryInterface(riid, ppvHeap);
            proxy->Release();
            return hr;
        }
        return inner_->CreateDescriptorHeap(pDescriptorHeapDesc, riid, ppvHeap);
    }

    UINT STDMETHODCALLTYPE GetDescriptorHandleIncrementSize(
        D3D12_DESCRIPTOR_HEAP_TYPE DescriptorHeapType
    ) override {
        return inner_->GetDescriptorHandleIncrementSize(DescriptorHeapType);
    }

    HRESULT STDMETHODCALLTYPE CreateRootSignature(
        UINT nodeMask,
        const void* pBlobWithRootSignature,
        SIZE_T blobLengthInBytes,
        REFIID riid,
        void** ppvRootSignature
    ) override {
        return inner_->CreateRootSignature(nodeMask, pBlobWithRootSignature, blobLengthInBytes, riid, ppvRootSignature);
    }

    void STDMETHODCALLTYPE CreateConstantBufferView(
        const D3D12_CONSTANT_BUFFER_VIEW_DESC* pDesc,
        D3D12_CPU_DESCRIPTOR_HANDLE DestDescriptor
    ) override {
        inner_->CreateConstantBufferView(pDesc, DestDescriptor);
    }

    void STDMETHODCALLTYPE CreateShaderResourceView(
        ID3D12Resource* pResource,
        const D3D12_SHADER_RESOURCE_VIEW_DESC* pDesc,
        D3D12_CPU_DESCRIPTOR_HANDLE DestDescriptor
    ) override {
        inner_->CreateShaderResourceView(pResource, pDesc, DestDescriptor);
    }

    void STDMETHODCALLTYPE CreateUnorderedAccessView(
        ID3D12Resource* pResource,
        ID3D12Resource* pCounterResource,
        const D3D12_UNORDERED_ACCESS_VIEW_DESC* pDesc,
        D3D12_CPU_DESCRIPTOR_HANDLE DestDescriptor
    ) override {
        inner_->CreateUnorderedAccessView(pResource, pCounterResource, pDesc, DestDescriptor);
    }

    void STDMETHODCALLTYPE CreateRenderTargetView(
        ID3D12Resource* pResource,
        const D3D12_RENDER_TARGET_VIEW_DESC* pDesc,
        D3D12_CPU_DESCRIPTOR_HANDLE DestDescriptor
    ) override {
        inner_->CreateRenderTargetView(pResource, pDesc, DestDescriptor);
    }

    void STDMETHODCALLTYPE CreateDepthStencilView(
        ID3D12Resource* pResource,
        const D3D12_DEPTH_STENCIL_VIEW_DESC* pDesc,
        D3D12_CPU_DESCRIPTOR_HANDLE DestDescriptor
    ) override {
        inner_->CreateDepthStencilView(pResource, pDesc, DestDescriptor);
    }

    void STDMETHODCALLTYPE CreateSampler(
        const D3D12_SAMPLER_DESC* pDesc,
        D3D12_CPU_DESCRIPTOR_HANDLE DestDescriptor
    ) override {
        inner_->CreateSampler(pDesc, DestDescriptor);
    }

    void STDMETHODCALLTYPE CopyDescriptors(
        UINT NumDestDescriptorRanges,
        const D3D12_CPU_DESCRIPTOR_HANDLE* pDestDescriptorRangeStarts,
        const UINT* pDestDescriptorRangeSizes,
        UINT NumSrcDescriptorRanges,
        const D3D12_CPU_DESCRIPTOR_HANDLE* pSrcDescriptorRangeStarts,
        const UINT* pSrcDescriptorRangeSizes,
        D3D12_DESCRIPTOR_HEAP_TYPE DescriptorHeapsType
    ) override {
        inner_->CopyDescriptors(
            NumDestDescriptorRanges, pDestDescriptorRangeStarts, pDestDescriptorRangeSizes,
            NumSrcDescriptorRanges, pSrcDescriptorRangeStarts, pSrcDescriptorRangeSizes,
            DescriptorHeapsType
        );
    }

    void STDMETHODCALLTYPE CopyDescriptorsSimple(
        UINT NumDescriptors,
        D3D12_CPU_DESCRIPTOR_HANDLE DestDescriptorRangeStart,
        D3D12_CPU_DESCRIPTOR_HANDLE SrcDescriptorRangeStart,
        D3D12_DESCRIPTOR_HEAP_TYPE DescriptorHeapsType
    ) override {
        inner_->CopyDescriptorsSimple(NumDescriptors, DestDescriptorRangeStart, SrcDescriptorRangeStart, DescriptorHeapsType);
    }

    D3D12_RESOURCE_ALLOCATION_INFO STDMETHODCALLTYPE GetResourceAllocationInfo(
        UINT visibleMask,
        UINT numResourceDescs,
        const D3D12_RESOURCE_DESC* pResourceDescs
    ) override {
        return inner_->GetResourceAllocationInfo(visibleMask, numResourceDescs, pResourceDescs);
    }

    D3D12_HEAP_PROPERTIES STDMETHODCALLTYPE GetCustomHeapProperties(
        UINT nodeMask,
        D3D12_HEAP_TYPE heapType
    ) override {
        return inner_->GetCustomHeapProperties(nodeMask, heapType);
    }

    HRESULT STDMETHODCALLTYPE CreateCommittedResource(
        const D3D12_HEAP_PROPERTIES* pHeapProperties,
        D3D12_HEAP_FLAGS HeapFlags,
        const D3D12_RESOURCE_DESC* pDesc,
        D3D12_RESOURCE_STATES InitialResourceState,
        const D3D12_CLEAR_VALUE* pOptimizedClearValue,
        REFIID riidResource,
        void** ppvResource
    ) override {
        return inner_->CreateCommittedResource(
            pHeapProperties, HeapFlags, pDesc, InitialResourceState,
            pOptimizedClearValue, riidResource, ppvResource
        );
    }

    HRESULT STDMETHODCALLTYPE CreateHeap(
        const D3D12_HEAP_DESC* pDesc,
        REFIID riid,
        void** ppvHeap
    ) override {
        return inner_->CreateHeap(pDesc, riid, ppvHeap);
    }

    HRESULT STDMETHODCALLTYPE CreatePlacedResource(
        ID3D12Heap* pHeap,
        UINT64 HeapOffset,
        const D3D12_RESOURCE_DESC* pDesc,
        D3D12_RESOURCE_STATES InitialState,
        const D3D12_CLEAR_VALUE* pOptimizedClearValue,
        REFIID riid,
        void** ppvResource
    ) override {
        return inner_->CreatePlacedResource(
            pHeap, HeapOffset, pDesc, InitialState, pOptimizedClearValue, riid, ppvResource
        );
    }

    HRESULT STDMETHODCALLTYPE CreateReservedResource(
        const D3D12_RESOURCE_DESC* pDesc,
        D3D12_RESOURCE_STATES InitialState,
        const D3D12_CLEAR_VALUE* pOptimizedClearValue,
        REFIID riid,
        void** ppvResource
    ) override {
        return inner_->CreateReservedResource(pDesc, InitialState, pOptimizedClearValue, riid, ppvResource);
    }

    HRESULT STDMETHODCALLTYPE CreateSharedHandle(
        ID3D12DeviceChild* pObject,
        const SECURITY_ATTRIBUTES* pAttributes,
        DWORD Access,
        LPCWSTR Name,
        HANDLE* pHandle
    ) override {
        ComPtr<ID3D12DescriptorHeap> keep_alive;
        ID3D12DeviceChild* raw = unwrap_device_child(pObject, keep_alive);
        return inner_->CreateSharedHandle(raw, pAttributes, Access, Name, pHandle);
    }

    HRESULT STDMETHODCALLTYPE OpenSharedHandle(
        HANDLE NTHandle,
        REFIID riid,
        void** ppvObj
    ) override {
        return inner_->OpenSharedHandle(NTHandle, riid, ppvObj);
    }

    HRESULT STDMETHODCALLTYPE OpenSharedHandleByName(
        LPCWSTR Name,
        DWORD Access,
        HANDLE* pNTHandle
    ) override {
        return inner_->OpenSharedHandleByName(Name, Access, pNTHandle);
    }

    HRESULT STDMETHODCALLTYPE MakeResident(
        UINT NumObjects,
        ID3D12Pageable* const* ppObjects
    ) override {
        if (!ppObjects || NumObjects == 0) {
            return inner_->MakeResident(NumObjects, ppObjects);
        }
        std::vector<ID3D12Pageable*> unwrapped(NumObjects);
        std::vector<ComPtr<ID3D12DescriptorHeap>> keep_alive;
        for (UINT i = 0; i < NumObjects; ++i) {
            unwrapped[i] = unwrap_pageable(ppObjects[i], keep_alive);
        }
        return inner_->MakeResident(NumObjects, unwrapped.data());
    }

    HRESULT STDMETHODCALLTYPE Evict(
        UINT NumObjects,
        ID3D12Pageable* const* ppObjects
    ) override {
        if (!ppObjects || NumObjects == 0) {
            return inner_->Evict(NumObjects, ppObjects);
        }
        std::vector<ID3D12Pageable*> unwrapped(NumObjects);
        std::vector<ComPtr<ID3D12DescriptorHeap>> keep_alive;
        for (UINT i = 0; i < NumObjects; ++i) {
            unwrapped[i] = unwrap_pageable(ppObjects[i], keep_alive);
        }
        return inner_->Evict(NumObjects, unwrapped.data());
    }

    HRESULT STDMETHODCALLTYPE CreateFence(
        UINT64 InitialValue,
        D3D12_FENCE_FLAGS Flags,
        REFIID riid,
        void** ppFence
    ) override {
        return inner_->CreateFence(InitialValue, Flags, riid, ppFence);
    }

    HRESULT STDMETHODCALLTYPE GetDeviceRemovedReason() override {
        return inner_->GetDeviceRemovedReason();
    }

    void STDMETHODCALLTYPE GetCopyableFootprints(
        const D3D12_RESOURCE_DESC* pResourceDesc,
        UINT FirstSubresource,
        UINT NumSubresources,
        UINT64 BaseOffset,
        D3D12_PLACED_SUBRESOURCE_FOOTPRINT* pLayouts,
        UINT* pNumRows,
        UINT64* pRowSizeInBytes,
        UINT64* pTotalBytes
    ) override {
        inner_->GetCopyableFootprints(
            pResourceDesc, FirstSubresource, NumSubresources, BaseOffset,
            pLayouts, pNumRows, pRowSizeInBytes, pTotalBytes
        );
    }

    HRESULT STDMETHODCALLTYPE CreateQueryHeap(
        const D3D12_QUERY_HEAP_DESC* pDesc,
        REFIID riid,
        void** ppvHeap
    ) override {
        return inner_->CreateQueryHeap(pDesc, riid, ppvHeap);
    }

    HRESULT STDMETHODCALLTYPE SetStablePowerState(BOOL Enable) override {
        return inner_->SetStablePowerState(Enable);
    }

    HRESULT STDMETHODCALLTYPE CreateCommandSignature(
        const D3D12_COMMAND_SIGNATURE_DESC* pDesc,
        ID3D12RootSignature* pRootSignature,
        REFIID riid,
        void** ppvCommandSignature
    ) override {
        return inner_->CreateCommandSignature(pDesc, pRootSignature, riid, ppvCommandSignature);
    }

    void STDMETHODCALLTYPE GetResourceTiling(
        ID3D12Resource* pTiledResource,
        UINT* pNumTilesForEntireResource,
        D3D12_PACKED_MIP_INFO* pPackedMipDesc,
        D3D12_TILE_SHAPE* pStandardTileShapeForNonOpaqueMip,
        UINT* pNumSubresourceTilings,
        UINT FirstSubresourceTilingToGet,
        D3D12_SUBRESOURCE_TILING* pSubresourceTilingsForNonOpaqueMip
    ) override {
        inner_->GetResourceTiling(
            pTiledResource, pNumTilesForEntireResource, pPackedMipDesc,
            pStandardTileShapeForNonOpaqueMip, pNumSubresourceTilings,
            FirstSubresourceTilingToGet, pSubresourceTilingsForNonOpaqueMip
        );
    }

    LUID STDMETHODCALLTYPE GetAdapterLuid() override {
        return inner_->GetAdapterLuid();
    }

private:
    ComPtr<ID3D12Device> inner_;
    std::atomic<ULONG> ref_count_{1};
};

} // namespace

ID3D12Device* dcomp_create_skia_device_proxy(ID3D12Device* real_device) {
    if (!real_device) return nullptr;
    ComPtr<ID3D12Device> holder(real_device);
    return new (std::nothrow) SkiaD3D12DeviceProxy(std::move(holder));
}
