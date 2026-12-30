import 'dart:convert';
import 'dart:ffi';
import 'dart:io' show Platform;
import 'dart:isolate';

import 'package:ffi/ffi.dart';
import 'package:path/path.dart' as path;

class Bridge {
  Bridge._();

  static Future<void> init(String directory) async {
    await call('bridge_init', {'appDataDir': directory});
  }

  static Future<dynamic> call(
    String command, [
    Map<String, dynamic> args = const {},
  ]) => callMapped<dynamic>(command, args, _identity);

  static dynamic _identity(dynamic value) => value;

  // One independent worker can signal a whole transition, even when both
  // track analyses are occupying their own workers. Use the same native
  // cancellation path for active requests and jobs that have yet to start.
  static Future<void> cancelAudioRequests(List<String> ids) => Isolate.run(() {
    for (final id in ids) {
      try {
        _invokeAndDecode(
          'audio_cancel_features',
          jsonEncode({'requestId': id}),
        );
      } on BridgeException {
        // Cancellation is best effort. Still signal the remaining requests.
      }
    }
  });

  // Use a static projector so no UI state is sent to the bridge isolate.
  static Future<T> callMapped<T>(
    String command,
    Map<String, dynamic> args,
    T Function(dynamic) project,
  ) async {
    if (command.isEmpty || command.contains('\u0000')) {
      throw const BridgeException('invalid_arguments');
    }

    // Each call runs independently so cancellation can reach Rust while an
    // analysis or Studio job occupies a worker.
    return _inWorker(command, args, project);
  }
}

class BridgeException implements Exception {
  const BridgeException(this.code, {this.retryAfterMs = 0});

  // Only a bounded error category and delay may leave the bridge isolate.
  factory BridgeException._model(String error) {
    final raw = error.toLowerCase();
    if (raw.contains('native_web_search_unavailable')) {
      return const BridgeException('web_search_unavailable');
    }
    if (raw.contains('context_length_exceeded') ||
        raw.contains('context_window_exceeded')) {
      return const BridgeException('context_full');
    }
    final status = RegExp(r'\bhttp\s+([45]\d\d)\b').firstMatch(raw)?[1];
    if (status != null) {
      if (status.startsWith('5') ||
          const {'408', '425', '429'}.contains(status)) {
        final delay = RegExp(
          r'\bretry_after_ms=(\d{1,8})\b',
        ).firstMatch(raw)?[1];
        return BridgeException(
          'model_busy',
          retryAfterMs: (int.tryParse(delay ?? '') ?? 0).clamp(0, 60000),
        );
      }
      return const BridgeException('native_failure');
    }
    if (RegExp(
      r'\b(transport_\w+|response_json_\w+|timeout|timed out|network)\b|流式响应在完成前中断|读取响应体失败|响应解析失败|sse事件格式错误',
    ).hasMatch(raw)) {
      return const BridgeException('model_transport');
    }
    return const BridgeException('native_failure');
  }

  final int retryAfterMs;

  final String code;

  String get message => switch (code) {
    'invalid_arguments' => '原生服务参数无效。',
    'not_initialized' => '原生服务尚未初始化。',
    'already_initialized' => '原生服务已使用其他数据目录初始化。',
    'data_directory_unavailable' => '无法打开原生服务数据目录。',
    'bridge_unavailable' => '无法加载原生服务。',
    'invalid_response' => '原生服务返回了无效数据。',
    'cancelled' => '音频处理已取消。',
    'studio_transform_failed' => '音频变速或移调失败。',
    _ => '原生服务请求失败。',
  };

  @override
  String toString() => message;
}

typedef _InvokeNative = Pointer<Utf8> Function(Pointer<Utf8>, Pointer<Utf8>);
typedef _FreeNative = Void Function(Pointer<Utf8>);

final _library = Platform.isWindows
    ? DynamicLibrary.open(
        path.join(
          path.dirname(Platform.resolvedExecutable),
          'pipo_apple_bridge.dll',
        ),
      )
    : Platform.isAndroid
    ? DynamicLibrary.open('libpipo_apple_bridge.so')
    : DynamicLibrary.process();
final _invoke = _library.lookupFunction<_InvokeNative, _InvokeNative>(
  'pipo_apple_bridge_invoke',
);
final _free = _library
    .lookupFunction<_FreeNative, void Function(Pointer<Utf8>)>(
      'pipo_apple_bridge_free',
    );

Future<T> _inWorker<T>(
  String command,
  Map<String, dynamic> args,
  T Function(dynamic) project,
) => Isolate.run(() {
  final String payload;
  try {
    payload = jsonEncode(args);
  } on JsonUnsupportedObjectError {
    throw const BridgeException('invalid_arguments');
  }
  return project(_invokeAndDecode(command, payload));
});

dynamic _invokeAndDecode(String command, String payload) {
  final Pointer<Utf8> Function(Pointer<Utf8>, Pointer<Utf8>) invoke;
  final void Function(Pointer<Utf8>) free;
  try {
    invoke = _invoke;
    free = _free;
  } on ArgumentError {
    throw const BridgeException('bridge_unavailable');
  }

  return using((arena) {
    final response = invoke(
      command.toNativeUtf8(allocator: arena),
      payload.toNativeUtf8(allocator: arena),
    );
    if (response == nullptr) {
      throw const BridgeException('invalid_response');
    }

    final dynamic value;
    try {
      value = jsonDecode(response.toDartString());
    } on FormatException {
      throw const BridgeException('invalid_response');
    } finally {
      free(response);
    }

    if (value is Map<String, dynamic>) {
      final code = value['_pipoAppleError'];
      if (code is String) {
        throw BridgeException(code);
      }
      // Providers can echo endpoint URLs or credentials in error messages.
      // Keep raw payloads inside the worker and expose only controlled errors.
      final error = value['error'];
      if (error is String && error.trim().isNotEmpty) {
        if (command == 'ai_chat_tools' && value['_pipoAiRequest'] is Map) {
          throw BridgeException._model(error);
        }
        throw const BridgeException('native_failure');
      }
      if (value['_pipoAiRequest'] is Map<String, dynamic>) {
        if (!value.containsKey('result')) {
          throw const BridgeException('invalid_response');
        }
        return value['result'];
      }
    }
    return value;
  });
}
