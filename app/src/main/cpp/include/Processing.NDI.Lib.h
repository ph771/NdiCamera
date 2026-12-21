#pragma once
// Processing.NDI.Lib.h - Declaracoes C/C++ da ABI padrao do NDI 6 SDK para compilacao JNI
// Compativel com NDI 6.3.x e NDI 6.4+ (basta substituir app/src/main/jniLibs/arm64-v8a/libndi.so).

#include <stdint.h>
#include <stdbool.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef void* NDIlib_send_instance_t;

#define NDIlib_FourCC_type_create(ch0, ch1, ch2, ch3) \
    ((uint32_t)(uint8_t)(ch0) | ((uint32_t)(uint8_t)(ch1) << 8) | \
    ((uint32_t)(uint8_t)(ch2) << 16) | ((uint32_t)(uint8_t)(ch3) << 24))

typedef enum NDIlib_FourCC_video_type_e {
    NDIlib_FourCC_video_type_UYVY = NDIlib_FourCC_type_create('U', 'Y', 'V', 'Y'),
    NDIlib_FourCC_video_type_NV12 = NDIlib_FourCC_type_create('N', 'V', '1', '2'),
    NDIlib_FourCC_video_type_I420 = NDIlib_FourCC_type_create('I', '4', '2', '0'),
    NDIlib_FourCC_video_type_BGRA = NDIlib_FourCC_type_create('B', 'G', 'R', 'A'),
    NDIlib_FourCC_video_type_BGRX = NDIlib_FourCC_type_create('B', 'G', 'R', 'X'),
    NDIlib_FourCC_video_type_RGBA = NDIlib_FourCC_type_create('R', 'G', 'B', 'A'),
    NDIlib_FourCC_video_type_RGBX = NDIlib_FourCC_type_create('R', 'G', 'B', 'X')
} NDIlib_FourCC_video_type_e;

typedef enum NDIlib_frame_format_type_e {
    NDIlib_frame_format_type_interleaved = 0,
    NDIlib_frame_format_type_progressive = 1,
    NDIlib_frame_format_type_field_0 = 2,
    NDIlib_frame_format_type_field_1 = 3
} NDIlib_frame_format_type_e;

static const int64_t NDIlib_send_timecode_synthesize = INT64_MAX;

typedef struct NDIlib_send_create_t {
    const char* p_ndi_name;
    const char* p_groups;
    bool clock_video;
    bool clock_audio;
} NDIlib_send_create_t;

typedef struct NDIlib_tally_t {
    bool on_program;
    bool on_preview;
} NDIlib_tally_t;

typedef struct NDIlib_video_frame_v2_t {
    int xres;
    int yres;
    NDIlib_FourCC_video_type_e FourCC;
    int frame_rate_N;
    int frame_rate_D;
    float picture_aspect_ratio;
    NDIlib_frame_format_type_e frame_format_type;
    int64_t timecode;
    uint8_t* p_data;
    int line_stride_in_bytes;
    const char* p_metadata;
    int64_t timestamp;
} NDIlib_video_frame_v2_t;

typedef struct NDIlib_audio_frame_v2_t {
    int sample_rate;
    int no_channels;
    int no_samples;
    int64_t timecode;
    float* p_data;
    int channel_stride_in_bytes;
    const char* p_metadata;
    int64_t timestamp;
} NDIlib_audio_frame_v2_t;

bool NDIlib_initialize(void);
void NDIlib_destroy(void);
const char* NDIlib_version(void);

NDIlib_send_instance_t NDIlib_send_create(const NDIlib_send_create_t* p_create_settings);
void NDIlib_send_destroy(NDIlib_send_instance_t p_instance);
void NDIlib_send_send_video_v2(NDIlib_send_instance_t p_instance, const NDIlib_video_frame_v2_t* p_video_data);
void NDIlib_send_send_video_async_v2(NDIlib_send_instance_t p_instance, const NDIlib_video_frame_v2_t* p_video_data);
void NDIlib_send_send_audio_v2(NDIlib_send_instance_t p_instance, const NDIlib_audio_frame_v2_t* p_audio_data);
bool NDIlib_send_get_tally(NDIlib_send_instance_t p_instance, NDIlib_tally_t* p_tally, uint32_t timeout_in_ms);
int NDIlib_send_get_no_connections(NDIlib_send_instance_t p_instance, uint32_t timeout_in_ms);

#ifdef __cplusplus
}
#endif
