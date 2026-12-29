#import "GeneratedPluginRegistrant.h"
#import <just_audio/AudioPlayer.h>

// just_audio 0.10.6 implements these selectors privately. Expose them only
// to the app's eager AVQueuePlayer subclass, leaving the plugin untouched.
@interface AudioPlayer (PipoQueueEvents)
- (void)onComplete:(NSNotification * _Nonnull)notification NS_SWIFT_NAME(pipoItemEnded(_:));
- (void)broadcastPlaybackEvent NS_SWIFT_NAME(pipoBroadcast());
- (void)updatePosition NS_SWIFT_NAME(pipoUpdatePosition());
@end
