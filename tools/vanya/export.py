import json, sys
from pathlib import Path
import tiny_vanya.text as T
src = Path(sys.argv[1]); out = Path(sys.argv[2])
m = json.loads((src / "m1.json").read_text("utf-8")); f = json.loads((src / "f1.json").read_text("utf-8"))
assert m["pronunciations"] == f["pronunciations"] and m["symbols"] == f["symbols"], "voices differ"
print({k: (m[k], f[k]) for k in m if k not in ("pronunciations", "symbols") and m[k] != f[k]})
lex = {
    "version": "tiny-vanya 0.4.12",
    "sample_rate": m["sample_rate"], "hop": m["hop"], "max_tokens": m["max_tokens"], "max_frames": m["max_frames"],
    "symbols": m["symbols"], "phones": list(T.PHONES), "vowels": list(T.VOWELS),
    "punctuation": list(T.PUNCTUATION),
    "fallback": {k: list(v) for k, v in T.FALLBACK.items()},
    "speakable": {k: list(v) for k, v in T._SPEAKABLE.items()},
    "restress": T._RESTRESS,
    "quotes": {chr(k): v for k, v in T._QUOTES.items()},
    "compound_prefixes": list(T._COMPOUND_PREFIXES),
    "defaults": m["pronunciations"]["defaults"], "variants": m["pronunciations"]["variants"],
    "forms": T._stress_forms(), "stress_variants": T._stress_variants(),
}
assert lex["symbols"][:len(T.SYMBOLS)] == list(T.SYMBOLS)
out.write_text(json.dumps(lex, ensure_ascii=False, separators=(",", ":")), "utf-8")
print(out.stat().st_size, len(lex["forms"]), lex["quotes"])
