#!/usr/bin/env python3
"""Builds app/src/main/assets/dictionary.db for the Lexicon app.

Sources (all freely licensed, see ABOUT in the app):
  * Princeton WordNet 3.0   - definitions, examples, synonyms
  * CMU Pronouncing Dictionary - US pronunciations (converted ARPAbet -> IPA)
  * wordfreq                - commonness, used to rank suggestions

Usage:
    pip install nltk cmudict wordfreq
    python tools/build_db.py [output.db]

WordNet is read through NLTK. If it is not installed yet, put the
`wordnet` corpus folder in $NLTK_DATA/corpora/ (or run
`python -m nltk.downloader wordnet`).
"""
import os
import sqlite3
import sys

import cmudict
from nltk.corpus import wordnet as wn
from wordfreq import zipf_frequency

OUT = sys.argv[1] if len(sys.argv) > 1 else os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "..", "app", "src", "main", "assets", "dictionary.db")

MAX_SENSES_PER_POS = 15
MAX_EXAMPLES = 2
MAX_SYNONYMS = 6
POS_ORDER = ["n", "v", "a", "r"]
POS_NAME = {"n": "noun", "v": "verb", "a": "adjective", "r": "adverb"}

# ---------------------------------------------------------------- ARPAbet -> IPA
VOWEL_IPA = {
    "AA": "ɑ", "AE": "æ", "AO": "ɔ", "AW": "aʊ", "AY": "aɪ", "EH": "ɛ",
    "EY": "eɪ", "IH": "ɪ", "IY": "i", "OW": "oʊ", "OY": "ɔɪ", "UH": "ʊ", "UW": "u",
}
CONS_IPA = {
    "B": "b", "CH": "tʃ", "D": "d", "DH": "ð", "F": "f", "G": "ɡ", "HH": "h",
    "JH": "dʒ", "K": "k", "L": "l", "M": "m", "N": "n", "NG": "ŋ", "P": "p",
    "R": "ɹ", "S": "s", "SH": "ʃ", "T": "t", "TH": "θ", "V": "v", "W": "w",
    "Y": "j", "Z": "z", "ZH": "ʒ",
}
VALID_ONSET_PAIRS = set()
for a in "P B T D K G F".split():
    VALID_ONSET_PAIRS.add((a, "R"))
for a in "P B K G F S".split():
    VALID_ONSET_PAIRS.add((a, "L"))
for a in "S".split():
    for b in "P T K M N W L".split():
        VALID_ONSET_PAIRS.add((a, b))
for a in "T D K G TH".split():
    VALID_ONSET_PAIRS.add((a, "W"))
VALID_ONSET_PAIRS.update({("TH", "R"), ("SH", "R")})
for a in "P B T D K G F V M N L H S Z TH".split():
    VALID_ONSET_PAIRS.add((a, "Y"))


def is_vowel(base):
    return base in VOWEL_IPA or base in ("AH", "ER")


def vowel_ipa(base, stress):
    if base == "AH":
        return "ə" if stress == "0" else "ʌ"
    if base == "ER":
        return "ɚ" if stress == "0" else "ɝ"
    return VOWEL_IPA[base]


def arpa_to_ipa(phones):
    items = []
    for p in phones:
        stress = p[-1] if p[-1] in "012" else None
        items.append((p.rstrip("012"), stress))
    marks = {}  # index -> mark to insert before that phone
    for i, (base, stress) in enumerate(items):
        if not is_vowel(base) or stress not in ("1", "2"):
            continue
        j = i
        while j > 0 and not is_vowel(items[j - 1][0]):
            j -= 1
        cluster = [b for b, _ in items[j:i]]
        if j == 0:
            k = len(cluster)  # word-initial clusters are always onsets
        elif not cluster:
            k = 0
        else:
            k = 1
            if len(cluster) >= 2 and (cluster[-2], cluster[-1]) in VALID_ONSET_PAIRS:
                k = 2
                if len(cluster) >= 3 and cluster[-3] == "S" and cluster[-2] in ("P", "T", "K"):
                    k = 3
        marks[i - k] = "ˈ" if stress == "1" else "ˌ"
    out = []
    for i, (base, stress) in enumerate(items):
        if i in marks:
            out.append(marks[i])
        out.append(vowel_ipa(base, stress) if is_vowel(base) else CONS_IPA.get(base, ""))
    return "".join(out)


