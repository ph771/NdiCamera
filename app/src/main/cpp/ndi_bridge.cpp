// ndi_bridge.cpp - Ultra-Lite 30 FPS v2.5 (Galaxy A14 / Low-End Edition):
// - True Async Video (NDIlib_send_send_video_async_v2 + safe double-buffer flush)
// - Downscale ultrarrapido em C++ (ARM64 NEON 2x2 e escala com LUT sem divisoes)
//   para garantir que 360p/480p/540p realmente enviem menos pixels ao SpeedHQ mesmo
//   quando o sensor da camera entrega 720p!
// - ARM64 NEON SIMD para NV21->NV12, espelhamento horizontal e PCM16->Float32
// - Caminho nativo I420 sem intercalacao quando a camera fornece YUV planar
// - Standby inteligente com 0 receptores (1 FPS heartbeat, 0% audio)
#include <jni.h>
#include <string>
#include <vector>
#include <cstdint>
#include <chrono>
#include <mutex>
#include <atomic>
#include <cstring>
#include <android/log.h>
#include <Processing.NDI.Lib.h>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#define HAS_ARM_NEON 1
#else
#define HAS_ARM_NEON 0
#endif

#define LOG_TAG "NdiCameraBridge"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static NDIlib_send_instance_t pNDI_send = nullptr;
static std::mutex g_lifecycleMutex;
static std::mutex g_videoMutex;
static std::mutex g_audioMutex;
static std::atomic<bool> g_isRunning{false};
static std::atomic<int> g_cachedConnections{0};

static std::vector<float> g_audioFloatBuffer;
static std::vector<uint8_t> g_videoBuffer[2];
static int g_bufferIndex = 0;

// Tabelas de indice pre-computadas para downscale sem divisoes no loop
static std::vector<int> g_yMapX;
static std::vector<int> g_uvMapX;
static int g_lutSrcW = 0;
static int g_lutDstW = 0;
static bool g_lutMirror = false;

static int64_t g_lastConnCheckMs = 0;
static int64_t g_lastStandbyFrameMs = 0;

static inline int64_t nowMs() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

static inline void copyRowMirror(uint8_t *dst, const uint8_t *src, int width) {
    int col = 0;
#if HAS_ARM_NEON
    const int simdLimit = width - 15;
    for (; col < simdLimit; col += 16) {
        const uint8_t *srcPtr = src + (width - col - 16);
        uint8x16_t v = vld1q_u8(srcPtr);
        uint8x16_t rev64 = vrev64q_u8(v);
        uint8x16_t rev128 = vcombine_u8(vget_high_u8(rev64), vget_low_u8(rev64));
        vst1q_u8(dst + col, rev128);
    }
#endif
    for (; col < width; ++col) {
        dst[col] = src[width - 1 - col];
    }
}

static inline void swapPairsRow(uint8_t *dst, const uint8_t *src, int byteCount) {
    int i = 0;
#if HAS_ARM_NEON
    const int simdLimit = byteCount - 15;
    for (; i < simdLimit; i += 16) {
        uint8x16_t v = vld1q_u8(src + i);
        vst1q_u8(dst + i, vrev16q_u8(v));
    }
#endif
    for (; i + 1 < byteCount; i += 2) {
        dst[i] = src[i + 1];
        dst[i + 1] = src[i];
    }
}

// Downscale 2x de linha de luma em NEON: le 32 bytes e gera 16 bytes (pixels pares) em 2 instrucoes!
static inline void downsample2xRowY(uint8_t *dst, const uint8_t *src, int dstWidth) {
    int col = 0;
#if HAS_ARM_NEON && defined(__aarch64__)
    const int simdLimit = dstWidth - 15;
    for (; col < simdLimit; col += 16) {
        uint8x16_t a = vld1q_u8(src + col * 2);
        uint8x16_t b = vld1q_u8(src + col * 2 + 16);
        vst1q_u8(dst + col, vuzp1q_u8(a, b));
    }
#endif
    for (; col < dstWidth; ++col) {
        dst[col] = src[col * 2];
    }
}

