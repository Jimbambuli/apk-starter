// Graphics buffers of this process for AOSP's libui: IAllocator and IMapper 5 (see wegc_gralloc_* below).
// A buffer the GPU uses is a linear dmabuf of gbm on the render node of the display, any other a memfd; both can be mapped (not
// the frames of EGL's window surfaces, which Mesa makes: wegc_wrap), go
// to other processes as file descriptors and carry what EGL, Vulkan, VA-API and the compositor need (include/wegc_gralloc.h).
// The metadata (dataspace, ...) is in a memfd of its own, shared with every process that has the buffer.
#include <aidl/android/hardware/graphics/allocator/AllocationError.h>
#include <aidl/android/hardware/graphics/allocator/BnAllocator.h>
#include <aidl/android/hardware/graphics/common/StandardMetadataType.h>
#include <aidlcommonsupport/NativeHandle.h>
#include <android/hardware/graphics/mapper/utils/IMapperMetadataTypes.h>
#include <android/hardware/graphics/mapper/utils/IMapperProvider.h>
#include <android/hardware_buffer.h>
#include <gralloctypes/Gralloc4.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/types.h>
#include <poll.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <system/graphics.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <map>
#include <mutex>

#include "wegc_gralloc.h"
#include "wegc_wl.h"

// linux/dma-buf.h, which the host toolchain's headers lack
struct dma_buf_sync { __u64 flags; };
#define DMA_BUF_SYNC_READ (1 << 0)
#define DMA_BUF_SYNC_WRITE (2 << 0)
#define DMA_BUF_SYNC_START (0 << 2)
#define DMA_BUF_SYNC_END (1 << 2)
#define DMA_BUF_IOCTL_SYNC _IOW('b', 0, struct dma_buf_sync)

// ... and memfds (glibc 2.17)
#ifndef F_ADD_SEALS
#define F_ADD_SEALS 1033
#define F_GET_SEALS 1034
#define F_SEAL_SEAL 1
#define F_SEAL_SHRINK 2
#define F_SEAL_GROW 4
#endif
#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 1u
#define MFD_ALLOW_SEALING 2u
#endif

void* wegc_gbm_device();   // libwegc_gl

using namespace aidl::android::hardware::graphics::allocator;
using namespace aidl::android::hardware::graphics::common;
using namespace ::android::hardware::graphics::mapper;
using ::vendor::mapper::IMapperProvider;
using ::vendor::mapper::IMapperV5Impl;

namespace {

constexpr uint32_t fourcc(char a, char b, char c, char d) {
    return static_cast<uint32_t>(a) | static_cast<uint32_t>(b) << 8 | static_cast<uint32_t>(c) << 16 | static_cast<uint32_t>(d) << 24;
}

// ---- gbm (Mesa), loaded with the first buffer of the GPU ----
struct Gbm {
    void* device = nullptr;
    void* (*boCreate)(void*, uint32_t, uint32_t, uint32_t, uint32_t) = nullptr;
    void (*boDestroy)(void*) = nullptr;
    int (*boGetFd)(void*) = nullptr;
    uint32_t (*boGetStride)(void*) = nullptr;

