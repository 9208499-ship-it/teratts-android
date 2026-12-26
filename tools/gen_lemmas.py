"""Makes app/src/main/assets/dict/lemmas.bin: «form → words to look up» for the offline dictionaries (DictStore).

Russian: OpenCorpora (pymorphy3) over the forms met in wordfreq's list. A line: how many letters the form shares with the
line before (one character, '0' + n), the rest of the form, then for each lemma a tab, how many letters to cut from
the form's end ('0' + n) and what to add. е and ё are the same letter here, as in the lookup.
Needs: pip install pymorphy3 wordfreq
"""
import gzip, os, re, sys
from collections import defaultdict
import pymorphy3
from wordfreq import get_frequency_dict

OUT = os.path.join(os.path.dirname(__file__), '../app/src/main/assets/dict/lemmas.bin')
m = pymorphy3.MorphAnalyzer()
table = defaultdict(list)
words = sorted(get_frequency_dict('ru', 'large').items(), key=lambda x: -x[1])
SKIP = {'Name', 'Surn', 'Patr', 'Abbr', 'Init'}
for w, _ in words[:int(sys.argv[1]) if len(sys.argv) > 1 else 10**9]:
    if not re.fullmatch('[а-яё]{2,}', w) or not m.word_is_known(w):
        continue
    parses = [p for p in m.parse(w) if p.is_known and not SKIP & set(map(str, p.tag.grammemes))]
    k = w.replace('ё', 'е')
    for p in sorted(parses, key=lambda p: -p.score):
        found = [p.normal_form]
        # причастие, деепричастие: сам глагол; причастие ещё и как прилагательное («битый»)
        if 'PRTF' in p.tag or 'PRTS' in p.tag:
            nom = p.inflect({'sing', 'nomn', 'masc', 'PRTF'})
            if nom: found.insert(0, nom.word)
        for l in found:
            l = l.replace('ё', 'е')
            if l != k and l not in table[k] and len(table[k]) < 4:
                table[k].append(l)
lines, prev = [], ''
for k in sorted(k for k, v in table.items() if v):
    n = 0
    while n < min(len(k), len(prev), 40) and k[n] == prev[n]: n += 1
    parts = [chr(48 + n) + k[n:]]
    for l in table[k]:
        c = 0
        while c < min(len(k), len(l)) and k[c] == l[c]: c += 1
        parts.append(chr(48 + len(k) - c) + l[c:])
    lines.append('\t'.join(parts)); prev = k
os.makedirs(os.path.dirname(OUT), exist_ok=True)
with open(OUT, 'wb') as f:
    f.write(gzip.compress('\n'.join(lines).encode(), 9, mtime=0))
print(len(lines), os.path.getsize(OUT))
