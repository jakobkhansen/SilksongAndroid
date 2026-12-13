#include <algorithm>
#include <cstdint>
#include <cstring>
#include <memory>
#include <new>
#include <astcenc.h>
#define BCDEC_STATIC
#define BCDEC_IMPLEMENTATION
#include "bcdec.h"

#ifdef _WIN32
#define EXPORT __declspec(dllexport)
#else
#define EXPORT __attribute__((visibility("default")))
#endif

namespace {
struct Encoder {
    astcenc_context* context = nullptr;
    ~Encoder() { if (context) astcenc_context_free(context); }
};

using Decoder = void (*)(const void*, void*, int);

// Decode only a strip of the mip. An 8192-square atlas would take 256 MiB
// just for the intermediate pixels. Both codecs start on a block boundary.
void decode(const uint8_t* src, uint8_t* rgba, unsigned w, unsigned h,
            unsigned bytes, Decoder decoder) {
    for (unsigned y = 0; y < h; y += 4) {
        for (unsigned x = 0; x < w; x += 4, src += bytes) {
            alignas(8) uint8_t tile[64];
            decoder(src, tile, 16);
            for (unsigned row = 0; row < std::min(4u, h - y); ++row)
                std::memcpy(rgba + ((y + row) * w + x) * 4, tile + row * 16,
                            std::min(4u, w - x) * 4);
        }
    }
}
}

// Unity TextureFormat values. The caller supplies exactly one strip, with
// dimensions and lengths checked against the mip chain before pinning.
extern "C" EXPORT int encode_strip(const uint8_t* src, uint8_t* dst,
                                  unsigned w, unsigned h, int format,
                                  unsigned block, int srgb) {
    if (block != 4 && block != 6) return -1;
    std::unique_ptr<uint8_t[]> pixels;
    if (format != 4) {
        pixels.reset(new (std::nothrow) uint8_t[w * h * 4]);
        if (!pixels) return -2;
        switch (format) {
            case 10: decode(src, pixels.get(), w, h, 8, bcdec_bc1); break;
            case 12: decode(src, pixels.get(), w, h, 16, bcdec_bc3); break;
            case 25: decode(src, pixels.get(), w, h, 16, bcdec_bc7); break;
            default: return -3;
        }
        src = pixels.get();
    }

    // Context creation builds search tables. Reuse them across mips and
    // bundles while keeping each worker independent.
    thread_local Encoder encoders[2][2];
    auto& ctx = encoders[block == 6][srgb != 0].context;
    if (!ctx) {
        astcenc_config config;
        auto profile = srgb ? ASTCENC_PRF_LDR_SRGB : ASTCENC_PRF_LDR;
        auto err = astcenc_config_init(profile, block, block, 1,
                                       ASTCENC_PRE_FASTEST, 0, &config);
        if (err != ASTCENC_SUCCESS) return err;
        err = astcenc_context_alloc(&config, 1, &ctx);
        if (err != ASTCENC_SUCCESS) return err;
    }
    void* plane = const_cast<uint8_t*>(src);
    astcenc_image image{w, h, 1, ASTCENC_TYPE_U8, &plane};
    const astcenc_swizzle swizzle{ASTCENC_SWZ_R, ASTCENC_SWZ_G, ASTCENC_SWZ_B, ASTCENC_SWZ_A};
    size_t size = ((w + block - 1) / block) * ((h + block - 1) / block) * 16;
    auto err = astcenc_compress_image(ctx, &image, &swizzle, dst, size, 0);
    astcenc_compress_reset(ctx);
    return err;
}
