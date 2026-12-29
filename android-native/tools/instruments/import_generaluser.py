"""Build the phone's curated catalog from the original, unmodified SoundFont.

Usage: python3 import_generaluser.py /path/to/generaluser-gs-git-checkout
Only the bank, its original license, and provenance/catalog are shipped.
"""
import hashlib
import json
from pathlib import Path
import struct
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2] / 'app/src/main/assets/studio-instruments'
REPO = Path(sys.argv[1]).resolve()
VERSION = '2.0.3'
BANK = 'generaluser-gs-' + VERSION + '.sf2'

def original(path):
    return subprocess.check_output(['git', '-C', str(REPO), 'show', 'HEAD:' + path])

ROOT.mkdir(parents=True, exist_ok=True)
bank = original('GeneralUser-GS.sf2')
if bank[:4] != b'RIFF' or bank[8:12] != b'sfbk' or struct.unpack_from('<I', bank, 4)[0] + 8 != len(bank):
    raise ValueError('Invalid SoundFont RIFF container')
# The preset table comes from the actual bank, never from assumed General MIDI names.
position = bank.index(b'phdr')
size = struct.unpack_from('<I', bank, position + 4)[0]
presets = {}
for offset in range(position + 8, position + 8 + size - 38, 38):
    name, program, coarse_bank = struct.unpack_from('<20sHH', bank, offset)
    presets[coarse_bank, program] = name.rstrip(b'\0').decode('ascii')

choices = [
    ('acoustic_piano', '三角钢琴', 0, '键盘'),
    ('bright_piano', '明亮钢琴', 1, '键盘'),
    ('harpsichord', '羽管键琴', 6, '键盘'),
    ('nylon_guitar', '尼龙弦木吉他', 24, '吉他'),
    ('steel_guitar', '钢弦木吉他', 25, '吉他'),
    ('jazz_guitar', '爵士吉他', 26, '吉他'),
    ('acoustic_bass', '原声低音提琴', 32, '贝斯'),
    ('finger_bass', '指弹电贝斯', 33, '贝斯'),
    ('violin', '小提琴', 40, '弦乐'),
    ('viola', '中提琴', 41, '弦乐'),
    ('cello', '大提琴', 42, '弦乐'),
    ('double_bass', '低音提琴', 43, '弦乐'),
    ('harp', '管弦竖琴', 46, '弦乐'),
    ('strings', '弦乐合奏', 48, '弦乐'),
    ('slow_strings', '缓起弦乐', 49, '弦乐'),
    ('trumpet', '小号', 56, '铜管'),
    ('trombone', '长号', 57, '铜管'),
    ('tuba', '大号', 58, '铜管'),
    ('french_horn', '圆号', 60, '铜管'),
    ('alto_sax', '中音萨克斯', 65, '木管'),
    ('oboe', '双簧管', 68, '木管'),
    ('bassoon', '巴松管', 70, '木管'),
    ('clarinet', '单簧管', 71, '木管'),
    ('piccolo', '短笛', 72, '木管'),
    ('flute', '长笛', 73, '木管'),
    ('accordion', '手风琴', 21, '键盘'),
    ('vibraphone', '颤音琴', 11, '打击乐'),
    ('marimba', '马林巴', 12, '打击乐'),
    ('choir_aah', '合唱·啊', 52, '人声'),
    ('voice_ooh', '人声·呜', 53, '人声'),
]
instruments = []
for identifier, name, program, category in choices:
    instruments.append({'id': identifier, 'name': name, 'source_name': presets[0, program],
        'category': category, 'kind': 'sampled_vocal' if category == '人声' else 'sampled_instrument',
        'bank': 0, 'program': program, 'percussion': False})
for identifier, name, program in [('acoustic_drums', '原声鼓组', 0),
                                  ('jazz_drums', '爵士鼓组', 32),
                                  ('brush_drums', '刷奏鼓组', 40),
                                  ('orchestral_percussion', '管弦打击乐', 48)]:
    instruments.append({'id': identifier, 'name': name, 'source_name': presets[128, program],
        'category': '打击乐', 'kind': 'sampled_instrument', 'bank': 0, 'program': program,
        'percussion': True, 'midi_note_map': 'General MIDI percussion; notes are routed to channel 10'})

revision = subprocess.check_output(['git', '-C', str(REPO), 'rev-parse', 'HEAD'], text=True).strip()
catalog = {'schema_version': 1, 'id': 'generaluser-gs-' + VERSION,
    'name': 'GeneralUser GS · 原声与人声音源', 'version': VERSION,
    'author': 'S. Christian Collins', 'source': 'https://github.com/mrbumpy409/GeneralUser-GS',
    'source_revision': revision, 'license': 'GeneralUser GS License v2.0',
    'license_asset': 'GENERALUSER-LICENSE.txt', 'bank_asset': BANK, 'bank_bytes': len(bank),
    'bank_sha256': hashlib.sha256(bank).hexdigest(), 'bank_modified': False,
    'engine': 'RustySynth 1.3.8 (MIT)', 'engine_license_asset': 'RUSTYSYNTH-LICENSE.txt',
    'lyrics_singing': False, 'instruments': instruments,
    'limitations': ['Vocal presets are pitched vowels/choir, not arbitrary-lyrics singing.',
        'Core SoundFont generators are supported; custom source-bank modulators are not fully reproduced.',
        'Instrument rendering supports project rates of 16000 through 192000 Hz.']}
(ROOT / BANK).write_bytes(bank)
(ROOT / 'GENERALUSER-LICENSE.txt').write_bytes(original('documentation/LICENSE.txt'))
(ROOT / 'catalog.json').write_text(json.dumps(catalog, ensure_ascii=False, indent=2) + '\n')
print(json.dumps({k: catalog[k] for k in ('id','source_revision','bank_bytes','bank_sha256')}, ensure_ascii=False))
print('Curated instruments:', len(instruments))
