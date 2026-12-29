#ifndef RUNNER_VOICE_OUTPUT_H_
#define RUNNER_VOICE_OUTPUT_H_

#include <windows.h>
#include <mmsystem.h>

#include <flutter/encodable_value.h>
#include <flutter/method_channel.h>

#include <list>
#include <vector>

// The assistant streams mono PCM16. Keep complete buffers at stable addresses
// until the wave device returns ownership to the platform thread.
class VoiceOutput {
 public:
  explicit VoiceOutput(flutter::BinaryMessenger* messenger);
  ~VoiceOutput();

 private:
  struct Block {
    WAVEHDR header{};
    std::vector<uint8_t> pcm;
  };

  bool Write(const std::vector<uint8_t>& bytes);
  void Stop();

  flutter::MethodChannel<flutter::EncodableValue> channel_;
  HWAVEOUT device_ = nullptr;
  std::list<Block> blocks_;
};

#endif  // RUNNER_VOICE_OUTPUT_H_
