import 'core.dart' show Json;

const _tasteAliases = {
  '爵士': 'jazz',
  '爵士乐': 'jazz',
  '摇滚': 'rock',
  '摇滚乐': 'rock',
  '民谣': 'folk',
  '流行': 'pop',
  '流行乐': 'pop',
  '说唱': 'hiphop',
  '嘻哈': 'hiphop',
  'rap': 'hiphop',
  '电子': 'electronic',
  '电子乐': 'electronic',
  '电音': 'electronic',
  '节奏布鲁斯': 'rnb',
  'rb': 'rnb',
  '古典': 'classical',
  '古典乐': 'classical',
  '古典音乐': 'classical',
  '蓝调': 'blues',
  '中文': 'zh',
  '华语': 'zh',
  '国语': 'zh',
  '普通话': 'zh',
  'mandarin': 'zh',
  'zhcn': 'zh',
  'cmn': 'zh',
  'chinese': 'zh',
  '英文': 'en',
  '英语': 'en',
  'english': 'en',
  '粤语': 'cantonese',
  '广东话': 'cantonese',
  'yue': 'cantonese',
  '日文': 'japanese',
  '日语': 'japanese',
  'ja': 'japanese',
  '韩文': 'korean',
  '韩语': 'korean',
  'ko': 'korean',
  '女声': 'female',
  '女歌手': 'female',
  '男声': 'male',
  '男歌手': 'male',
};

const _artistAliases = {
  '五月天': '五月天',
  'mayday': '五月天',
  '五月天mayday': '五月天',
  'mayday五月天': '五月天',
  '陈奕迅': '陈奕迅',
  'easonchan': '陈奕迅',
  'eason': '陈奕迅',
  '周杰伦': '周杰伦',
  'jaychou': '周杰伦',
  'jay': '周杰伦',
  '莫文蔚': '莫文蔚',
  'karenmok': '莫文蔚',
  '汪苏泷': '汪苏泷',
  'silencewang': '汪苏泷',
  'theweeknd': 'theweeknd',
  'weeknd': 'theweeknd',
  'theweekend': 'theweeknd',
  '威肯': 'theweeknd',
  '盆栽': 'theweeknd',
  'sza': 'sza',
};

final _space = RegExp(r'\s+');
final _tasteSeparators = RegExp(r'[\s&_-]+');
final _artistPunctuation = RegExp(r'''[\s'‘’ʼ"`·・\-—_,、。.!?()\[\]【】《》<>&/]+''');
final _artistCreditSeparator = RegExp(
  r'(?:\(\s*)?\b(?:feat(?:uring)?|ft)(?:\.\s*|\s+)|[、;]|'
  r'\s+/\s+|(?<=[\u3400-\u9fff])\s*[/,&]\s*|[/,&]\s*(?=[\u3400-\u9fff])',
  caseSensitive: false,
);
final _latinCreditSeparator = RegExp(r'\s*&\s*|,\s+');

String _foldWidth(String text) => String.fromCharCodes(
  text.runes.map((rune) {
    if (rune >= 0xFF01 && rune <= 0xFF5E) return rune - 0xFEE0;
    return rune == 0x3000 ? 0x20 : rune;
  }),
);

String _artistIdentity(String raw) {
  final key = raw.toLowerCase().replaceAll(_artistPunctuation, '');
  final alias = _artistAliases[key];
  if (alias != null) return alias;

  // Only reverse comma-form names when that order identifies a known alias.
  final names = raw.split(',');
  if (names.length == 2) {
    final reversed = '${names.last} ${names.first}'.toLowerCase().replaceAll(
      _artistPunctuation,
      '',
    );
    return _artistAliases[reversed] ?? key;
  }
  return key;
}

String musicTasteValue(String dimension, String raw) {
  final kind = dimension.trim().toLowerCase();
  final normalized = _foldWidth(raw).trim().toLowerCase();
  if (kind == 'artist') return _artistIdentity(normalized);
  if (kind == 'listening_style') return normalized.replaceAll(_space, ' ');

  final value = normalized.replaceAll(_tasteSeparators, '');
  return _tasteAliases[value] ?? value;
}

String musicTasteKey(String dimension, String raw) =>
    '${dimension.trim().toLowerCase()}:${musicTasteValue(dimension, raw)}';

