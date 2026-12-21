// NdiBridge.h - Ponte NDI Objective-C++ para Swift (iOS)
#import <Foundation/Foundation.h>
#import <CoreVideo/CoreVideo.h>

NS_ASSUME_NONNULL_BEGIN

@interface NdiBridge : NSObject

+ (instancetype)sharedInstance;

- (BOOL)initSenderWithName:(NSString *)streamName;
- (void)sendVideoFrame:(CVPixelBufferRef)pixelBuffer fpsNum:(int)fpsNum fpsDen:(int)fpsDen mirror:(BOOL)mirror;
- (void)sendAudioPCM16:(NSData *)pcmData samples:(int)numSamples sampleRate:(int)sampleRate channels:(int)numChannels;
- (int)getTallyState;
- (int)getConnections;
- (void)releaseSender;

@end

NS_ASSUME_NONNULL_END
