import '../core.dart';

/// The assistant reads facts from the currently connected account pair.
String entryUserFacts(Pipo app) => app.pref(entryFactsPreferenceKey(app), '');

String entryFactsPreferenceKey(Pipo app) {
  String identity(String provider) {
    final account = app.accounts[provider];
    final id = account is Map ? account['id'] : null;
    return Uri.encodeComponent(id?.toString() ?? '');
  }

  return 'userFacts:${identity('netease')}:${identity('qq')}';
}
