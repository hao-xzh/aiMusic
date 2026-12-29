import 'dart:async';
import 'dart:convert';
import 'dart:math' as math;
import 'dart:typed_data';
import 'dart:ui' as ui;

import 'package:flutter/foundation.dart'
    show TargetPlatform, defaultTargetPlatform;
import 'package:flutter/material.dart';
import 'package:flutter/scheduler.dart';
import 'package:flutter/services.dart';
import 'package:qr_flutter/qr_flutter.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'apple_music.dart';
import 'assistant.dart';
import 'bridge.dart';
import 'core.dart';
import 'desktop_artwork.dart';
import 'entry/qr_panel.dart';
import 'entry/user_facts.dart';
import 'qq.dart';

export 'entry/user_facts.dart' show entryUserFacts;

part 'entry/ai_settings.dart';
part 'entry/cover.dart';
part 'entry/login.dart';
part 'entry/ribbon.dart';
part 'entry/settings.dart';
part 'entry/surface.dart';
part 'entry/welcome.dart';

class EntryPage extends StatelessWidget {
  const EntryPage(this.app, {super.key, this.page});

  final Pipo app;
  final PageId? page;

  @override
  Widget build(BuildContext context) => switch (page ?? app.page) {
    PageId.welcome => _Welcome(app),
    PageId.login => _Login(app),
    PageId.settings => _Settings(app),
    PageId.aiSettings => _AiSettings(app),
    _ => const SizedBox.shrink(),
  };
}