Set<String> musicArtistKeys(String credit) {
  final normalized = _foldWidth(credit);
  final keys = {_artistIdentity(normalized)};
  for (final group in normalized.split(_artistCreditSeparator)) {
    _addCreditGroup(keys, group);
  }
  return keys..remove('');
}

void _addCreditGroup(Set<String> keys, String group) {
  keys.add(_artistIdentity(group));

  // A Latin comma or ampersand can be part of a single credited name.
  final parts = group
      .split(_latinCreditSeparator)
      .map((part) => part.trim())
      .toList();
  if (parts.length < 2 || parts.any((part) => part.isEmpty)) return;
  final allNamed = parts.every(
    (part) =>
        _artistAliases.containsKey(_artistIdentity(part)) ||
        (_space.hasMatch(part) && !part.toLowerCase().startsWith('the ')),
  );
  if (allNamed) {
    keys.addAll(parts.map(_artistIdentity));
  }
}

const _positivePreferences = {'喜欢', '偏爱', '爱听', '偏好', '常听'};
const _preferenceWords =
    r'不喜欢|不爱听|不再听|不想(?:再)?听|不听|讨厌|'
    r'(?:不要|别)(?:再)?(?:给我)?(?:推荐|播放|放|听)|避开|'
    r'喜欢|偏爱|爱听|偏好|常听';
const _statementStart =
    r'(?:(?:但(?:是)?|不过)\s*)?(?:我|本人)?\s*'
    r'(?:也|很|最|特别|一直|都|平时|通常|一般|非常|从来|比较|更|明确)*\s*';
final _preferenceCue = RegExp(_preferenceWords);
final _statement = RegExp(
  '^$_statementStart($_preferenceWords)'
  r'\s*(?:的(?:歌手|艺人|乐队|音乐人|组合)(?:是|有)?)?\s*[:：]?\s*(.+)$',
);
final _settingsSentences = RegExp(r'[^。！？；;\r\n]+[！？]?');
final _settingsClauses = RegExp(
  '[，,]\\s*(?=$_statementStart(?:$_preferenceWords))|'
  '(?=(?:但(?:是)?|不过)$_statementStart(?:$_preferenceWords))',
);
final _settingsListSeparator = RegExp(
  r'、|以及|，|(?<=[\u3400-\u9fff]{2})[和与](?=[\u3400-\u9fff]{2})|'
  r'(?<=[\u3400-\u9fff]{2})\s*[和与]\s*(?=[A-Za-z])|'
  r'(?<=[A-Za-z])\s*[和与]\s*(?=[\u3400-\u9fff]{2})|'
  r'\s+[/／]\s+|(?<=[\u3400-\u9fff])\s*[/／,]\s*|[/／,]\s*(?=[\u3400-\u9fff])',
);
final _conditional = RegExp(
  r'除非|除了|除外|例外|除去|但不包括|如果|只有|仅限|只在|只想|'
  r'偶尔|有时|不是不|并非|不太|不怎么|不一定|不只|不仅|不但|'
  r'今天|最近|通勤|睡前|开车|工作|运动|学习|健身|跑步|(?:的|那)时候|'
  r'时(?=[，,不更喜爱听])|(?:的话|才听|才喜欢|才推荐)',
);
final _musicSuffix = RegExp(
  r'(?:\s*(?:(?:演唱|唱)?的(?:歌曲?|音乐|作品|曲子)|这个(?:歌手|乐队|组合)))$',
);
final _edgeQuotes = RegExp(r'''^[\s“”"「」『』]+|[\s“”"「」『』]+$''');
final _descriptive = RegExp(
  r'[的《》]|编曲|旋律|节奏|风格|高频|低音|现场版|翻唱|慢歌|快歌|纯音乐|'
  r'类似|为主|推荐|喜欢|讨厌|想听|还行|一般般|但是|不过|之类|等等|'
  r'这首|那首|几首|一首|这类|那种|这种|一点|一些|尤其|特别是|比如|例如|'
  r'也可以|也行|就行|都可以|都行|吗$|吧$',
);
final _catalogCue = RegExp(
  r'经典|老歌|金曲|怀旧|流行|摇滚|民谣|爵士|电子|嘻哈|安静|夜晚|深夜|舒缓|放松|'
  r'热门|好听|高能|动感|忧郁|伤感|失恋|专注|治愈|氛围|华语|中文|国语|粤语|英文|日语|韩语',
);
final _musicNoun = RegExp(r'歌|音乐|曲');
final _terminalPunctuation = RegExp(r'[！!]$|\.$');
final _terminalArtistPunctuation = RegExp(r'！$|(?<=[\u3400-\u9fff])[!.]$');

