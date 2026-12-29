#pragma once

#include <winrt/Windows.System.Threading.h>
#include <winrt/Windows.Media.Core.h>
#include <winrt/Windows.Media.Playback.h>
#include <winrt/Windows.Foundation.Collections.h>

#include <algorithm>
#include <chrono>
#include <memory>
#include <string>

#include "platform_thread.hpp"

// MediaPlaybackItem.DurationLimit is immutable. Keep the uncut item playing,
// preload the rendered bridge and tail, and advance at the actual media clock
// boundary. All WinRT player access stays on the plugin's platform thread.
class PipoTransition : public std::enable_shared_from_this<PipoTransition> {
  using Player = winrt::Windows::Media::Playback::MediaPlayer;
  using Item = winrt::Windows::Media::Playback::MediaPlaybackItem;
  using List = winrt::Windows::Media::Playback::MediaPlaybackList;
  using State = winrt::Windows::Media::Playback::MediaPlaybackState;
  using Timer = winrt::Windows::System::Threading::ThreadPoolTimer;

 public:
  PipoTransition(const Player& player, const List& list,
                 const std::shared_ptr<PlatformThreadDispatcher>& dispatcher)
      : player_(player), list_(list), dispatcher_(dispatcher) {}

  ~PipoTransition() {
    try {
      if (timer_) timer_.Cancel();
    } catch (...) {
      // An already queued callback only owns a weak reference.
    }
  }

  static void Tag(const Item& item, const std::string* source) {
    if (!source) return;
    try {
      const auto media = item.Source();
      if (!media) return;
      const auto props = media.CustomProperties();
      if (props) {
        props.Insert(L"Pipo.Source", winrt::box_value(winrt::to_hstring(*source)));
      }
    } catch (const winrt::hresult_error&) {
      // Older sources without a property bag can still play in normal order.
    }
  }

  bool Arm(const std::string& source, const std::string& bridge,
           const std::string& tail, int64_t cut_us) {
    const auto items = list_.Items();
    if (cut_us <= 0 || list_.CurrentItemIndex() != 0 || items.Size() < 3 ||
        !Matches(items.GetAt(0), source) || !Matches(items.GetAt(1), bridge) ||
        !Matches(items.GetAt(2), tail)) return false;
    original_ = items.GetAt(0);
    bridge_ = items.GetAt(1);
    tail_ = items.GetAt(2);
    cut_us_ = cut_us;
    return Schedule(true);
  }

 private:
  static bool Matches(const Item& item, const std::string& source) {
    const auto media = item.Source();
    if (!media) return false;
    const auto props = media.CustomProperties();
    return props && props.HasKey(L"Pipo.Source") &&
           winrt::unbox_value<winrt::hstring>(props.Lookup(L"Pipo.Source")) ==
               winrt::to_hstring(source);
  }

  bool Schedule(bool arming) {
    const auto items = list_.Items();
    if (list_.CurrentItemIndex() != 0 || items.Size() < 3 ||
        items.GetAt(0) != original_ || items.GetAt(1) != bridge_ ||
        items.GetAt(2) != tail_) return false;
    const auto session = player_.PlaybackSession();
    if (!session) return false;
    const auto position =
        std::chrono::duration_cast<std::chrono::microseconds>(session.Position()).count();
    const auto remaining = cut_us_ - position;
    if (arming && remaining < 1000000) return false;
    const bool running = session.PlaybackState() == State::Playing;
    if (running && remaining <= 0) {
      list_.MoveTo(1);
      return true;
    }
    // Recheck after a pause, seek or buffer stall. Never advance by wall time.
    const auto delay = running ? std::clamp<int64_t>(remaining, 1000, 500000)
                               : int64_t{100000};
    timer_ = Timer::CreateTimer(
        [weak = weak_from_this(), dispatcher = dispatcher_](const Timer&) {
          dispatcher->Post([weak] {
            if (auto self = weak.lock()) {
              try {
                self->Schedule(false);
              } catch (const winrt::hresult_error&) {
                // Leave the current item intact on a Windows media error.
              }
            }
          });
        }, std::chrono::microseconds(delay));
    return true;
  }

  Player player_;
  List list_;
  std::shared_ptr<PlatformThreadDispatcher> dispatcher_;
  Item original_{nullptr}, bridge_{nullptr}, tail_{nullptr};
  Timer timer_{nullptr};
  int64_t cut_us_ = 0;
};
