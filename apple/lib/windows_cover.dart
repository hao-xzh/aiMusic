import 'dart:io';
import 'dart:isolate';

import 'package:file_selector_platform_interface/file_selector_platform_interface.dart';
import 'package:file_selector_windows/file_selector_windows.dart';
import 'package:image/image.dart' as image;
import 'package:path/path.dart' as path;
import 'package:path_provider/path_provider.dart';

/// Keep only an app-owned JPEG so moving the original cannot break a playlist.
Future<String?> pickWindowsCover() async {
  final selected = await FileSelectorWindows().openFile(
    acceptedTypeGroups: const [
      XTypeGroup(
        label: '图片',
        extensions: ['jpg', 'jpeg', 'png', 'webp', 'bmp'],
      ),
    ],
  );
  if (selected == null) return null;

  final source = selected.path;
  final support = await getApplicationSupportDirectory();
  final directory = Directory(path.join(support.path, 'PipoCovers'));
  await directory.create(recursive: true);
  final destination = path.join(
    directory.path,
    '${DateTime.now().microsecondsSinceEpoch}.jpg',
  );
  return Isolate.run(() => _writeCover(source, destination));
}

String _writeCover(String source, String destination) {
  final content = File(source).readAsBytesSync();
  final decoded = image.decodeImage(content, frame: 0);
  if (decoded == null) throw const FormatException('无法读取图片');
  var photo = image.bakeOrientation(decoded);
  if (photo.width > 1280 || photo.height > 1280) {
    photo = image.copyResize(
      photo,
      width: photo.width >= photo.height ? 1280 : null,
      height: photo.height > photo.width ? 1280 : null,
      interpolation: image.Interpolation.average,
    );
  }
  final bytes = image.encodeJpg(photo, quality: 90);
  final target = File(destination);
  try {
    target.writeAsBytesSync(bytes, flush: true);
  } on FileSystemException {
    if (target.existsSync()) target.deleteSync();
    rethrow;
  }
  return destination;
}
