#ifndef RUNNER_QQ_WEBVIEW_H_
#define RUNNER_QQ_WEBVIEW_H_

#include <flutter/method_channel.h>
#include <flutter/standard_method_codec.h>
#include <windows.h>

#include <memory>

class QqWebView {
 public:
  QqWebView(HWND parent, flutter::BinaryMessenger* messenger);
  ~QqWebView();

 private:
  struct Attempt;
  flutter::MethodChannel<flutter::EncodableValue> channel_;
  std::shared_ptr<Attempt> current_;
};

#endif  // RUNNER_QQ_WEBVIEW_H_
