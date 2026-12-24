#!/usr/bin/env python3
"""rust/src/vse_verbs.txt: plural forms of verbs that take no object («пришли», «думают», «молчат»).

After such a verb «все» at the end of a clause is «все» (who?), never «всё» (what?): homo.rs, vse_before.
Input: a list of verbs in the infinitive, one or more per line (stdin). Forms: pymorphy3 (OpenCorpora).
  python3 tools/vse_verbs.py < verbs.txt > rust/src/vse_verbs.txt
"""
import sys
import pymorphy3

# take «всё» after them in spite of the dictionary: «могут всё», «успели всё», «есть всё»
NOT = set("мочь смочь уметь суметь успеть успевать сметь посметь норовить велеть советовать есть поесть "
          "стоить обстоять жаждать прозвучать означать поделать "
          "стать перестать переставать привыкнуть привыкать лгать солгать".split())
m = pymorphy3.MorphAnalyzer()
out = set()
for w in sys.stdin.read().split():
    if w in NOT:
        continue
    for p in m.parse(w):
        if p.tag.POS != "INFN" or "intr" not in p.tag:
            continue
        for f in p.lexeme:
            t = f.tag
            if t.POS == "VERB" and "plur" in t and ("3per" in t or "past" in t):
                x = f.word
                # («пришли» is also «send it!»: the imperative does not count)
                if all("intr" in q.tag for q in m.parse(x) if q.tag.POS == "VERB" and "impr" not in q.tag):
                    out.add(x.replace("ё", "е"))
print("\n".join(sorted(out - {"есть", "суть", "спали", "стали", "станут"})))
