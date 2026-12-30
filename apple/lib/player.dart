import 'dart:async';
import 'dart:math' as math;
import 'dart:typed_data';
import 'dart:ui' as ui;

import 'package:flutter/foundation.dart'
    show TargetPlatform, ValueListenable, defaultTargetPlatform, kIsWeb;
import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/physics.dart';
import 'package:flutter/scheduler.dart';
import 'package:flutter/semantics.dart';
import 'package:flutter/services.dart'
    show KeyDownEvent, LogicalKeyboardKey, SystemUiOverlayStyle;
import 'package:flutter_svg/flutter_svg.dart';
import 'package:video_player/video_player.dart';
import 'package:xml/xml.dart';

import 'assistant.dart'
    show AssistantCaption, AssistantOrb, assistantActive, assistantActivity;
import 'assistant_presentation.dart';
import 'browse.dart'
    show
        DiscCatalogBackground,
        DiscCatalogOverlay,
        phoneSettingsButton,
        showQueueDiscActions,
        showPlayingTrackActions;
import 'core.dart';
import 'desktop_artwork.dart';
import 'desktop_hint.dart';
import 'desktop_disc.dart';
import 'desktop_disc_catalog.dart';
import 'desktop_film.dart';
import 'hdr.dart';

export 'assistant_presentation.dart'
    show ObservedPlaybackArtwork, PlaybackLyricsObserver;

part 'desktop_dock.dart';
part 'player/artwork.dart';
part 'player/controls.dart';
part 'player/desktop.dart';
part 'player/elastic_controls.dart';
part 'player/lyric_data.dart';
part 'player/lyric_clock.dart';
part 'player/lyric_cascade.dart';
part 'player/lyric_typography.dart';
part 'player/lyric_motion.dart';
part 'player/lyric_view.dart';
part 'player/lyric_sweep.dart';
part 'player/mini_surface.dart';
part 'player/phone.dart';
part 'player/queue.dart';
part 'player/queue_flight.dart';
part 'player/screen.dart';
part 'player/shelf.dart';
part 'player/shelf_geometry.dart';

bool get _macPlayer => !kIsWeb && usesDesktopLayout;
