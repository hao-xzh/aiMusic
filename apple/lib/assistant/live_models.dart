part of '../assistant.dart';

const assistantDefaultLiveModel = 'gpt-live-1.1';
const _liveModelPreference = 'pipo_ai_live_model';
const _liveModelTimeout = Duration(seconds: 12);
final _liveModelId = RegExp(r'^gpt-live(?:-[a-z0-9.]+)*$');
final _nonCallModel = RegExp(
  r'-(?:transcri[^-]*|audio|voice|voices|speech|tts)(?:-|$)',
);

bool _isLiveCallModel(String model) =>
    _liveModelId.hasMatch(model) && !_nonCallModel.hasMatch(model);

Future<String?> assistantLiveModel() async {
  final model = await SharedPreferencesAsync().getString(_liveModelPreference);
  return model != null && _isLiveCallModel(model) ? model : null;
}

Future<void> assistantSetLiveModel(String model) async {
  if (!_isLiveCallModel(model)) {
    throw const _AssistantFailure('请选择有效的 GPT-Live 通话模型');
  }
  await SharedPreferencesAsync().setString(_liveModelPreference, model);
}

Future<List<String>> assistantFetchLiveModels() async {
  final credentials = _json(await Bridge.call('ai_live_credentials'));
  final key = _string(credentials['apiKey']);
  if (key.isEmpty || key.codeUnits.any((value) => value < 33 || value > 126)) {
    throw const _AssistantFailure('请先填写有效的 OpenAI API Key');
  }

  final client = HttpClient()..connectionTimeout = _liveModelTimeout;
  try {
    return await _fetchLiveModelPages(client, key).timeout(_liveModelTimeout);
  } finally {
    client.close(force: true);
  }
}

Future<List<String>> _fetchLiveModelPages(HttpClient client, String key) async {
  final models = <String>{};
  final cursors = <String>{};
  String? after;
  do {
    final uri = Uri.https('api.openai.com', '/v1/models', {'after': ?after});
    final request = await client.getUrl(uri);
    request.followRedirects = false;
    request.headers.set(HttpHeaders.authorizationHeader, 'Bearer $key');
    final response = await request.close();
    if (response.statusCode != HttpStatus.ok) {
      throw const _AssistantFailure('通话模型列表刷新失败');
    }
    final page = _json(jsonDecode(await utf8.decoder.bind(response).join()));
    final data = page['data'];
    if (data is! List) {
      throw const _AssistantFailure('通话模型列表格式有误');
    }
    for (final row in data) {
      final model = _string(_json(row)['id']);
      if (_isLiveCallModel(model)) models.add(model);
    }
    after = null;
    if (page['has_more'] == true) {
      final cursor = _string(page['last_id']);
      if (cursor.isEmpty || !cursors.add(cursor)) {
        throw const _AssistantFailure('通话模型列表分页有误');
      }
      after = cursor;
    }
  } while (after != null);
  return models.toList()..sort();
}
