#include <flutter/dart_project.h>
#include <flutter/flutter_view_controller.h>
#include <windows.h>
#include <algorithm>

#include "flutter_window.h"
#include "utils.h"

int APIENTRY wWinMain(_In_ HINSTANCE instance, _In_opt_ HINSTANCE prev,
                      _In_ wchar_t *command_line, _In_ int show_command) {
  // Attach to console when present (e.g., 'flutter run') or create a
  // new console when running with a debugger.
  if (!::AttachConsole(ATTACH_PARENT_PROCESS) && ::IsDebuggerPresent()) {
    CreateAndAttachConsole();
  }

  // Initialize COM, so that it is available for use in the library and/or
  // plugins.
  ::CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
  // The installer checks this handle before replacing files. Multiple
  // windows can share it without taking ownership of the mutex.
  HANDLE running = CreateMutexW(nullptr, FALSE, L"Local\\PipoDesktop.Running");

  flutter::DartProject project(L"data");

  std::vector<std::string> command_line_arguments =
      GetCommandLineArguments();

  project.set_dart_entrypoint_arguments(std::move(command_line_arguments));

  FlutterWindow window(project);
  RECT work{};
  SystemParametersInfo(SPI_GETWORKAREA, 0, &work, 0);
  const auto dpi = static_cast<int>(GetDpiForSystem());
  const auto width = MulDiv(work.right - work.left, 96, dpi);
  const auto height = MulDiv(work.bottom - work.top, 96, dpi);
  const auto w = std::clamp(width - 48, 540, 1240);
  const auto h = std::clamp(height - 48, 520, 830);
  Win32Window::Point origin(
      std::max(0, MulDiv(work.left, 96, dpi) + (width - w) / 2),
      std::max(0, MulDiv(work.top, 96, dpi) + (height - h) / 2));
  Win32Window::Size size(w, h);
  if (!window.Create(L"Pipo", origin, size)) {
    return EXIT_FAILURE;
  }
  window.SetQuitOnClose(true);

  ::MSG msg;
  while (::GetMessage(&msg, nullptr, 0, 0)) {
    ::TranslateMessage(&msg);
    ::DispatchMessage(&msg);
  }

  if (running) CloseHandle(running);
  ::CoUninitialize();
  return EXIT_SUCCESS;
}
