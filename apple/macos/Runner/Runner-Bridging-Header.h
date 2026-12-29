#import <just_audio/AudioPlayer.h>

// just_audio 0.10.6 registers this notification selector in AudioPlayer.m
// but does not expose it in AudioPlayer.h. Only the eager Pipo player
// overrides it. No change to the plugin, or to other playback sessions.
@interface AudioPlayer (PipoItemCompletion)
- (void)onComplete:(NSNotification * _Nonnull)notification NS_SWIFT_NAME(pipoItemEnded(_:));
@end
