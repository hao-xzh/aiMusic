import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:isolate';
import 'dart:math' as math;
import 'dart:typed_data';

import 'package:flutter/foundation.dart' show ValueListenable, listEquals;
import 'package:flutter/material.dart';
import 'package:flutter/semantics.dart' show CustomSemanticsAction;
import 'package:flutter/services.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:path_provider/path_provider.dart';
import 'package:record/record.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'package:speech_to_text/speech_to_text.dart';
import 'package:url_launcher/url_launcher.dart';

import 'assistant_presentation.dart';
import 'bridge.dart';
import 'core.dart';
import 'desktop_artwork.dart';
import 'desktop_hint.dart';
import 'entry/user_facts.dart' show entryFactsPreferenceKey, entryUserFacts;
import 'music_selection.dart';
import 'music_taste_rules.dart'
    show musicArtistKeys, musicTasteKey, musicTasteValue;
import 'player.dart' show MiniPlayerSurface;

part 'assistant/catalog_tools.dart';
part 'assistant/conversation.dart';
part 'assistant/library_actions.dart';
part 'assistant/live_models.dart';
part 'assistant/presets.dart';
part 'assistant/task_context.dart';
part 'assistant/mcp.dart';
part 'assistant/mixtape.dart';
part 'assistant/playlist_card.dart';
part 'assistant/recovery.dart';
part 'assistant/studio_projects.dart';
part 'assistant/surfaces.dart';
part 'assistant/tools.dart';
part 'assistant/voice.dart';

final _assistants = Expando<_Assistant>();

_Assistant _assistant(Pipo app) => _assistants[app] ??= _Assistant(app);

bool assistantActive(Pipo app) => _assistant(app).live.active;

Listenable assistantActivity(Pipo app) => _assistant(app).live.activity;

void showAssistantCaption(Pipo app, String text) =>
    _assistant(app).showCaption(text);

void resumeAssistantIfSuspended(Pipo app) {
  final owner = _assistants[app];
  if (owner != null && owner._suspended) unawaited(owner.resume());
}

Future<void> clearAssistantConversation(Pipo app) => _assistant(app).clear();

Future<void> startAssistantServices(Pipo app) async {
  final assistant = _assistant(app);
  assistant._accountChanged();
  unawaited(assistant.resumeOnStartup());
  if (app.pref('localMcpEnabled', false)) {
    await assistant.mcp.enable(true);
  }
}

ValueListenable<AssistantMcpStatus> assistantMcpStatus(Pipo app) =>
    _assistant(app).mcp.status;

Future<void> assistantSetMcpEnabled(Pipo app, bool enabled) =>
    _assistant(app).mcp.enable(enabled);

Future<void> assistantRotateMcpToken(Pipo app) => _assistant(app).mcp.rotate();

Json _json(Object? object) =>
    object is Map ? Map<String, dynamic>.from(object) : {};

String _string(Object? object) => object is String ? object.trim() : '';

String _limited(String value, int limit) => value.length > limit
    ? String.fromCharCodes(value.runes.take(limit))
    : value;

class _AssistantFailure implements Exception {
  const _AssistantFailure(this.message);

  final String message;
}