const _catalogDescriptions = {
  '歌',
  '歌曲',
  '音乐',
  '曲',
  '经典',
  '老歌',
  '金曲',
  '怀旧',
  '安静',
  '夜晚',
  '深夜',
  '舒缓',
  '放松',
  '热门',
  '好听',
  '嗨',
  '高能',
  '燃',
  '动感',
  '忧郁',
  'emo',
  '伤感',
  '治愈',
  '华语经典',
  '中文经典',
  'lofi',
  'edm',
  'house',
  '欧美',
};
const _languages = {'zh', 'en', 'cantonese', 'japanese', 'korean'};
const _genres = {
  'jazz',
  'rock',
  'folk',
  'pop',
  'hiphop',
  'electronic',
  'rnb',
  'soul',
  'blues',
  'classical',
  'metal',
  'citypop',
};
const _vocals = {'male', 'female', 'duet', 'instrumental'};
const _categories = {'宗教音乐', '佛教音乐'};

String _settingsObjectDimension(String name, String language) {
  if (_languages.contains(musicTasteValue('language', language))) {
    return 'language';
  }
  if (_genres.contains(musicTasteValue('genre', name))) return 'genre';
  if (_vocals.contains(musicTasteValue('vocal', name))) return 'vocal';
  if (_categories.contains(name)) return 'category';

  final artist = musicTasteValue('artist', name);
  if (_artistAliases.containsKey(artist)) return 'artist';
  if (name.length > 80 ||
      _descriptive.hasMatch(name) ||
      _catalogDescriptions.contains(artist) ||
      (_catalogCue.hasMatch(name) && _musicNoun.hasMatch(name))) {
    return 'listening_style';
  }
  return 'artist';
}

List<Json> musicSettingsFacts(String text, int updatedAt) {
  final facts = <String, Json>{};
  void add(String dimension, String value, bool liked, String evidence) {
    final identity = musicTasteValue(dimension, value);
    if (identity.isEmpty) return;
    final key = '$dimension:$identity';
    facts[key] = {
      'key': key,
      'dimension': dimension,
      'value': value,
      'liked': liked,
      'fromSettings': true,
      'source': 'settings',
      'updatedAt': updatedAt,
      'evidence': evidence,
    };
  }

  for (final match in _settingsSentences.allMatches(text)) {
    final sentence = match.group(0)!.trim();
    if (sentence.endsWith('?') || sentence.endsWith('？')) continue;
    if (_conditional.hasMatch(sentence) && _preferenceCue.hasMatch(sentence)) {
      add('listening_style', sentence, true, sentence);
      continue;
    }

    for (final part in sentence.split(_settingsClauses)) {
      final evidence = part.trim();
      final statement = _statement.firstMatch(evidence);
      if (statement == null) continue;
      final predicate = statement.group(1)!;
      final liked = _positivePreferences.contains(predicate);
      var objects = statement.group(2)!.trim();
      if (!predicate.endsWith('听') &&
          objects.startsWith('听') &&
          objects.length > 2) {
        objects = objects.substring(1).trimLeft();
      }

      final targets = <(String, String)>[];
      for (final raw in objects.split(_settingsListSeparator)) {
        final name = raw.replaceAll(_edgeQuotes, '');
        final unpunctuated = name.replaceFirst(_terminalPunctuation, '');
        final label = unpunctuated
            .replaceFirst(_musicSuffix, '')
            .replaceAll(_edgeQuotes, '');
        if (label.isEmpty) continue;
        final language = label.endsWith('歌')
            ? label.substring(0, label.length - 1)
            : label;
        final dimension = _settingsObjectDimension(label, language);
        final value = switch (dimension) {
          'artist' when label == unpunctuated => name.replaceFirst(
            _terminalArtistPunctuation,
            '',
          ),
          'language' => language,
          _ => label,
        };
        targets.add((dimension, value));
      }

      // A qualifier after a list can apply to every artist in that list.
      if (targets.any((target) => target.$1 == 'listening_style')) {
        add('listening_style', evidence, true, evidence);
        continue;
      }
      for (final (dimension, value) in targets) {
        add(dimension, value, liked, evidence);
      }
    }
  }
  return facts.values.toList();
}
