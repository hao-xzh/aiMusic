part of '../assistant.dart';

// Old result cards store a logical reference, not a device path. Read only
// its registry entry. Opening history must never resume or update project jobs.
Future<Json> _savedArtifactRecord(String database, String reference) =>
    Isolate.run(() async {
      final data = await File(
        database,
      ).openRead().transform(utf8.decoder).transform(json.decoder).single;
      if (data is! Json || data['files'] is! Json) return <String, dynamic>{};
      return _json(data['files'][reference]);
    });

Future<File?> _savedArtifactFile(Pipo app, String reference) async {
  final owner = base64Url
      .encode(
        utf8.encode(
          jsonEncode([
            for (final provider in ['netease', 'qq'])
              _json(app.accounts[provider])['id']?.toString(),
          ]),
        ),
      )
      .replaceAll('=', '');
  try {
    final support = await getApplicationSupportDirectory();
    final record = await _savedArtifactRecord(
      '${support.path}/Pipo Studio Projects/$owner.json',
      reference,
    );
    final root = _string(record['root']);
    if (root != 'media' && root != 'renders') return null;
    final relative = record['relative'];
    if (relative is! String ||
        relative.trim().isEmpty ||
        relative.contains('\\') ||
        relative.contains('\u0000') ||
        RegExp(r'^[A-Za-z]:').hasMatch(relative) ||
        relative
            .split('/')
            .any((part) => part.isEmpty || part == '.' || part == '..')) {
      return null;
    }
    final base = root == 'renders'
        ? Directory(
            '${(await getApplicationDocumentsDirectory()).path}/Pipo Studio',
          )
        : support;
    final file = File('${base.path}/$relative');
    final stat = await file.stat();
    if (stat.type != FileSystemEntityType.file ||
        stat.size <= 0 ||
        stat.size != record['bytes'] ||
        stat.modified.millisecondsSinceEpoch != record['mtime_ms']) {
      return null;
    }
    final canonical = await file.resolveSymbolicLinks();
    final parent = await base.resolveSymbolicLinks();
    return canonical.startsWith('$parent${Platform.pathSeparator}')
        ? File(canonical)
        : null;
  } on FileSystemException {
    return null;
  }
}
