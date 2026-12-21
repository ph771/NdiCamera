// NdiBridge.mm - Implementação Nativa NDI SDK para iOS (Swift Interop)
#import "NdiBridge.h"
#include <Processing.NDI.Lib.h>
#include <mutex>
#include <vector>

@implementation NdiBridge {
    NDIlib_send_instance_t _pNDI_send;
    std::mutex _videoMutex;
    std::mutex _audioMutex;
    std::vector<float> _audioFloatBuffer;
    BOOL _isRunning;
}

+ (instancetype)sharedInstance {
    static NdiBridge *instance = nil;
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        instance = [[NdiBridge alloc] init];
    });
    return instance;
}

- (instancetype)init {
    self = [super init];
    if (self) {
        _pNDI_send = nullptr;
        _isRunning = NO;
    }
    return self;
}

- (BOOL)initSenderWithName:(NSString *)streamName {
    if (!NDIlib_initialize()) {
        NSLog(@"[NDI iOS] Falha ao inicializar NDI SDK.");
        return NO;
    }

    if (_pNDI_send != nullptr) {
        NDIlib_send_send_video_v2(_pNDI_send, nullptr);
        NDIlib_send_destroy(_pNDI_send);
        _pNDI_send = nullptr;
    }

    NDIlib_send_create_t send_create_desc;
    send_create_desc.p_ndi_name = [streamName UTF8String];
    send_create_desc.p_groups = nullptr;
    send_create_desc.clock_video = false;
    send_create_desc.clock_audio = false;

    _pNDI_send = NDIlib_send_create(&send_create_desc);
    if (_pNDI_send == nullptr) {
        NSLog(@"[NDI iOS] Erro ao criar instancia de envio NDI.");
        return NO;
    }

    _isRunning = YES;
    NSLog(@"[NDI iOS] Transmissor NDI carregado no iOS com sucesso!");
    return YES;
}

- (void)sendVideoFrame:(CVPixelBufferRef)pixelBuffer fpsNum:(int)fpsNum fpsDen:(int)fpsDen mirror:(BOOL)mirror {
    if (!_isRunning || _pNDI_send == nullptr || pixelBuffer == NULL) return;

    std::lock_guard<std::mutex> lock(_videoMutex);
    if (!_isRunning || _pNDI_send == nullptr) return;

    CVPixelBufferLockBaseAddress(pixelBuffer, kCVPixelBufferLock_ReadOnly);

    size_t width = CVPixelBufferGetWidth(pixelBuffer);
    size_t height = CVPixelBufferGetHeight(pixelBuffer);
    uint8_t *yData = (uint8_t *)CVPixelBufferGetBaseAddressOfPlane(pixelBuffer, 0);

    if (yData != NULL) {
        NDIlib_video_frame_v2_t video_frame;
        video_frame.xres = (int)width;
        video_frame.yres = (int)height;
        video_frame.FourCC = NDIlib_FourCC_video_type_NV12;
        video_frame.frame_rate_N = fpsNum;
        video_frame.frame_rate_D = fpsDen;
        video_frame.picture_aspect_ratio = 16.0f / 9.0f;
        video_frame.frame_format_type = NDIlib_frame_format_type_progressive;
        video_frame.timecode = NDIlib_send_timecode_synthesize;
        video_frame.p_data = yData;
        video_frame.line_stride_in_bytes = (int)CVPixelBufferGetBytesPerRowOfPlane(pixelBuffer, 0);

        NDIlib_send_send_video_v2(_pNDI_send, &video_frame);
    }

    CVPixelBufferUnlockBaseAddress(pixelBuffer, kCVPixelBufferLock_ReadOnly);
}

- (void)sendAudioPCM16:(NSData *)pcmData samples:(int)numSamples sampleRate:(int)sampleRate channels:(int)numChannels {
    if (!_isRunning || _pNDI_send == nullptr || pcmData == nil) return;

    std::lock_guard<std::mutex> lock(_audioMutex);
    if (!_isRunning || _pNDI_send == nullptr) return;

    int totalSamples = numSamples * numChannels;
    if (_audioFloatBuffer.size() < (size_t)totalSamples) {
        _audioFloatBuffer.resize(totalSamples);
    }

    const int16_t *pcm16 = (const int16_t *)[pcmData bytes];
    constexpr float kNorm = 1.0f / 32768.0f;

    for (int i = 0; i < totalSamples; ++i) {
        _audioFloatBuffer[i] = (float)pcm16[i] * kNorm;
    }

    NDIlib_audio_frame_v2_t audio_frame;
    audio_frame.sample_rate = sampleRate;
    audio_frame.no_channels = numChannels;
    audio_frame.no_samples = numSamples;
    audio_frame.timecode = NDIlib_send_timecode_synthesize;
    audio_frame.p_data = _audioFloatBuffer.data();
    audio_frame.channel_stride_in_bytes = numSamples * (int)sizeof(float);

    NDIlib_send_send_audio_v2(_pNDI_send, &audio_frame);
}

- (int)getTallyState {
    if (!_isRunning || _pNDI_send == nullptr) return 0;
    NDIlib_tally_t tally;
    if (!NDIlib_send_get_tally(_pNDI_send, &tally, 0)) return 0;

    int mask = 0;
    if (tally.on_program) mask |= 1;
    if (tally.on_preview) mask |= 2;
    return mask;
}

- (int)getConnections {
    if (!_isRunning || _pNDI_send == nullptr) return 0;
    return NDIlib_send_get_no_connections(_pNDI_send, 0);
}

- (void)releaseSender {
    _isRunning = NO;
    std::lock_guard<std::mutex> lockVid(_videoMutex);
    std::lock_guard<std::mutex> lockAud(_audioMutex);

    if (_pNDI_send != nullptr) {
        NDIlib_send_send_video_v2(_pNDI_send, nullptr);
        NDIlib_send_destroy(_pNDI_send);
        _pNDI_send = nullptr;
    }
    NDIlib_destroy();
}

@end
