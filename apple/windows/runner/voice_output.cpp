#include "voice_output.h"

#include <flutter/standard_method_codec.h>

using flutter::EncodableMap;
using flutter::EncodableValue;

VoiceOutput::VoiceOutput(flutter::BinaryMessenger* messenger)
    : channel_(messenger, "pipo/voice",
               &flutter::StandardMethodCodec::GetInstance()) {
  channel_.SetMethodCallHandler([this](const auto& call, auto result) {
    if (call.method_name() == "stop") {
      Stop();
      result->Success();
      return;
    }
    if (call.method_name() != "write") {
      result->NotImplemented();
      return;
    }
    const auto* args = std::get_if<EncodableMap>(call.arguments());
    if (args) {
      const auto data = args->find(EncodableValue("pcm"));
      const auto rate = args->find(EncodableValue("sampleRate"));
      if (data != args->end() && rate != args->end()) {
        const auto* bytes = std::get_if<std::vector<uint8_t>>(&data->second);
        const auto* hz = std::get_if<int32_t>(&rate->second);
        if (bytes && hz && *hz == 24000 && Write(*bytes)) {
          result->Success();
          return;
        }
      }
    }
    result->Error("audio_output", "Unable to play voice audio");
  });
}

VoiceOutput::~VoiceOutput() {
  channel_.SetMethodCallHandler(nullptr);
  Stop();
}

bool VoiceOutput::Write(const std::vector<uint8_t>& bytes) {
  if (bytes.empty()) return true;
  if (bytes.size() % 2 != 0 || bytes.size() > MAXDWORD) return false;
  if (!device_) {
    WAVEFORMATEX format{WAVE_FORMAT_PCM, 1, 24000, 48000, 2, 16, 0};
    if (waveOutOpen(&device_, WAVE_MAPPER, &format, 0, 0, CALLBACK_NULL) !=
        MMSYSERR_NOERROR) {
      device_ = nullptr;
      return false;
    }
  }
  while (!blocks_.empty()) {
    auto& head = blocks_.front().header;
    if (waveOutUnprepareHeader(device_, &head, sizeof(head)) !=
        MMSYSERR_NOERROR) break;
    blocks_.pop_front();
  }
  auto& block = blocks_.emplace_back();
  block.pcm = bytes;
  auto& header = block.header;
  header.lpData = reinterpret_cast<char*>(block.pcm.data());
  header.dwBufferLength = static_cast<DWORD>(block.pcm.size());
  if (waveOutPrepareHeader(device_, &header, sizeof(header)) !=
      MMSYSERR_NOERROR) {
    blocks_.pop_back();
    return false;
  }
  if (waveOutWrite(device_, &header, sizeof(header)) != MMSYSERR_NOERROR) {
    Stop();
    return false;
  }
  return true;
}

void VoiceOutput::Stop() {
  if (!device_) return;
  waveOutReset(device_);
  for (auto& block : blocks_) {
    waveOutUnprepareHeader(device_, &block.header, sizeof(WAVEHDR));
  }
  waveOutClose(device_);
  device_ = nullptr;
  blocks_.clear();
}
