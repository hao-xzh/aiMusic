#include "qq_webview.h"

#include <WebView2.h>
#include <wrl.h>

#include <string>
#include <utility>

#include "utils.h"

namespace {
using flutter::EncodableMap;
using flutter::EncodableValue;
using Microsoft::WRL::Callback;
using Microsoft::WRL::ComPtr;
using Reply = std::unique_ptr<flutter::MethodResult<EncodableValue>>;

template <typename T>
const T* Field(const EncodableMap& args, const char* name) {
  const auto it = args.find(EncodableValue(name));
  return it == args.end() ? nullptr : std::get_if<T>(&it->second);
}

std::wstring Text(const EncodableMap& args, const char* name) {
  const auto* value = Field<std::string>(args, name);
  if (!value || value->empty()) return {};
  const int size = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS,
                                       value->c_str(), -1, nullptr, 0);
  if (size < 2) return {};
  std::wstring text(size, L'\0');
  MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, value->c_str(), -1,
                      text.data(), size);
  text.pop_back();
  return text;
}

template <typename T>
std::wstring UriOf(T* args) {
  LPWSTR raw = nullptr;
  if (FAILED(args->get_Uri(&raw)) || !raw) return {};
  std::wstring uri(raw);
  CoTaskMemFree(raw);
  return uri;
}
}  // namespace

// Every async COM handler holds only the attempt's weak reference. Refresh,
// back and engine teardown can all happen before the controller is ready.
struct QqWebView::Attempt : std::enable_shared_from_this<Attempt> {
  int id;
  RECT bounds{};
  std::wstring url, redirect, profile;
  Reply reply;
  ComPtr<ICoreWebView2Controller> controller;

  Attempt(int number, const EncodableMap& args, Reply result)
      : id(number), url(Text(args, "url")), redirect(Text(args, "redirect")),
        profile(Text(args, "profile")), reply(std::move(result)) {}

  ~Attempt() {
    if (controller) controller->Close();
    if (reply) reply->Success();
  }

  void Fail() {
    if (reply) reply->Error("webview", "Authorization view failed");
    reply.reset();
  }

  void Start(HWND parent) {
    const auto weak = weak_from_this();
    const auto hr = CreateCoreWebView2EnvironmentWithOptions(
        nullptr, profile.c_str(), nullptr,
        Callback<ICoreWebView2CreateCoreWebView2EnvironmentCompletedHandler>(
            [weak, parent](HRESULT status, ICoreWebView2Environment* env) {
              auto self = weak.lock();
              if (!self || !self->reply) return S_OK;
              if (FAILED(status) || !env) {
                self->Fail();
                return S_OK;
              }
              const auto created = env->CreateCoreWebView2Controller(
                  parent,
                  Callback<ICoreWebView2CreateCoreWebView2ControllerCompletedHandler>(
                      [weak](HRESULT code, ICoreWebView2Controller* view) {
                        auto attempt = weak.lock();
                        if (!attempt || !attempt->reply) {
                          if (view) view->Close();
                        } else if (FAILED(code) || !view || !attempt->Show(view)) {
                          attempt->Fail();
                        }
                        return S_OK;
                      }).Get());
              if (FAILED(created)) self->Fail();
              return S_OK;
            }).Get());
    if (FAILED(hr)) Fail();
  }

  bool Intercept(const std::wstring& uri) {
    if (!reply || uri.rfind(L"https://", 0) != 0) return true;
    if (uri != redirect && uri.rfind(redirect + L"?", 0) != 0) return false;
    auto result = std::move(reply);
    result->Success(EncodableValue(Utf8FromUtf16(uri.c_str())));
    return true;
  }

