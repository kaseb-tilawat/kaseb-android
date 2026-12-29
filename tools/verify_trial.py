"""Check that each extracted trial m4a has the duration the app's table expects."""
import glob
import json
import os
import re
import subprocess
import sys

html = open('app/src/main/assets/index.html', encoding='utf-8').read()
sur = {s['n']: s for s in json.loads(re.search(r'const SURAHS = (\[.*?\]);', html, re.S).group(1))}

bad = 0
for f in sorted(glob.glob('app/src/main/assets/audio/*.m4a')):
    n = int(os.path.basename(f)[:3])
    d = float(subprocess.run(['ffprobe', '-v', 'error', '-show_entries', 'format=duration',
                              '-of', 'csv=p=0', f], capture_output=True, text=True).stdout.strip())
    want = sur[n]['dur']
    ok = abs(d - want) / want <= 0.02
    info = subprocess.run(['ffprobe', '-v', 'error', '-select_streams', 'a:0',
                           '-show_entries', 'stream=codec_name,bit_rate', '-of', 'csv=p=0', f],
                          capture_output=True, text=True).stdout.strip()
    print(n, round(d, 1), 'expected', want, info, '' if ok else 'MISMATCH')
    if not ok:
        bad += 1

sys.exit(1 if bad else 0)
