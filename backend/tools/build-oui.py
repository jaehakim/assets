#!/usr/bin/env python3
"""Wireshark `manuf`(IEEE MA-L/MA-M/MA-S 통합본)를 서버 내장 리소스(oui.tsv.gz)로 변환한다.

사용법 (인터넷이 되는 PC에서):
  curl -sSL -o manuf https://www.wireshark.org/download/automated/data/manuf
  python tools/build-oui.py manuf src/main/resources/oui/oui.tsv.gz

출력 형식: "PREFIX<TAB>제조사" (PREFIX = 대문자 16진수 6자리(24bit)·7자리(28bit)·9자리(36bit)), 첫 줄은 '# source ...' 주석.
"""
import gzip, re, sys, datetime

src, dst = sys.argv[1], sys.argv[2]
rows, seen = {}, set()
for line in open(src, encoding='utf-8', errors='replace'):
    if not line.strip() or line.startswith('#'):
        continue
    cols = line.rstrip('\n').split('\t')
    if len(cols) < 2:
        continue
    pre, short = cols[0].strip(), cols[1].strip()
    long_ = cols[2].strip() if len(cols) > 2 else ''
    m = re.fullmatch(r'([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){2,5})(?:/(\d+))?', pre)
    if not m:
        continue
    bits = int(m.group(2)) if m.group(2) else 24
    if bits not in (24, 28, 36):
        continue
    hexs = m.group(1).replace(':', '').upper()
    hexs = hexs[:bits // 4]
    if len(hexs) != bits // 4:
        continue
    name = long_ if long_ and 'Officially' not in long_ else short
    name = re.sub(r'\s+', ' ', name).strip()
    if not name or name.lower() in ('private', 'ieee registration authority'):
        continue
    if name == '':
        continue
    rows[hexs] = name[:80]
today = datetime.date.today().isoformat()
with gzip.GzipFile(dst, 'wb', mtime=0) as f:
    f.write(f'# source: Wireshark manuf (IEEE MA-L/MA-M/MA-S), built {today}, entries {len(rows)}\n'.encode())
    for k in sorted(rows):
        f.write(f'{k}\t{rows[k]}\n'.encode('utf-8'))
print(len(rows), 'entries ->', dst)