    Gbm() {
        device = wegc_gbm_device();
        void* lib = device ? dlopen("libgbm.so.1", RTLD_NOW) : nullptr;
        if (!lib) return;
        boCreate = reinterpret_cast<decltype(boCreate)>(dlsym(lib, "gbm_bo_create"));
        boDestroy = reinterpret_cast<decltype(boDestroy)>(dlsym(lib, "gbm_bo_destroy"));
        boGetFd = reinterpret_cast<decltype(boGetFd)>(dlsym(lib, "gbm_bo_get_fd"));
        boGetStride = reinterpret_cast<decltype(boGetStride)>(dlsym(lib, "gbm_bo_get_stride"));
    }
    static Gbm& get() {
        static Gbm* gbm = new Gbm();
        return *gbm;
    }
    // a dmabuf of `height` rows of `width` pixels
    int alloc(uint32_t width, uint32_t height, uint32_t format, uint32_t* pitch) {
        constexpr uint32_t kUseRendering = 1 << 2, kUseLinear = 1 << 4;
        void* bo = device ? boCreate(device, width, height, format, kUseRendering | kUseLinear) : nullptr;
        if (!bo && device) bo = boCreate(device, width, height, format, kUseLinear);   // one to sample from
        if (!bo) return -1;
        *pitch = boGetStride(bo);
        int fd = boGetFd(bo);
        boDestroy(bo);   // the fd holds the memory
        return fd;
    }
};

// ---- formats ----
struct Format {
    uint32_t format;
    uint32_t fourcc;   // 0: not for the GPU
    uint32_t bytes;    // per pixel (first plane)
    enum { PACKED, SEMI_VU, SEMI_UV, PLANAR } layout = PACKED;
};
constexpr uint32_t kYcbcrP010 = 0x36;
const Format kFormats[] = {
        {AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM, fourcc('A', 'B', '2', '4'), 4},
        {AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM, fourcc('X', 'B', '2', '4'), 4},
        {AHARDWAREBUFFER_FORMAT_R8G8B8_UNORM, 0, 3},
        {AHARDWAREBUFFER_FORMAT_R5G6B5_UNORM, fourcc('R', 'G', '1', '6'), 2},
        {HAL_PIXEL_FORMAT_BGRA_8888, fourcc('A', 'R', '2', '4'), 4},
        {AHARDWAREBUFFER_FORMAT_R16G16B16A16_FLOAT, fourcc('A', 'B', '4', 'H'), 8},
        {AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM, fourcc('A', 'B', '3', '0'), 4},
        {AHARDWAREBUFFER_FORMAT_R8_UNORM, fourcc('R', '8', ' ', ' '), 1},
        {AHARDWAREBUFFER_FORMAT_BLOB, 0, 1},
        {HAL_PIXEL_FORMAT_IMPLEMENTATION_DEFINED, fourcc('A', 'B', '2', '4'), 4},
        {HAL_PIXEL_FORMAT_RAW16, 0, 2},
        {HAL_PIXEL_FORMAT_Y8, 0, 1},
        {HAL_PIXEL_FORMAT_Y16, 0, 2},
        {HAL_PIXEL_FORMAT_YCBCR_420_888, fourcc('N', 'V', '2', '1'), 1, Format::SEMI_VU},
        {HAL_PIXEL_FORMAT_YCRCB_420_SP, fourcc('N', 'V', '2', '1'), 1, Format::SEMI_VU},
        {kYcbcrP010, fourcc('P', '0', '1', '0'), 2, Format::SEMI_UV},
        {WEGC_FORMAT_NV12, fourcc('N', 'V', '1', '2'), 1, Format::SEMI_UV},
        {HAL_PIXEL_FORMAT_YV12, fourcc('Y', 'V', '1', '2'), 1, Format::PLANAR},
};
const Format* formatOf(uint32_t f) {
    for (const Format& x : kFormats)
        if (x.format == f) return &x;
    return nullptr;
}
// of a format: its own, or one of EGL's configs
bool fourccOf(const Format& f, uint32_t code) {
    return code == f.fourcc || (f.format == HAL_PIXEL_FORMAT_BGRA_8888 && code == fourcc('X', 'R', '2', '4')) ||
            (f.format == AHARDWAREBUFFER_FORMAT_R16G16B16A16_FLOAT && code == fourcc('X', 'B', '4', 'H')) ||
            (f.format == AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM &&
             (code == fourcc('X', 'B', '3', '0') || code == fourcc('A', 'R', '3', '0') || code == fourcc('X', 'R', '3', '0')));
}
uint32_t align(uint32_t v, uint32_t a) { return (v + a - 1) / a * a; }

// offsets, pitches and size from width, height, layers, format and pitch[0]; false: too large
bool layout(wegc_buffer* b, const Format& f) {
    const uint64_t rows = b->height, chroma = (rows + 1) / 2;
    uint64_t y = uint64_t{b->pitch[0]} * rows, all = y;
    b->planes = 1;
    b->offset[0] = 0;
    for (int i = 1; i < WEGC_BUFFER_PLANES; i++) b->offset[i] = b->pitch[i] = 0;
    if (f.layout == Format::SEMI_VU || f.layout == Format::SEMI_UV) {
        b->planes = 2;
        b->pitch[1] = b->pitch[0];
        all = y + b->pitch[1] * chroma;
        if (all <= UINT32_MAX) b->offset[1] = static_cast<uint32_t>(y);
    } else if (f.layout == Format::PLANAR) {   // Y, Cr, Cb (ImageFormat.YV12: strides of 16 bytes)
        b->planes = 3;
        b->pitch[1] = b->pitch[2] = align(b->pitch[0] / 2, b->dmabuf ? 1 : 16);
        uint64_t c = b->pitch[1] * chroma;
        all = y + 2 * c;
        if (all <= UINT32_MAX) {
            b->offset[1] = static_cast<uint32_t>(y);
            b->offset[2] = static_cast<uint32_t>(y + c);
        }
    }
    if (all > INT32_MAX) return false;
    all *= b->layers;
    b->size = all;
    return all <= INT32_MAX;
}
uint32_t rowBytes(const Format& f, uint32_t width) {
    if (f.layout == Format::PLANAR) return align(width, 16);
    return (f.layout == Format::PACKED ? width : align(width, 2)) * f.bytes;
}

constexpr uint64_t kGpuUsage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER |
        AHARDWAREBUFFER_USAGE_GPU_CUBE_MAP | AHARDWAREBUFFER_USAGE_GPU_MIPMAP_COMPLETE;
// what no buffer here can do
constexpr uint64_t kNoUsage = AHARDWAREBUFFER_USAGE_PROTECTED_CONTENT | AHARDWAREBUFFER_USAGE_GPU_CUBE_MAP |
        AHARDWAREBUFFER_USAGE_GPU_MIPMAP_COMPLETE | AHARDWAREBUFFER_USAGE_SENSOR_DIRECT_DATA;
// BufferUsage.aidl: what there is
constexpr uint64_t kKnownUsage = 0xfffull | 1 << 12 /* CURSOR..FRONT_BUFFER */ | 0xfffff000ull | 0xffffull << 48 | 0xfull << 32;

bool describe(const BufferDescriptorInfo& d, wegc_buffer* b, const Format** format) {
    const uint64_t usage = static_cast<uint64_t>(d.usage);
    const Format* f = formatOf(static_cast<uint32_t>(d.format));
    if (!f || d.width <= 0 || d.height <= 0 || d.layerCount <= 0 || !d.additionalOptions.empty() || d.reservedSize != 0) return false;
    if ((usage & kNoUsage) || (usage & ~kKnownUsage)) return false;
    if (usage & kGpuUsage) {
        if (!f->fourcc || d.layerCount != 1) return false;
        if ((usage & AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER) && f->layout != Format::PACKED) return false;
    }
    if (usage & AHARDWAREBUFFER_USAGE_GPU_DATA_BUFFER) return false;   // GL_EXT_external_buffer: not in Mesa
    if (d.width > 1 << 16 || d.height > 1 << 16)
        if (d.height != 1) return false;
    *b = {.magic = WEGC_BUFFER_MAGIC, .width = static_cast<uint32_t>(d.width), .height = static_cast<uint32_t>(d.height),
          .layers = static_cast<uint32_t>(d.layerCount), .format = f->format, .fourcc = f->fourcc, .usage = usage};
    if (uint64_t{b->width} * f->bytes > INT32_MAX / 2) return false;
    b->pitch[0] = rowBytes(*f, b->width);
    *format = f;
    return layout(b, *f);
}

// ---- metadata ----
struct Metadata {
    int32_t dataspace, blendMode;
    uint32_t hasSmpte, hasCta;
    Smpte2086 smpte;
    Cta861_3 cta;
    char name[128];
};
constexpr size_t kPage = 4096;
static_assert(sizeof(Metadata) <= kPage);

int sealedMemfd(const char* name, size_t size) {
    int fd = static_cast<int>(syscall(__NR_memfd_create, name, MFD_CLOEXEC | MFD_ALLOW_SEALING));
    if (fd < 0) return -1;
    if (ftruncate(fd, static_cast<off_t>(size)) != 0 || fcntl(fd, F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_SEAL) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}
// a memfd nobody can shrink under a mapping
bool sealedWith(int fd, uint64_t size) {
    int seals = fcntl(fd, F_GET_SEALS);
    return seals >= 0 && (seals & F_SEAL_SHRINK) && lseek(fd, 0, SEEK_END) >= static_cast<off_t>(size);
}

// new buffers are zero, as Android wants it of every allocator; not every kernel driver does that
// (memfds: the kernel does)
void zero(int fd, size_t size) {
    void* p = mmap(nullptr, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (p == MAP_FAILED) return;   // a driver without CPU access to it
    dma_buf_sync s = {.flags = DMA_BUF_SYNC_START | DMA_BUF_SYNC_WRITE};
    while (ioctl(fd, DMA_BUF_IOCTL_SYNC, &s) != 0 && (errno == EINTR || errno == EAGAIN)) {}
    memset(p, 0, size);
    s.flags = DMA_BUF_SYNC_END | DMA_BUF_SYNC_WRITE;
    while (ioctl(fd, DMA_BUF_IOCTL_SYNC, &s) != 0 && (errno == EINTR || errno == EAGAIN)) {}
    munmap(p, size);
}

std::atomic<uint32_t> sNextId{1};

native_handle_t* allocate(const BufferDescriptorInfo& d) {
    wegc_buffer b;
    const Format* f;
    if (!describe(d, &b, &f)) return nullptr;
    int fd = -1;
    if (b.usage & kGpuUsage) {
        uint32_t pitch = 0;
        uint32_t rows = f->layout == Format::PACKED ? b.height : b.height + align(b.height, 2) / 2;
        uint32_t code = f->layout == Format::PACKED ? f->fourcc : f->bytes == 2 ? fourcc('R', '1', '6', ' ') : fourcc('R', '8', ' ', ' ');
        // (Y'CbCr: drivers want pitches of 256 bytes for the planes of half the width, too)
        fd = Gbm::get().alloc(f->layout == Format::PACKED ? b.width : align(b.width, f->layout == Format::PLANAR ? 512 : 2), rows, code, &pitch);
        if (fd >= 0) {
            b.dmabuf = 1;
            b.pitch[0] = pitch;
            if (!layout(&b, *f) || lseek(fd, 0, SEEK_END) < static_cast<off_t>(b.size)) {
                close(fd);
                return nullptr;
            }
            zero(fd, b.size);
        } else if (Gbm::get().device) {
            return nullptr;   // not with this GPU
        }
    }
    if (fd < 0) fd = sealedMemfd("gralloc", b.size);
    int meta = fd < 0 ? -1 : sealedMemfd("gralloc-meta", kPage);
    if (meta < 0) {
        if (fd >= 0) close(fd);
        return nullptr;
    }
    b.stride = b.pitch[0] / f->bytes;
    b.id = uint64_t{static_cast<uint32_t>(getpid())} << 32 | sNextId++;
    char name[128] = {};
    memcpy(name, d.name.data(), strnlen(reinterpret_cast<const char*>(d.name.data()), std::min(d.name.size(), sizeof name - 1)));
    pwrite(meta, name, sizeof name, offsetof(Metadata, name));
    native_handle_t* h = native_handle_create(WEGC_BUFFER_FDS, WEGC_BUFFER_INTS);
    h->data[0] = fd;
    h->data[1] = meta;
    memcpy(&h->data[WEGC_BUFFER_FDS], &b, sizeof b);
    return h;
}

class Allocator : public BnAllocator {
    ndk::ScopedAStatus fail(AllocationError e) { return ndk::ScopedAStatus::fromServiceSpecificError(static_cast<int32_t>(e)); }
    ndk::ScopedAStatus allocate(const std::vector<uint8_t>&, int32_t, AllocationResult*) override { return fail(AllocationError::BAD_DESCRIPTOR); }
    ndk::ScopedAStatus allocate2(const BufferDescriptorInfo& d, int32_t count, AllocationResult* out) override {
        wegc_buffer b;
        const Format* f;
        if (!describe(d, &b, &f)) return fail(AllocationError::UNSUPPORTED);
        std::vector<native_handle_t*> all;
        for (int32_t i = 0; i < count; i++) {
            native_handle_t* h = ::allocate(d);
            if (!h) break;
            all.push_back(h);
        }
        if (static_cast<int32_t>(all.size()) == count && count > 0) {
            out->stride = static_cast<int32_t>(wegc_buffer_of(all[0])->stride);
            for (native_handle_t* h : all) out->buffers.push_back(::android::dupToAidl(h));
        }
        for (native_handle_t* h : all) {
            native_handle_close(h);
            native_handle_delete(h);
        }
        return static_cast<int32_t>(out->buffers.size()) == count ? ndk::ScopedAStatus::ok() : fail(AllocationError::NO_RESOURCES);
    }
    ndk::ScopedAStatus isSupported(const BufferDescriptorInfo& d, bool* out) override {
        wegc_buffer b;
        const Format* f;
        *out = describe(d, &b, &f);
        return ndk::ScopedAStatus::ok();
    }
    ndk::ScopedAStatus getIMapperLibrarySuffix(std::string* out) override {
        *out = "wegc";
        return ndk::ScopedAStatus::ok();
    }
};

// ---- the mapper ----
struct Imported {
    void* pixels = nullptr;
    Metadata* meta = nullptr;
    uint64_t locked = 0;   // DMA_BUF_SYNC_*
};
std::mutex sMutex;
std::map<buffer_handle_t, Imported>& imported() {
    static auto* m = new std::map<buffer_handle_t, Imported>();
    return *m;
}

// the GPU's own layout (wegc_wrap): the drivers check what they import, here only that it is within the file descriptor
bool validModified(const native_handle_t* h, const wegc_buffer* b, const Format* f) {
    if (b->dmabuf != 1 || f->layout != Format::PACKED || b->layers != 1 || b->width > 1 << 16 || b->height > 1 << 16 ||
        !b->planes || b->planes > WEGC_BUFFER_PLANES || b->stride != b->width)
        return false;
    if (fcntl(h->data[0], F_GET_SEALS) >= 0 || lseek(h->data[0], 0, SEEK_END) != static_cast<off_t>(b->size) || b->size > INT32_MAX) return false;
    for (uint32_t i = 0; i < b->planes; i++)
        if (uint64_t{b->offset[i]} + b->pitch[i] > b->size) return false;
    return sealedWith(h->data[1], kPage);
}

// the ints of a handle as another process sent them: only a layout of ours, within the file descriptor
bool valid(const native_handle_t* h) {
    const wegc_buffer* b = wegc_buffer_of(h);
    if (!b) return false;
    const Format* f = formatOf(b->format);
    if (!f || !fourccOf(*f, b->fourcc) || !b->width || !b->height || !b->layers || b->dmabuf > 1) return false;
    if (b->modifier) return validModified(h, b, f);
    if (uint64_t{b->width} * f->bytes > INT32_MAX / 2 || b->pitch[0] < rowBytes(*f, b->width) || b->pitch[0] > INT32_MAX) return false;
    wegc_buffer own = *b;
    if (!layout(&own, *f) || own.size != b->size || own.planes != b->planes || b->stride != b->pitch[0] / f->bytes ||
        memcmp(own.offset, b->offset, sizeof own.offset) != 0 || memcmp(own.pitch, b->pitch, sizeof own.pitch) != 0)
        return false;
    if (!sealedWith(h->data[1], kPage)) return false;
    return b->dmabuf ? fcntl(h->data[0], F_GET_SEALS) < 0 && lseek(h->data[0], 0, SEEK_END) >= static_cast<off_t>(b->size)
                     : sealedWith(h->data[0], b->size);
}

class Mapper final : public IMapperV5Impl {
public:
    AIMapper_Error importBuffer(const native_handle_t* handle, buffer_handle_t* out) override {
        if (!valid(handle)) return AIMAPPER_ERROR_BAD_BUFFER;
        native_handle_t* h = native_handle_clone(handle);
        if (!h) return AIMAPPER_ERROR_NO_RESOURCES;
        void* meta = mmap(nullptr, kPage, PROT_READ | PROT_WRITE, MAP_SHARED, h->data[1], 0);
        if (meta == MAP_FAILED) {
            native_handle_close(h);
            native_handle_delete(h);
            return AIMAPPER_ERROR_NO_RESOURCES;
        }
        std::lock_guard l(sMutex);
        imported()[h].meta = static_cast<Metadata*>(meta);
        *out = h;
        return AIMAPPER_ERROR_NONE;
    }
    AIMapper_Error freeBuffer(buffer_handle_t buffer) override {
        {
            std::lock_guard l(sMutex);
            auto i = imported().find(buffer);
            if (i == imported().end()) return AIMAPPER_ERROR_BAD_BUFFER;
            if (i->second.pixels) munmap(i->second.pixels, wegc_buffer_of(buffer)->size);
            munmap(i->second.meta, kPage);
            imported().erase(i);
        }
        auto* h = const_cast<native_handle_t*>(buffer);
        native_handle_close(h);
        native_handle_delete(h);
        return AIMAPPER_ERROR_NONE;
    }
    AIMapper_Error getTransportSize(buffer_handle_t buffer, uint32_t* fds, uint32_t* ints) override {
        std::lock_guard l(sMutex);
        if (!imported().count(buffer)) return AIMAPPER_ERROR_BAD_BUFFER;
        *fds = WEGC_BUFFER_FDS;
        *ints = WEGC_BUFFER_INTS;
        return AIMAPPER_ERROR_NONE;
    }
    AIMapper_Error lock(buffer_handle_t buffer, uint64_t usage, ARect region, int acquireFence, void** out) override {
        if (acquireFence >= 0) {
            pollfd p = {acquireFence, POLLIN, 0};
            while (poll(&p, 1, 3000) < 0 && (errno == EINTR || errno == EAGAIN)) {}
            close(acquireFence);
        }
        uint64_t sync = 0;
        const wegc_buffer* b;
        {
            std::lock_guard l(sMutex);
            auto i = imported().find(buffer);
            if (i == imported().end()) return AIMAPPER_ERROR_BAD_BUFFER;
            b = wegc_buffer_of(buffer);
            if (b->modifier) return AIMAPPER_ERROR_BAD_VALUE;
            const bool all = region.right <= region.left || region.bottom <= region.top;   // an unset crop (ImageReader)
            if (!(usage & (AHARDWAREBUFFER_USAGE_CPU_READ_MASK | AHARDWAREBUFFER_USAGE_CPU_WRITE_MASK)) ||
                (!all && (region.left < 0 || region.top < 0 || region.right > static_cast<int64_t>(b->width) ||
                          region.bottom > static_cast<int64_t>(b->height))))
                return AIMAPPER_ERROR_BAD_VALUE;
            if (!i->second.pixels) {
                void* p = mmap(nullptr, b->size, PROT_READ | PROT_WRITE, MAP_SHARED, buffer->data[0], 0);
                if (p == MAP_FAILED) return AIMAPPER_ERROR_NO_RESOURCES;
                i->second.pixels = p;
            }
            *out = i->second.pixels;
            if (b->dmabuf) {
                if (usage & AHARDWAREBUFFER_USAGE_CPU_READ_MASK) sync |= DMA_BUF_SYNC_READ;
                if (usage & AHARDWAREBUFFER_USAGE_CPU_WRITE_MASK) sync |= DMA_BUF_SYNC_WRITE;
                i->second.locked |= sync;
            }
        }
        if (sync) {   // waits for the GPU
            dma_buf_sync s = {.flags = DMA_BUF_SYNC_START | sync};
            while (ioctl(buffer->data[0], DMA_BUF_IOCTL_SYNC, &s) != 0 && (errno == EINTR || errno == EAGAIN)) {}
        }
        return AIMAPPER_ERROR_NONE;
    }
    AIMapper_Error unlock(buffer_handle_t buffer, int* releaseFence) override {
        uint64_t sync;
        {
            std::lock_guard l(sMutex);
            auto i = imported().find(buffer);
            if (i == imported().end() || !i->second.pixels) return AIMAPPER_ERROR_BAD_BUFFER;
            sync = i->second.locked;
            i->second.locked = 0;
        }
        if (sync) {
            dma_buf_sync s = {.flags = DMA_BUF_SYNC_END | sync};
            ioctl(buffer->data[0], DMA_BUF_IOCTL_SYNC, &s);
        }
        *releaseFence = -1;
        return AIMAPPER_ERROR_NONE;
    }
    AIMapper_Error flushLockedBuffer(buffer_handle_t buffer) override { return again(buffer, DMA_BUF_SYNC_END); }
    AIMapper_Error rereadLockedBuffer(buffer_handle_t buffer) override { return again(buffer, DMA_BUF_SYNC_START); }

    int32_t getMetadata(buffer_handle_t buffer, AIMapper_MetadataType type, void* dest, size_t size) override {
        if (strcmp(type.name, "android.hardware.graphics.common.StandardMetadataType") != 0) return -AIMAPPER_ERROR_UNSUPPORTED;
        return getStandardMetadata(buffer, type.value, dest, size);
    }
    int32_t getStandardMetadata(buffer_handle_t buffer, int64_t type, void* dest, size_t size) override {
        std::lock_guard l(sMutex);
        auto i = imported().find(buffer);
        if (i == imported().end()) return -AIMAPPER_ERROR_BAD_BUFFER;
        const wegc_buffer& b = *wegc_buffer_of(buffer);
        const Metadata& m = *i->second.meta;
        auto provide = [&]<StandardMetadataType T>(auto&& p) -> int32_t {
            if constexpr (T == StandardMetadataType::BUFFER_ID) return p(b.id);
            if constexpr (T == StandardMetadataType::NAME) return p(std::string(m.name, strnlen(m.name, sizeof m.name)));
            if constexpr (T == StandardMetadataType::WIDTH) return p(b.width);
            if constexpr (T == StandardMetadataType::HEIGHT) return p(b.height);
            if constexpr (T == StandardMetadataType::LAYER_COUNT) return p(b.layers);
            if constexpr (T == StandardMetadataType::PIXEL_FORMAT_REQUESTED) return p(static_cast<PixelFormat>(b.format));
            if constexpr (T == StandardMetadataType::PIXEL_FORMAT_FOURCC) return p(b.fourcc);
            if constexpr (T == StandardMetadataType::PIXEL_FORMAT_MODIFIER) return p(b.modifier);
            if constexpr (T == StandardMetadataType::USAGE) return p(static_cast<BufferUsage>(b.usage));
            if constexpr (T == StandardMetadataType::ALLOCATION_SIZE) return p(b.size);
            if constexpr (T == StandardMetadataType::PROTECTED_CONTENT) return p(0);
            if constexpr (T == StandardMetadataType::COMPRESSION) return p(::android::gralloc4::Compression_None);
            if constexpr (T == StandardMetadataType::INTERLACED) return p(::android::gralloc4::Interlaced_None);
            if constexpr (T == StandardMetadataType::CHROMA_SITING) return p(::android::gralloc4::ChromaSiting_None);
            if constexpr (T == StandardMetadataType::PLANE_LAYOUTS) return p(planes(b));
            if constexpr (T == StandardMetadataType::CROP)
                return p(std::vector<Rect>(b.planes, Rect{0, 0, static_cast<int32_t>(b.width), static_cast<int32_t>(b.height)}));
            if constexpr (T == StandardMetadataType::DATASPACE) return p(static_cast<Dataspace>(m.dataspace));
            if constexpr (T == StandardMetadataType::BLEND_MODE) return p(static_cast<BlendMode>(m.blendMode));
            if constexpr (T == StandardMetadataType::SMPTE2086) return p(m.hasSmpte ? std::optional(m.smpte) : std::nullopt);
            if constexpr (T == StandardMetadataType::CTA861_3) return p(m.hasCta ? std::optional(m.cta) : std::nullopt);
            if constexpr (T == StandardMetadataType::STRIDE) return p(b.stride);
            return -AIMAPPER_ERROR_UNSUPPORTED;
        };
        return provideStandardMetadata(static_cast<StandardMetadataType>(type), dest, size, provide);
    }
    AIMapper_Error setMetadata(buffer_handle_t buffer, AIMapper_MetadataType type, const void* data, size_t size) override {
        if (strcmp(type.name, "android.hardware.graphics.common.StandardMetadataType") != 0) return AIMAPPER_ERROR_UNSUPPORTED;
        return setStandardMetadata(buffer, type.value, data, size);
    }
    AIMapper_Error setStandardMetadata(buffer_handle_t buffer, int64_t type, const void* data, size_t size) override {
        std::lock_guard l(sMutex);
        auto i = imported().find(buffer);
        if (i == imported().end()) return AIMAPPER_ERROR_BAD_BUFFER;
        Metadata& m = *i->second.meta;
        auto apply = [&]<StandardMetadataType T>(auto&& value) -> AIMapper_Error {
            if constexpr (T == StandardMetadataType::DATASPACE) return m.dataspace = static_cast<int32_t>(value), AIMAPPER_ERROR_NONE;
            if constexpr (T == StandardMetadataType::BLEND_MODE) return m.blendMode = static_cast<int32_t>(value), AIMAPPER_ERROR_NONE;
            if constexpr (T == StandardMetadataType::SMPTE2086) {
                if (value) m.smpte = *value;
                m.hasSmpte = value.has_value();
                return AIMAPPER_ERROR_NONE;
            }
            if constexpr (T == StandardMetadataType::CTA861_3) {
                if (value) m.cta = *value;
                m.hasCta = value.has_value();
                return AIMAPPER_ERROR_NONE;
            }
            return AIMAPPER_ERROR_UNSUPPORTED;
        };
        return applyStandardMetadata(static_cast<StandardMetadataType>(type), data, size, apply);
    }
    AIMapper_Error listSupportedMetadataTypes(const AIMapper_MetadataTypeDescription** out, size_t* count) override {
        static const auto* all = [] {
            auto* v = new std::vector<AIMapper_MetadataTypeDescription>();
            for (auto t : ndk::enum_range<StandardMetadataType>()) {
                if (t == StandardMetadataType::INVALID || t == StandardMetadataType::SMPTE2094_10 || t == StandardMetadataType::SMPTE2094_40) continue;
                const bool set = t == StandardMetadataType::DATASPACE || t == StandardMetadataType::BLEND_MODE ||
                        t == StandardMetadataType::SMPTE2086 || t == StandardMetadataType::CTA861_3;
                v->push_back({{"android.hardware.graphics.common.StandardMetadataType", static_cast<int64_t>(t)}, nullptr, true, set});
            }
            return v;
        }();
        *out = all->data();
        *count = all->size();
        return AIMAPPER_ERROR_NONE;
    }
    AIMapper_Error dumpBuffer(buffer_handle_t, AIMapper_DumpBufferCallback, void*) override { return AIMAPPER_ERROR_UNSUPPORTED; }
    AIMapper_Error dumpAllBuffers(AIMapper_BeginDumpBufferCallback, AIMapper_DumpBufferCallback, void*) override { return AIMAPPER_ERROR_UNSUPPORTED; }
    AIMapper_Error getReservedRegion(buffer_handle_t buffer, void** out, uint64_t* size) override {
        std::lock_guard l(sMutex);
        if (!imported().count(buffer)) return AIMAPPER_ERROR_BAD_BUFFER;
        *out = nullptr;
        *size = 0;
        return AIMAPPER_ERROR_NONE;
    }

private:
    AIMapper_Error again(buffer_handle_t buffer, uint64_t what) {
        uint64_t sync;
        {
            std::lock_guard l(sMutex);
            auto i = imported().find(buffer);
            if (i == imported().end() || !i->second.pixels) return AIMAPPER_ERROR_BAD_BUFFER;
            sync = i->second.locked;
        }
        if (sync) {
            dma_buf_sync s = {.flags = what | sync};
            ioctl(buffer->data[0], DMA_BUF_IOCTL_SYNC, &s);
        }
        return AIMAPPER_ERROR_NONE;
    }
    static std::vector<PlaneLayout> planes(const wegc_buffer& b) {
        using C = PlaneLayoutComponentType;
        const Format& f = *formatOf(b.format);
        auto c = [](C t, int64_t offset, int64_t size) {
            PlaneLayoutComponent x;
            x.type = {"android.hardware.graphics.common.PlaneLayoutComponentType", static_cast<int64_t>(t)};
            x.offsetInBits = offset;
            x.sizeInBits = size;
            return x;
        };
        std::vector<PlaneLayout> out(b.planes);
        for (uint32_t i = 0; i < b.planes; i++) {
            const int64_t sub = i ? 2 : 1;
            out[i].offsetInBytes = b.offset[i];
            out[i].strideInBytes = b.pitch[i];
            out[i].sampleIncrementInBits = f.bytes * 8 * (i && f.layout != Format::PLANAR ? 2 : 1);
            out[i].widthInSamples = (b.width + sub - 1) / sub;
            out[i].heightInSamples = (b.height + sub - 1) / sub;
            out[i].totalSizeInBytes = int64_t{b.pitch[i]} * out[i].heightInSamples;
            out[i].horizontalSubsampling = out[i].verticalSubsampling = sub;
        }
        switch (b.format) {
            case AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM:
            case HAL_PIXEL_FORMAT_IMPLEMENTATION_DEFINED:
                out[0].components = {c(C::R, 0, 8), c(C::G, 8, 8), c(C::B, 16, 8), c(C::A, 24, 8)}; break;
            case AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM: case AHARDWAREBUFFER_FORMAT_R8G8B8_UNORM:
                out[0].components = {c(C::R, 0, 8), c(C::G, 8, 8), c(C::B, 16, 8)}; break;
            case HAL_PIXEL_FORMAT_BGRA_8888:
                out[0].components = {c(C::B, 0, 8), c(C::G, 8, 8), c(C::R, 16, 8), c(C::A, 24, 8)}; break;
            case AHARDWAREBUFFER_FORMAT_R5G6B5_UNORM:
                out[0].components = {c(C::B, 0, 5), c(C::G, 5, 6), c(C::R, 11, 5)}; break;
            case AHARDWAREBUFFER_FORMAT_R16G16B16A16_FLOAT:
                out[0].components = {c(C::R, 0, 16), c(C::G, 16, 16), c(C::B, 32, 16), c(C::A, 48, 16)}; break;
            case AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM:
                out[0].components = {c(C::R, 0, 10), c(C::G, 10, 10), c(C::B, 20, 10), c(C::A, 30, 2)}; break;
            case AHARDWAREBUFFER_FORMAT_R8_UNORM:
                out[0].components = {c(C::R, 0, 8)}; break;
            case HAL_PIXEL_FORMAT_RAW16:
                out[0].components = {c(C::RAW, 0, 16)}; break;
            case HAL_PIXEL_FORMAT_Y8: case HAL_PIXEL_FORMAT_Y16:
                out[0].components = {c(C::Y, 0, f.bytes * 8)}; break;
            case HAL_PIXEL_FORMAT_YV12:
                out[0].components = {c(C::Y, 0, 8)};
                out[1].components = {c(C::CR, 0, 8)};
                out[2].components = {c(C::CB, 0, 8)};
                break;
            case kYcbcrP010:
                out[0].components = {c(C::Y, 6, 10)};
                out[1].components = {c(C::CB, 6, 10), c(C::CR, 22, 10)};
                break;
            case WEGC_FORMAT_NV12:
                out[0].components = {c(C::Y, 0, 8)};
                out[1].components = {c(C::CB, 0, 8), c(C::CR, 8, 8)};
                break;
            case HAL_PIXEL_FORMAT_YCBCR_420_888: case HAL_PIXEL_FORMAT_YCRCB_420_SP:
                out[0].components = {c(C::Y, 0, 8)};
                out[1].components = {c(C::CR, 0, 8), c(C::CB, 8, 8)};
                break;
        }
        return out;
    }
};

} // namespace

// Gralloc5.cpp (libui, AOSP's, unchanged) finds IAllocator through the service manager and loads the mapper library that the
// allocator names. The host has no service manager: libui's cflags (frameworks-native-0004) send these three calls here, where
// the allocator and the mapper of this process answer as the service and the library would.
static const char kAllocatorName[] = "android.hardware.graphics.allocator.IAllocator/default";

extern "C" bool wegc_gralloc_isDeclared(const char* instance) {
    return strcmp(instance, kAllocatorName) == 0;
}

extern "C" AIBinder* wegc_gralloc_waitForService(const char* instance) {
    if (strcmp(instance, kAllocatorName) != 0) return nullptr;
    static const auto* a = new std::shared_ptr<IAllocator>(ndk::SharedRefBase::make<Allocator>());
    // asBinder() hands out the only strong reference of the binder object: keep it, or the binder goes with the temporary
    static const auto* binder = new ndk::SpAIBinder((*a)->asBinder());
    AIBinder* b = binder->get();
    AIBinder_incStrong(b);   // the caller owns one reference, as with the service manager's
    return b;
}

// "the mapper library": this library, which exports AIMapper_loadIMapper (libandroid_runtime_export.txt)
extern "C" void* wegc_gralloc_openPassthroughHal(const char*, const char*, int flags) {
    Dl_info info;
    if (!dladdr(reinterpret_cast<void*>(&wegc_gralloc_isDeclared), &info)) return nullptr;
    return dlopen(info.dli_fname, flags | RTLD_NOLOAD);
}

extern "C" AIMapper_Error AIMapper_loadIMapper(AIMapper** out) {
    static auto* provider = new IMapperProvider<Mapper>();
    return provider->load(out);
}

// a frame that Mesa made (gbm_surface) as the handle of a buffer; the caller keeps its fd
native_handle_t* wegc_wrap(const wegc_planes* p, uint64_t usage) {
    wegc_buffer b = {.magic = WEGC_BUFFER_MAGIC, .dmabuf = 1, .width = p->width, .height = p->height, .layers = 1, .fourcc = p->fourcc,
                     .planes = p->planes, .usage = usage, .modifier = p->modifier};
    for (const Format& f : kFormats)
        if (!b.format && f.layout == Format::PACKED && fourccOf(f, p->fourcc)) b.format = f.format;
    if (!b.format || p->planes > WEGC_BUFFER_PLANES) return nullptr;
    for (uint32_t i = 0; i < p->planes; i++) {
        b.offset[i] = p->offset[i];
        b.pitch[i] = p->pitch[i];
    }
    b.size = static_cast<uint64_t>(lseek(p->fd, 0, SEEK_END));
    b.stride = b.modifier ? b.width : b.pitch[0] / formatOf(b.format)->bytes;
    if (!b.modifier) b.size = uint64_t{b.pitch[0]} * b.height;
    b.id = uint64_t{static_cast<uint32_t>(getpid())} << 32 | sNextId++;
    native_handle_t* h = native_handle_create(WEGC_BUFFER_FDS, WEGC_BUFFER_INTS);
    h->data[0] = fcntl(p->fd, F_DUPFD_CLOEXEC, 0);
    h->data[1] = sealedMemfd("gralloc-meta", kPage);
    memcpy(&h->data[WEGC_BUFFER_FDS], &b, sizeof b);
    if (valid(h)) return h;
    native_handle_close(h);
    native_handle_delete(h);
    return nullptr;
}