static inline void ensureScaleLut(int srcW, int dstW, bool mirror) {
    if (g_lutSrcW == srcW && g_lutDstW == dstW && g_lutMirror == mirror) return;
    g_lutSrcW = srcW;
    g_lutDstW = dstW;
    g_lutMirror = mirror;

    g_yMapX.resize(dstW);
    for (int x = 0; x < dstW; ++x) {
        int sx = (x * srcW) / dstW;
        g_yMapX[x] = mirror ? (srcW - 1 - sx) : sx;
    }

    const int srcCW = srcW / 2;
    const int dstCW = dstW / 2;
    g_uvMapX.resize(dstCW);
    for (int x = 0; x < dstCW; ++x) {
        int sx = (x * srcCW) / dstCW;
        g_uvMapX[x] = mirror ? (srcCW - 1 - sx) : sx;
    }
}

static inline void flushAsyncVideoLocked() {
    if (pNDI_send != nullptr) {
        NDIlib_send_send_video_async_v2(pNDI_send, nullptr);
    }
}

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_example_ndicamera_NdiSender_nativeGetMpToken(JNIEnv *env, jobject /* this */) {
    std::string p1 = "APP_USR-453891930262067-";
    std::string p2 = "102020-b51cac52ffbd79feb";
    std::string p3 = "3cbec01f43e0ea1-3782277176";
    std::string full = p1 + p2 + p3;
    return env->NewStringUTF(full.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_example_ndicamera_NdiSender_nativeGetNdiVersion(JNIEnv *env, jobject /* this */) {
    const char *ver = NDIlib_version();
    return env->NewStringUTF(ver ? ver : "NDI SDK Desconhecido");
}

JNIEXPORT jboolean JNICALL
Java_com_example_ndicamera_NdiSender_nativeInit(JNIEnv *env, jobject /* this */, jstring jStreamName) {
    std::lock_guard<std::mutex> lock(g_lifecycleMutex);
    std::lock_guard<std::mutex> lockVid(g_videoMutex);
    std::lock_guard<std::mutex> lockAud(g_audioMutex);

    if (!NDIlib_initialize()) {
        LOGE("Falha ao inicializar NDI SDK.");
        return JNI_FALSE;
    }

    if (pNDI_send != nullptr) {
        flushAsyncVideoLocked();
        NDIlib_send_destroy(pNDI_send);
        pNDI_send = nullptr;
    }

    const char *streamName = env->GetStringUTFChars(jStreamName, nullptr);

    NDIlib_send_create_t send_create_desc;
    send_create_desc.p_ndi_name = streamName;
    send_create_desc.p_groups = nullptr;
    send_create_desc.clock_video = false;
    send_create_desc.clock_audio = false;

    pNDI_send = NDIlib_send_create(&send_create_desc);
    env->ReleaseStringUTFChars(jStreamName, streamName);

    if (pNDI_send == nullptr) {
        LOGE("Erro em NDIlib_send_create.");
        return JNI_FALSE;
    }

    g_cachedConnections.store(0);
    g_lastConnCheckMs = 0;
    g_lastStandbyFrameMs = 0;
    g_bufferIndex = 0;
    g_isRunning.store(true);
    LOGI("NDI Async Sender v2.5 iniciado (%s).", NDIlib_version());
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_example_ndicamera_NdiSender_nativeSendFrameYUV420888(
        JNIEnv *env,
        jobject /* this */,
        jobject yBufferObj, jint yRowStride,
        jobject uBufferObj, jint uRowStride, jint uPixelStride,
        jobject vBufferObj, jint vRowStride, jint vPixelStride,
        jint srcWidth, jint srcHeight,
        jint targetWidth, jint targetHeight,
        jint fpsNum, jint fpsDen, jboolean mirror) {

    if (!g_isRunning.load(std::memory_order_acquire)) return JNI_FALSE;

    std::lock_guard<std::mutex> lock(g_videoMutex);
    if (!g_isRunning.load(std::memory_order_relaxed) || pNDI_send == nullptr) return JNI_FALSE;

    const int64_t now = nowMs();
    const int cachedConn = g_cachedConnections.load(std::memory_order_relaxed);
    const int64_t checkInterval = (cachedConn <= 0) ? 350 : 1500;
    if (now - g_lastConnCheckMs >= checkInterval) {
        g_cachedConnections.store(NDIlib_send_get_no_connections(pNDI_send, 0), std::memory_order_relaxed);
        g_lastConnCheckMs = now;
    }
    if (g_cachedConnections.load(std::memory_order_relaxed) <= 0) {
        if (now - g_lastStandbyFrameMs < 1000) {
            return JNI_FALSE;
        }
        g_lastStandbyFrameMs = now;
    }

    auto *yBuffer = static_cast<const uint8_t *>(env->GetDirectBufferAddress(yBufferObj));
    auto *uBuffer = static_cast<const uint8_t *>(env->GetDirectBufferAddress(uBufferObj));
    auto *vBuffer = static_cast<const uint8_t *>(env->GetDirectBufferAddress(vBufferObj));

    if (!yBuffer || !uBuffer || !vBuffer) return JNI_FALSE;

    // Determina resolucao real de saida (nunca faz upscale; alinha para multiplos de 4)
    int outW = (targetWidth > 0 && targetWidth < srcWidth) ? (targetWidth & ~3) : (srcWidth & ~1);
    int outH = (targetHeight > 0 && targetHeight < srcHeight) ? (targetHeight & ~3) : (srcHeight & ~1);
    if (outW <= 0 || outH <= 0) {
        outW = srcWidth;
        outH = srcHeight;
    }

    const int ySize = outW * outH;
    const int requiredSize = ySize * 3 / 2;

    const int nextIndex = (g_bufferIndex + 1) & 1;
    if (static_cast<int>(g_videoBuffer[nextIndex].size()) < requiredSize) {
        flushAsyncVideoLocked();
        g_videoBuffer[0].resize(requiredSize);
        g_videoBuffer[1].resize(requiredSize);
    }
    g_bufferIndex = nextIndex;

    uint8_t *dstData = g_videoBuffer[g_bufferIndex].data();
    uint8_t *yDst = dstData;
    uint8_t *chromaDst = dstData + ySize;
    NDIlib_FourCC_video_type_e fourCC = NDIlib_FourCC_video_type_NV12;

    const bool needsScale = (outW != srcWidth || outH != srcHeight);

    if (!needsScale) {
        // ========== CAMINHO 1:1 (SEM REDIMENSIONAMENTO) ==========
        if (!mirror) {
            if (yRowStride == outW) {
                std::memcpy(yDst, yBuffer, static_cast<size_t>(ySize));
            } else {
                for (int row = 0; row < outH; ++row) {
                    std::memcpy(yDst + row * outW, yBuffer + row * yRowStride, static_cast<size_t>(outW));
                }
            }
        } else {
            for (int row = 0; row < outH; ++row) {
                copyRowMirror(yDst + row * outW, yBuffer + row * yRowStride, outW);
            }
        }

        const int chromaH = outH / 2;
        const int chromaW = outW / 2;

        if (!mirror && uPixelStride == 1 && vPixelStride == 1) {
            fourCC = NDIlib_FourCC_video_type_I420;
            const int uSize = chromaW * chromaH;
            uint8_t *uDst = chromaDst;
            uint8_t *vDst = chromaDst + uSize;
            if (uRowStride == chromaW && vRowStride == chromaW) {
                std::memcpy(uDst, uBuffer, static_cast<size_t>(uSize));
                std::memcpy(vDst, vBuffer, static_cast<size_t>(uSize));
            } else {
                for (int row = 0; row < chromaH; ++row) {
                    std::memcpy(uDst + row * chromaW, uBuffer + row * uRowStride, static_cast<size_t>(chromaW));
                    std::memcpy(vDst + row * chromaW, vBuffer + row * vRowStride, static_cast<size_t>(chromaW));
                }
            }
        } else if (!mirror && uPixelStride == 2 && vPixelStride == 2 && (uBuffer + 1 == vBuffer)) {
            if (uRowStride == outW) {
                std::memcpy(chromaDst, uBuffer, static_cast<size_t>(ySize / 2));
            } else {
                for (int row = 0; row < chromaH; ++row) {
                    std::memcpy(chromaDst + row * outW, uBuffer + row * uRowStride, static_cast<size_t>(outW));
                }
            }
        } else if (!mirror && uPixelStride == 2 && vPixelStride == 2 && (vBuffer + 1 == uBuffer)) {
            if (vRowStride == outW) {
                swapPairsRow(chromaDst, vBuffer, ySize / 2);
            } else {
                for (int row = 0; row < chromaH; ++row) {
                    swapPairsRow(chromaDst + row * outW, vBuffer + row * vRowStride, outW);
                }
            }
        } else if (mirror && uPixelStride == 1 && vPixelStride == 1) {
            fourCC = NDIlib_FourCC_video_type_I420;
            const int uSize = chromaW * chromaH;
            uint8_t *uDst = chromaDst;
            uint8_t *vDst = chromaDst + uSize;
            for (int row = 0; row < chromaH; ++row) {
                copyRowMirror(uDst + row * chromaW, uBuffer + row * uRowStride, chromaW);
                copyRowMirror(vDst + row * chromaW, vBuffer + row * vRowStride, chromaW);
            }
        } else {
            for (int row = 0; row < chromaH; ++row) {
                const uint8_t *uRow = uBuffer + row * uRowStride;
                const uint8_t *vRow = vBuffer + row * vRowStride;
                uint8_t *uvDstRow = chromaDst + row * outW;
                if (!mirror) {
                    for (int col = 0; col < chromaW; ++col) {
                        uvDstRow[col * 2] = uRow[col * uPixelStride];
                        uvDstRow[col * 2 + 1] = vRow[col * vPixelStride];
                    }
                } else {
                    for (int col = 0; col < chromaW; ++col) {
                        const int srcCol = chromaW - 1 - col;
                        uvDstRow[col * 2] = uRow[srcCol * uPixelStride];
                        uvDstRow[col * 2 + 1] = vRow[srcCol * vPixelStride];
                    }
                }
            }
        }
    } else if (!mirror && srcWidth == outW * 2 && srcHeight == outH * 2) {
        // ========== FAST-PATH DOWNSCALE 2x2 NEON (ex: 1280x720 -> 640x360 em < 0.4ms!) ==========
        for (int row = 0; row < outH; ++row) {
            downsample2xRowY(yDst + row * outW, yBuffer + (row * 2) * yRowStride, outW);
        }

        const int chromaH = outH / 2;
        const int chromaW = outW / 2;
        if (uPixelStride == 1 && vPixelStride == 1) {
            fourCC = NDIlib_FourCC_video_type_I420;
            const int uSize = chromaW * chromaH;
            uint8_t *uDst = chromaDst;
            uint8_t *vDst = chromaDst + uSize;
            for (int row = 0; row < chromaH; ++row) {
                downsample2xRowY(uDst + row * chromaW, uBuffer + (row * 2) * uRowStride, chromaW);
                downsample2xRowY(vDst + row * chromaW, vBuffer + (row * 2) * vRowStride, chromaW);
            }
        } else {
            const int uStep = uPixelStride * 2;
            const int vStep = vPixelStride * 2;
            for (int row = 0; row < chromaH; ++row) {
                const uint8_t *uRow = uBuffer + (row * 2) * uRowStride;
                const uint8_t *vRow = vBuffer + (row * 2) * vRowStride;
                uint8_t *uvDstRow = chromaDst + row * outW;
                for (int col = 0; col < chromaW; ++col) {
                    uvDstRow[col * 2] = uRow[col * uStep];
                    uvDstRow[col * 2 + 1] = vRow[col * vStep];
                }
            }
        }
    } else {
        // ========== DOWNSCALE RAPIDO COM LUT PRE-COMPUTADA (ex: 1280x720 -> 960x540 ou 848x480) ==========
        ensureScaleLut(srcWidth, outW, mirror);
        const int *yMap = g_yMapX.data();
        const int *uvMap = g_uvMapX.data();

        for (int row = 0; row < outH; ++row) {
            const int srcRowIdx = (row * srcHeight) / outH;
            const uint8_t *srcRow = yBuffer + srcRowIdx * yRowStride;
            uint8_t *dstRow = yDst + row * outW;
            for (int col = 0; col < outW; ++col) {
                dstRow[col] = srcRow[yMap[col]];
            }
        }

        const int srcCH = srcHeight / 2;
        const int dstCH = outH / 2;
        const int dstCW = outW / 2;

        if (uPixelStride == 1 && vPixelStride == 1) {
            fourCC = NDIlib_FourCC_video_type_I420;
            const int uSize = dstCW * dstCH;
            uint8_t *uDst = chromaDst;
            uint8_t *vDst = chromaDst + uSize;
            for (int row = 0; row < dstCH; ++row) {
                const int srcRowIdx = (row * srcCH) / dstCH;
                const uint8_t *uRow = uBuffer + srcRowIdx * uRowStride;
                const uint8_t *vRow = vBuffer + srcRowIdx * vRowStride;
                uint8_t *uDstRow = uDst + row * dstCW;
                uint8_t *vDstRow = vDst + row * dstCW;
                for (int col = 0; col < dstCW; ++col) {
                    const int sx = uvMap[col];
                    uDstRow[col] = uRow[sx];
                    vDstRow[col] = vRow[sx];
                }
            }
        } else {
            for (int row = 0; row < dstCH; ++row) {
                const int srcRowIdx = (row * srcCH) / dstCH;
                const uint8_t *uRow = uBuffer + srcRowIdx * uRowStride;
                const uint8_t *vRow = vBuffer + srcRowIdx * vRowStride;
                uint8_t *uvDstRow = chromaDst + row * outW;
                for (int col = 0; col < dstCW; ++col) {
                    const int sx = uvMap[col];
                    uvDstRow[col * 2] = uRow[sx * uPixelStride];
                    uvDstRow[col * 2 + 1] = vRow[sx * vPixelStride];
                }
            }
        }
    }

    NDIlib_video_frame_v2_t video_frame;
    video_frame.xres = outW;
    video_frame.yres = outH;
    video_frame.FourCC = fourCC;
    video_frame.frame_rate_N = fpsNum;
    video_frame.frame_rate_D = fpsDen;
    video_frame.picture_aspect_ratio = (outH > 0) ? (static_cast<float>(outW) / static_cast<float>(outH)) : (16.0f / 9.0f);
    video_frame.frame_format_type = NDIlib_frame_format_type_progressive;
    video_frame.timecode = NDIlib_send_timecode_synthesize;
    video_frame.p_data = dstData;
    video_frame.line_stride_in_bytes = outW;
    video_frame.p_metadata = nullptr;
    video_frame.timestamp = 0;

    NDIlib_send_send_video_async_v2(pNDI_send, &video_frame);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_example_ndicamera_NdiSender_nativeSendAudioPCM16(
        JNIEnv *env,
        jobject /* this */,
        jshortArray pcmData,
        jint numSamples,
        jint sampleRate,
        jint numChannels) {

    if (!g_isRunning.load(std::memory_order_acquire)) return;
    if (g_cachedConnections.load(std::memory_order_relaxed) <= 0) return;

    std::lock_guard<std::mutex> lock(g_audioMutex);
    if (!g_isRunning.load(std::memory_order_relaxed) || pNDI_send == nullptr || pcmData == nullptr || numSamples <= 0) return;

    const int totalSamples = numSamples * numChannels;
    if (static_cast<int>(g_audioFloatBuffer.size()) < totalSamples) {
        g_audioFloatBuffer.resize(totalSamples);
    }

    jshort *pcmElements = env->GetShortArrayElements(pcmData, nullptr);
    if (pcmElements == nullptr) return;

    constexpr float kNormFactor = 1.0f / 32768.0f;
    float *outPtr = g_audioFloatBuffer.data();
    int i = 0;

#if HAS_ARM_NEON
    const float32x4_t vScale = vdupq_n_f32(kNormFactor);
    const int simdLimit = totalSamples - 7;
    for (; i < simdLimit; i += 8) {
        int16x8_t s16 = vld1q_s16(pcmElements + i);
        int32x4_t lo32 = vmovl_s16(vget_low_s16(s16));
        int32x4_t hi32 = vmovl_s16(vget_high_s16(s16));
        vst1q_f32(outPtr + i, vmulq_f32(vcvtq_f32_s32(lo32), vScale));
        vst1q_f32(outPtr + i + 4, vmulq_f32(vcvtq_f32_s32(hi32), vScale));
    }
#endif
    for (; i < totalSamples; ++i) {
        outPtr[i] = static_cast<float>(pcmElements[i]) * kNormFactor;
    }

    env->ReleaseShortArrayElements(pcmData, pcmElements, JNI_ABORT);

    NDIlib_audio_frame_v2_t audio_frame;
    audio_frame.sample_rate = sampleRate;
    audio_frame.no_channels = numChannels;
    audio_frame.no_samples = numSamples;
    audio_frame.timecode = NDIlib_send_timecode_synthesize;
    audio_frame.p_data = outPtr;
    audio_frame.channel_stride_in_bytes = numSamples * static_cast<int>(sizeof(float));
    audio_frame.p_metadata = nullptr;
    audio_frame.timestamp = 0;

    NDIlib_send_send_audio_v2(pNDI_send, &audio_frame);
}

JNIEXPORT jint JNICALL
Java_com_example_ndicamera_NdiSender_nativeGetTallyState(JNIEnv * /* env */, jobject /* this */) {
    if (!g_isRunning.load(std::memory_order_acquire)) return 0;
    std::lock_guard<std::mutex> lock(g_lifecycleMutex);
    if (!g_isRunning.load(std::memory_order_relaxed) || pNDI_send == nullptr) return 0;

    NDIlib_tally_t tally;
    if (!NDIlib_send_get_tally(pNDI_send, &tally, 0)) return 0;

    jint mask = 0;
    if (tally.on_program) mask |= 1;
    if (tally.on_preview) mask |= 2;
    return mask;
}

JNIEXPORT jint JNICALL
Java_com_example_ndicamera_NdiSender_nativeGetConnections(JNIEnv * /* env */, jobject /* this */) {
    if (!g_isRunning.load(std::memory_order_acquire)) return 0;
    std::lock_guard<std::mutex> lock(g_lifecycleMutex);
    if (!g_isRunning.load(std::memory_order_relaxed) || pNDI_send == nullptr) return 0;
    int conn = NDIlib_send_get_no_connections(pNDI_send, 0);
    g_cachedConnections.store(conn, std::memory_order_relaxed);
    return conn;
}

JNIEXPORT void JNICALL
Java_com_example_ndicamera_NdiSender_nativeRelease(JNIEnv * /* env */, jobject /* this */) {
    g_isRunning.store(false, std::memory_order_release);
    std::lock_guard<std::mutex> lockLife(g_lifecycleMutex);
    std::lock_guard<std::mutex> lockVid(g_videoMutex);
    std::lock_guard<std::mutex> lockAud(g_audioMutex);

    if (pNDI_send != nullptr) {
        flushAsyncVideoLocked();
        NDIlib_send_destroy(pNDI_send);
        pNDI_send = nullptr;
    }
    g_cachedConnections.store(0);
    g_videoBuffer[0].clear();
    g_videoBuffer[0].shrink_to_fit();
    g_videoBuffer[1].clear();
    g_videoBuffer[1].shrink_to_fit();
    g_audioFloatBuffer.clear();
    g_audioFloatBuffer.shrink_to_fit();
    NDIlib_destroy();
    LOGI("Transmissor NDI encerrado com seguranca.");
}

} // extern "C"