# ---------------------------------------------------------------- build
def main():
    wn.ensure_loaded()
    pron = cmudict.dict()
    lemma_map = wn._lemma_pos_offset_map  # lemma -> {pos: [synset offsets, most common first]}

    entries = {}  # key -> {"word", "senses": [(pos_idx, pos, def, ex, syn)], "seen": set(), "count": {pos: n}}
    synset_cache = {}

    def get_synset(pos, offset):
        k = (pos, offset)
        s = synset_cache.get(k)
        if s is None:
            s = wn.synset_from_pos_and_offset(pos, offset)
            synset_cache[k] = s
        return s

    for name, by_pos in lemma_map.items():
        key = name.replace("_", " ").lower()
        display = name.replace("_", " ")
        e = entries.get(key)
        if e is None:
            e = entries[key] = {"word": display, "senses": [], "seen": set(), "count": {}}
        elif display == key:
            e["word"] = display  # prefer the lower-case spelling for display
        for pos in POS_ORDER:
            for offset in by_pos.get(pos, []):
                if e["count"].get(pos, 0) >= MAX_SENSES_PER_POS:
                    break
                sk = (pos, offset)
                if sk in e["seen"]:
                    continue
                e["seen"].add(sk)
                syn = get_synset(pos, offset)
                others = []
                for ln in syn.lemma_names():
                    t = ln.replace("_", " ")
                    if t.lower() != key and t.lower() not in [o.lower() for o in others]:
                        others.append(t)
                    if len(others) >= MAX_SYNONYMS:
                        break
                examples = [x.strip() for x in syn.examples()[:MAX_EXAMPLES] if x.strip()]
                e["senses"].append((
                    POS_ORDER.index(pos), POS_NAME[pos], syn.definition().strip(),
                    "\n".join(examples), ", ".join(others)))
                e["count"][pos] = e["count"].get(pos, 0) + 1

    if os.path.exists(OUT):
        os.remove(OUT)
    os.makedirs(os.path.dirname(os.path.abspath(OUT)), exist_ok=True)
    db = sqlite3.connect(OUT)
    db.executescript("""
        PRAGMA journal_mode=OFF;
        PRAGMA synchronous=OFF;
        CREATE TABLE entries(
            id INTEGER PRIMARY KEY,
            word TEXT NOT NULL,
            key TEXT NOT NULL UNIQUE,
            ipa TEXT,
            freq INTEGER NOT NULL DEFAULT 0
        );
        CREATE TABLE senses(
            id INTEGER PRIMARY KEY,
            entry_id INTEGER NOT NULL,
            pos TEXT NOT NULL,
            def TEXT NOT NULL,
            ex TEXT,
            syn TEXT
        );
        CREATE TABLE forms(form TEXT PRIMARY KEY, lemma TEXT NOT NULL) WITHOUT ROWID;
    """)

    ids = {}
    n_ipa = 0
    for entry_id, key in enumerate(sorted(entries), start=1):
        e = entries[key]
        ipa = None
        if " " not in key and key in pron:
            ipa = arpa_to_ipa(pron[key][0])
            n_ipa += 1
        freq = int(round(zipf_frequency(key, "en") * 100))
        db.execute("INSERT INTO entries VALUES (?,?,?,?,?)", (entry_id, e["word"], key, ipa, freq))
        e["senses"].sort(key=lambda s: s[0])  # stable: keeps WordNet's common-first order
        db.executemany(
            "INSERT INTO senses(entry_id,pos,def,ex,syn) VALUES (?,?,?,?,?)",
            [(entry_id, s[1], s[2], s[3] or None, s[4] or None) for s in e["senses"]])
        ids[key] = entry_id

    forms = {}
    for pos, mapping in wn._exception_map.items():
        for form, lemmas in mapping.items():
            f = form.replace("_", " ").lower()
            if f in ids or f in forms:
                continue
            for lemma in lemmas:
                lk = lemma.replace("_", " ").lower()
                if lk in ids:
                    forms[f] = lk
                    break
    db.executemany("INSERT INTO forms VALUES (?,?)", forms.items())

    db.execute("CREATE INDEX idx_senses_entry ON senses(entry_id)")
    db.execute("PRAGMA user_version=1")
    db.commit()
    db.execute("VACUUM")
    db.close()
    print("entries:", len(entries), "with IPA:", n_ipa, "forms:", len(forms))
    print("size: %.1f MB" % (os.path.getsize(OUT) / 1e6))


if __name__ == "__main__":
    main()