  bool Show(ICoreWebView2Controller* view) {
    controller = view;
    ComPtr<ICoreWebView2> web;
    if (FAILED(view->get_CoreWebView2(&web)) || !web ||
        FAILED(view->put_Bounds(bounds))) return false;
    const auto weak = weak_from_this();
    EventRegistrationToken token{};
    // Only top-level navigations may return the OAuth code. Leave the
    // provider's QR iframe alone and validate state again in Dart.
    if (FAILED(web->add_NavigationStarting(
            Callback<ICoreWebView2NavigationStartingEventHandler>(
                [weak](ICoreWebView2*, ICoreWebView2NavigationStartingEventArgs* args) {
                  auto self = weak.lock();
                  if (!self || self->Intercept(UriOf(args))) args->put_Cancel(TRUE);
                  return S_OK;
                }).Get(), &token))) return false;
    if (FAILED(web->add_NewWindowRequested(
            Callback<ICoreWebView2NewWindowRequestedEventHandler>(
                [weak](ICoreWebView2* sender, ICoreWebView2NewWindowRequestedEventArgs* args) {
                  args->put_Handled(TRUE);
                  const auto uri = UriOf(args);
                  if (auto self = weak.lock()) {
                    if (!self->Intercept(uri) && FAILED(sender->Navigate(uri.c_str()))) {
                      self->Fail();
                    }
                  }
                  return S_OK;
                }).Get(), &token))) return false;
    if (FAILED(web->add_NavigationCompleted(
            Callback<ICoreWebView2NavigationCompletedEventHandler>(
                [weak](ICoreWebView2*, ICoreWebView2NavigationCompletedEventArgs* args) {
                  BOOL success = FALSE;
                  COREWEBVIEW2_WEB_ERROR_STATUS status{};
                  if (SUCCEEDED(args->get_IsSuccess(&success)) && !success &&
                      SUCCEEDED(args->get_WebErrorStatus(&status)) &&
                      status != COREWEBVIEW2_WEB_ERROR_STATUS_OPERATION_CANCELED) {
                    if (auto self = weak.lock()) self->Fail();
                  }
                  return S_OK;
                }).Get(), &token))) return false;
    return SUCCEEDED(view->put_IsVisible(TRUE)) &&
           SUCCEEDED(web->Navigate(url.c_str()));
  }
};

QqWebView::QqWebView(HWND parent, flutter::BinaryMessenger* messenger)
    : channel_(messenger, "pipo/qq_webview",
               &flutter::StandardMethodCodec::GetInstance()) {
  channel_.SetMethodCallHandler([this, parent](const auto& call, Reply result) {
    const auto* args = std::get_if<EncodableMap>(call.arguments());
    const auto* id = args ? Field<int32_t>(*args, "id") : nullptr;
    if (!id) return result->Error("arguments", "Missing attempt");
    const auto& method = call.method_name();
    if (method == "close") {
      if (current_ && current_->id == *id) current_.reset();
      return result->Success();
    }
    const auto* left = Field<int32_t>(*args, "left");
    const auto* top = Field<int32_t>(*args, "top");
    const auto* right = Field<int32_t>(*args, "right");
    const auto* bottom = Field<int32_t>(*args, "bottom");
    if (!left || !top || !right || !bottom || *right <= *left || *bottom <= *top) {
      return result->Error("arguments", "Invalid bounds");
    }
    const RECT bounds{*left, *top, *right, *bottom};
    if (method == "open") {
      current_ = std::make_shared<Attempt>(*id, *args, std::move(result));
      current_->bounds = bounds;
      if (current_->profile.empty() || current_->redirect.empty() ||
          current_->url.rfind(L"https://", 0) != 0) {
        current_->Fail();
      } else {
        current_->Start(parent);
      }
    } else if (method == "resize") {
      if (current_ && current_->id == *id) {
        current_->bounds = bounds;
        if (current_->controller && FAILED(current_->controller->put_Bounds(bounds))) {
          current_->Fail();
        }
      }
      result->Success();
    } else {
      result->NotImplemented();
    }
  });
}

QqWebView::~QqWebView() {
  channel_.SetMethodCallHandler(nullptr);
  current_.reset();
}
