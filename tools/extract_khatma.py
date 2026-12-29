"""Extract chosen surahs from the archive.org "ختمة 1446" zip as NNN.m4a files.

The zip stores Arabic filenames escaped as #Uxxxx, and only a few files carry a
leading surah number, so the mapping is done by normalising the Arabic surah name
from the app's own SURAHS table and matching it against the start of the filename.
"""
import json
import os
import re
import sys
import zipfile

ZIP = sys.argv[1]
OUT = sys.argv[2]
ALL = len(sys.argv) > 3 and sys.argv[3] == 'all'
NEED = list(range(1, 115)) if ALL else [2, 3] + list(range(78, 115))

html = open(os.path.join(os.path.dirname(__file__), '..', 'app', 'src', 'main', 'assets', 'index.html'),
            encoding='utf-8').read()
SURAHS = json.loads(re.search(r'const SURAHS = (\[.*?\]);', html, re.S).group(1))
by_n = {s['n']: s for s in SURAHS}

DIAC = re.compile('[\u0610-\u061A\u064B-\u065F\u0670\u06D6-\u06ED\u0640]')


def norm(s):
    s = DIAC.sub('', s)
    for a, b in [('ٱ', 'ا'), ('أ', 'ا'), ('إ', 'ا'), ('آ', 'ا'), ('ى', 'ي'),
                 ('ة', 'ه'), ('ؤ', 'و'), ('ئ', 'ي')]:
        s = s.replace(a, b)
    return re.sub(r'[^\u0600-\u06FF]', '', s)


by_norm = {norm(s['name']): s['n'] for s in SURAHS}
AR = '٠١٢٣٤٥٦٧٨٩'


def dec(n):
    return re.sub(r'#U([0-9a-fA-F]{4})', lambda m: chr(int(m.group(1), 16)), n)


z = zipfile.ZipFile(ZIP)
mapping = {}
for info in z.infolist():
    name = dec(info.filename)
    if not name.lower().endswith('.m4a'):
        continue
    base = name.split('/')[-1]
    m = re.match(r'^([\u0660-\u0669]+)', base)
    if m:
        mapping[int(''.join(str(AR.index(c)) for c in m.group(1)))] = info
        continue
    key = re.sub(r'^سوره', '', norm(base))
    hits = sorted([(len(k), v) for k, v in by_norm.items() if key.startswith(k)], reverse=True)
    if not hits:
        print('UNMATCHED', base)
        continue
    if len(hits) > 1 and hits[0][0] == hits[1][0]:
        print('AMBIGUOUS', base, hits[0][1], hits[1][1])
        continue
    mapping[hits[0][1]] = info

os.makedirs(OUT, exist_ok=True)
missing = []
for n in NEED:
    info = mapping.get(n)
    if info is None:
        missing.append(n)
        continue
    with z.open(info) as src, open(os.path.join(OUT, '%03d.m4a' % n), 'wb') as dst:
        dst.write(src.read())
    print('%03d %s -> %.1f MiB' % (n, by_n[n]['en'], info.file_size / 1048576))

if missing:
    print('MISSING', missing)
    sys.exit(1)
print('extracted', len(NEED), 'surahs')
