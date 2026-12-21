// ndi_bridge.cpp - Ultra-Cool v2.3:
// - True Async Video (NDIlib_send_send_video_async_v2 + safe double-buffer flush)
// - ARM64 NEON SIMD para NV21->NV12, espelhamento horizontal e PCM16->Float32
// - Caminho nativo I420 sem intercalacao quando a camera fornece YUV planar
// - Standby inteligente com 0 receptores (envia apenas 1 FPS de heartbeat, 0% audio)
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

static int64_t g_lastConnCheckMs = 0;
static int64_t g_lastStandbyFrameMs = 0;

static inline int64_t nowMs() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

static inline void copyRowMirror(uint8_t *dst, const uint8_t *src, int width) {
    int col = 0;
#if HAS_ARM_NEON
    // Processa 16 pixels por iteracao usando vrev64q_u8 + troca das metades de 64 bits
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
    // Troca pares VU (NV21) -> UV (NV12): 16 bytes (8 pares) em 1 instrucao NEON!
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

static inline void flushAsyncVideoLocked() {
    if (pNDI_send != nullptr) {
        // Garante que o SDK NDI terminou de ler os buffers antes de realocar ou destruir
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
    send_create_desc.clock_video = false; // Camera controla o clock de captura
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
    LOGI("NDI Async Sender iniciado (%s).", NDIlib_version());
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_example_ndicamera_NdiSender_nativeSendFrameYUV420888(
        JNIEnv *env,
        jobject /* this */,
        jobject yBufferObj, jint yRowStride,
        jobject uBufferObj, jint uRowStride, jint uPixelStride,
        jobject vBufferObj, jint vRowStride, jint vPixelStride,
        jint width, jint height,
        jint fpsNum, jint fpsDen, jboolean mirror) {

    if (!g_isRunning.load(std::memory_order_acquire)) return JNI_FALSE;

    std::lock_guard<std::mutex> lock(g_videoMutex);
    if (!g_isRunning.load(std::memory_order_relaxed) || pNDI_send == nullptr) return JNI_FALSE;

    // Standby inteligente: quando ha 0 receptores, checa a cada 350ms e envia apenas 1 FPS;
    // quando ja ha receptores conectados, evita checar no hot-path a cada frame (checa a cada 1500ms).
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

    const int ySize = width * height;
    const int requiredSize = ySize * 3 / 2;

    // Alterna buffer para envio assincrono verdadeiro (double buffering)
    const int nextIndex = (g_bufferIndex + 1) & 1;
    if (static_cast<int>(g_videoBuffer[nextIndex].size()) < requiredSize) {
        // Flush obrigatorio antes de realocar memoria que o SDK pode estar lendo
        flushAsyncVideoLocked();
        g_videoBuffer[0].resize(requiredSize);
        g_videoBuffer[1].resize(requiredSize);
    }
    g_bufferIndex = nextIndex;

    uint8_t *dstData = g_videoBuffer[g_bufferIndex].data();
    uint8_t *yDst = dstData;
    uint8_t *chromaDst = dstData + ySize;

    // 1. Plano Y (NEON mirror ou memcpy de bloco)
    if (!mirror) {
        if (yRowStride == width) {
            std::memcpy(yDst, yBuffer, static_cast<size_t>(ySize));
        } else {
            for (int row = 0; row < height; ++row) {
                std::memcpy(yDst + row * width, yBuffer + row * yRowStride, static_cast<size_t>(width));
            }
        }
    } else {
        for (int row = 0; row < height; ++row) {
            copyRowMirror(yDst + row * width, yBuffer + row * yRowStride, width);
        }
    }

    // 2. Planos U e V -> seleciona o caminho mais rapido sem custo de CPU
    const int chromaHeight = height / 2;
    const int chromaWidth = width / 2;
    NDIlib_FourCC_video_type_e fourCC = NDIlib_FourCC_video_type_NV12;

    if (!mirror && uPixelStride == 1 && vPixelStride == 1) {
        // Caminho nativo I420 planar: zero intercalacao!
        fourCC = NDIlib_FourCC_video_type_I420;
        const int uSize = chromaWidth * chromaHeight;
        uint8_t *uDst = chromaDst;
        uint8_t *vDst = chromaDst + uSize;

        if (uRowStride == chromaWidth && vRowStride == chromaWidth) {
            std::memcpy(uDst, uBuffer, static_cast<size_t>(uSize));
            std::memcpy(vDst, vBuffer, static_cast<size_t>(uSize));
        } else {
            for (int row = 0; row < chromaHeight; ++row) {
                std::memcpy(uDst + row * chromaWidth, uBuffer + row * uRowStride, static_cast<size_t>(chromaWidth));
                std::memcpy(vDst + row * chromaWidth, vBuffer + row * vRowStride, static_cast<size_t>(chromaWidth));
            }
        }
    } else if (!mirror && uPixelStride == 2 && vPixelStride == 2 && (uBuffer + 1 == vBuffer)) {
        // Ja esta em NV12 (UV intercalado): copia direta
        if (uRowStride == width) {
            std::memcpy(chromaDst, uBuffer, static_cast<size_t>(ySize / 2));
        } else {
            for (int row = 0; row < chromaHeight; ++row) {
                std::memcpy(chromaDst + row * width, uBuffer + row * uRowStride, static_cast<size_t>(width));
            }
        }
    } else if (!mirror && uPixelStride == 2 && vPixelStride == 2 && (vBuffer + 1 == uBuffer)) {
        // NV21 (padrao da maioria dos celulares Samsung/MediaTek/Qualcomm):
        // Converte VU -> UV com ARM64 NEON vrev16q_u8 (~20x mais rapido que loop escalar!)
        if (vRowStride == width) {
            swapPairsRow(chromaDst, vBuffer, ySize / 2);
        } else {
            for (int row = 0; row < chromaHeight; ++row) {
                swapPairsRow(chromaDst + row * width, vBuffer + row * vRowStride, width);
            }
        }
    } else if (mirror && uPixelStride == 1 && vPixelStride == 1) {
        // I420 espelhado com NEON
        fourCC = NDIlib_FourCC_video_type_I420;
        const int uSize = chromaWidth * chromaHeight;
        uint8_t *uDst = chromaDst;
        uint8_t *vDst = chromaDst + uSize;
        for (int row = 0; row < chromaHeight; ++row) {
            copyRowMirror(uDst + row * chromaWidth, uBuffer + row * uRowStride, chromaWidth);
            copyRowMirror(vDst + row * chromaWidth, vBuffer + row * vRowStride, chromaWidth);
        }
    } else {
        // Fallback generico (espelhado semi-planar ou strides incomuns)
        for (int row = 0; row < chromaHeight; ++row) {
            const uint8_t *uRow = uBuffer + row * uRowStride;
            const uint8_t *vRow = vBuffer + row * vRowStride;
            uint8_t *uvDstRow = chromaDst + row * width;

            if (!mirror) {
                for (int col = 0; col < chromaWidth; ++col) {
                    uvDstRow[col * 2] = uRow[col * uPixelStride];
                    uvDstRow[col * 2 + 1] = vRow[col * vPixelStride];
                }
            } else {
                for (int col = 0; col < chromaWidth; ++col) {
                    const int srcCol = chromaWidth - 1 - col;
                    uvDstRow[col * 2] = uRow[srcCol * uPixelStride];
                    uvDstRow[col * 2 + 1] = vRow[srcCol * vPixelStride];
                }
            }
        }
    }

    NDIlib_video_frame_v2_t video_frame;
    video_frame.xres = width;
    video_frame.yres = height;
    video_frame.FourCC = fourCC;
    video_frame.frame_rate_N = fpsNum;
    video_frame.frame_rate_D = fpsDen;
    video_frame.picture_aspect_ratio = (height > 0) ? (static_cast<float>(width) / static_cast<float>(height)) : (16.0f / 9.0f);
    video_frame.frame_format_type = NDIlib_frame_format_type_progressive;
    video_frame.timecode = NDIlib_send_timecode_synthesize;
    video_frame.p_data = dstData;
    video_frame.line_stride_in_bytes = width;
    video_frame.p_metadata = nullptr;
    video_frame.timestamp = 0;

    // Envio ASSINCRONO verdadeiro: libera a thread da CameraX imediatamente enquanto o NDI encoda no segundo buffer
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
    // Nao converte nem envia audio se nao houver nenhum receptor conectado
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
