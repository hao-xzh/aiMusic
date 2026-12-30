#import "GeneratedPluginRegistrant.h"
#import <just_audio/AudioPlayer.h>
#import <just_audio/IndexedPlayerItem.h>

// just_audio 0.10.6 implements these selectors privately. Expose them only
// to the app's eager AVQueuePlayer subclass, leaving the plugin untouched.
@interface AudioPlayer (PipoQueueEvents)
- (void)onComplete:(NSNotification * _Nonnull)notification NS_SWIFT_NAME(pipoItemEnded(_:));
- (void)onFailToComplete:(NSNotification * _Nonnull)notification NS_SWIFT_NAME(pipoFailedToEnd(_:));
- (void)sendErrorForItem:(IndexedPlayerItem * _Nonnull)item NS_SWIFT_NAME(pipoItemFailed(_:));
- (void)sendError:(NSNumber * _Nonnull)code
     errorMessage:(NSString * _Nonnull)message
       playerItem:(IndexedPlayerItem * _Nonnull)item
     switchToIdle:(BOOL)idle NS_SWIFT_NAME(pipoReportError(_:message:item:idle:));
- (void)complete NS_SWIFT_NAME(pipoComplete());
- (void)broadcastPlaybackEvent NS_SWIFT_NAME(pipoBroadcast());
- (void)updatePosition NS_SWIFT_NAME(pipoUpdatePosition());
@end
