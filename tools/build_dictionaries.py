#!/usr/bin/env python3
"""
Builds the keyboard's word lists and next-word (bigram) tables from two open corpora.

Inputs (download once into one folder, pass it as the first argument):
  - FrequencyWords 2018 (OpenSubtitles word counts, CC BY-SA 4.0, github.com/hermitdave/FrequencyWords)
      content/2018/tr/tr_full.txt   content/2018/en/en_full.txt
  - Tatoeba sentence exports (CC BY 2.0 FR, tatoeba.org)
      https://downloads.tatoeba.org/exports/per_language/tur/tur_sentences.tsv.bz2
      https://downloads.tatoeba.org/exports/per_language/eng/eng_sentences.tsv.bz2

Outputs (app/src/main/assets):
  dict_tr.txt / dict_en.txt      one word per line, most frequent first. Proper nouns keep the
                                 capitalisation they have in running text ("İstanbul", "I").
  bigram_tr.txt / bigram_en.txt  "prev<TAB>next1 next2 ..." most likely next words first;
                                 prev "<s>" = sentence start. Every next word is in the dictionary.

Usage:
  python tools/build_dictionaries.py <download-folder> [--tr-size 150000] [--en-size 60000]
"""
import argparse
import bz2
import collections
import math
import os
import re
import sys

TR_LETTERS = "abcçdefgğhıijklmnoöprsştuüvyzâîûqwx"
EN_LETTERS = "abcdefghijklmnopqrstuvwxyz"

# Word pieces that OpenSubtitles tokenisation splits off English contractions ("don" + "'t").
EN_FRAGMENTS = {
    "don", "doesn", "didn", "isn", "wasn", "aren", "weren", "haven", "hasn", "hadn", "couldn",
    "wouldn", "shouldn", "mustn", "needn", "ain", "ll", "ve", "re", "em", "til",
}

# Suffixes that OpenSubtitles tokenisation splits off Turkish proper nouns ("Tom'un" -> "tom" + "un").
TR_FRAGMENTS = {
    "ın", "un", "ün", "nın", "nin", "nun", "nün", "yı", "yi", "yu", "yü", "nı", "ni", "nu",
    "nü", "dan", "den", "ndan", "nden", "lar", "ler", "yla", "yle", "la", "le", "te", "si", "sı",
    "dır", "dir", "dur", "dür", "tır", "tir", "nda", "nde", "daki", "deki", "ydi", "ydı",
}

# Names that Tatoeba sentences use over and over; they must not become next-word predictions.
TATOEBA_NAMES = {
    "tom", "mary", "john", "alice", "bob", "mennad", "baya", "sami", "layla", "ziri", "rima",
    "skura", "yanni", "taninna", "jack", "ken", "jim", "mike", "linda", "maria", "marika",
    "muiriel", "dan", "lucy", "emily", "jane", "tony", "betty", "kate", "fadil", "dania",
    "salima", "nuja", "mira", "melissa", "walid", "yidir", "tomás", "tom'un", "tom'a", "tom'u",
    "mary'nin", "mary'ye", "mary'yi", "tom'dan", "mary'den", "tom'la", "mary'yle",
}

SENT_END = set(".!?…")
TOKEN_RE = {
    "tr": re.compile(r"[A-Za-zÇĞİÖŞÜÂÎÛçğıöşüâîû]+(?:'[A-Za-zÇĞİÖŞÜÂÎÛçğıöşüâîû]+)?|[.!?…,;:]"),
    "en": re.compile(r"[A-Za-z]+(?:'[A-Za-z]+)?|[.!?…,;:]"),
}


def tr_lower(s):
    return s.replace("I", "ı").replace("İ", "i").lower()


def tr_upper_first(s):
    if not s:
        return s
    first = {"i": "İ", "ı": "I"}.get(s[0], s[0].upper())
    return first + s[1:]


def lower_of(lang, s):
    return tr_lower(s) if lang == "tr" else s.lower()


def upper_first(lang, s):
    return tr_upper_first(s) if lang == "tr" else s[:1].upper() + s[1:]


def valid_word(lang, w):
    letters = TR_LETTERS if lang == "tr" else EN_LETTERS
    core = w.replace("'", "")
    if not core or any(c not in letters for c in core):
        return False
    if w.startswith("'") or w.endswith("'") or w.count("'") > 1:
        return False
    if lang == "tr" and "'" in w:
        return False  # "Ankara'ya": proper-noun suffixes are typed, not predicted
    if len(core) == 1:
        return w in ("o", "a", "i") if lang == "en" else w == "o"
    if len(w) > 24:
        return False
    if re.search(r"(.)\1\1", w):
        return False  # "aaaa", "hmmm"
    if lang == "en" and w in EN_FRAGMENTS:
        return False
    if lang == "tr" and w in TR_FRAGMENTS:
        return False
    return True


def read_frequency_words(path, lang):
    counts = {}
    with open(path, encoding="utf-8") as f:
        for line in f:
            parts = line.rstrip("\n").split(" ")
            if len(parts) != 2:
                continue
            word = lower_of(lang, parts[0].replace("’", "'"))
            try:
                c = int(parts[1])
            except ValueError:
                continue
            if valid_word(lang, word):
                counts[word] = counts.get(word, 0) + c
    return counts


def read_sentences(path):
    with bz2.open(path, "rt", encoding="utf-8", errors="replace") as f:
        for line in f:
            parts = line.rstrip("\n").split("\t")
            if len(parts) >= 3:
                yield parts[2].replace("’", "'").replace("`", "'")


def tatoeba_stats(path, lang):
    """Word counts, capitalisation evidence and bigram counts from running text."""
    token_re = TOKEN_RE[lang]
    counts = collections.Counter()
    cap = collections.Counter()      # capitalised, not sentence-initial
    low = collections.Counter()      # lowercase, not sentence-initial
    bigrams = collections.defaultdict(collections.Counter)
    sentences = 0
    for sentence in read_sentences(path):
        sentences += 1
        prev = "<s>"
        initial = True
        for tok in token_re.findall(sentence):
            if tok in SENT_END:
                prev = "<s>"
                initial = True
                continue
            if not tok[0].isalpha():  # , ; :  -> no bigram across the break
                prev = None
                initial = False
                continue
            lw = lower_of(lang, tok)
            counts[lw] += 1
            if not initial:
                if tok[0].isupper():
                    cap[lw] += 1
                else:
                    low[lw] += 1
            if prev is not None:
                bigrams[prev][lw] += 1
            prev = lw
            initial = False
    return counts, cap, low, bigrams, sentences


def display_form(lang, w, cap, low):
    c, l = cap.get(w, 0), low.get(w, 0)
    if w == "i" and lang == "en":
        return "I"
    if lang == "en" and (w.startswith("i'") and w[2:] in ("m", "ll", "ve", "d")):
        return "I" + w[1:]
    if c + l >= 3 and c >= 0.85 * (c + l):
        return upper_first(lang, w)
    return w


TR_FOLD = str.maketrans("çğıöşüâîû", "cgiosuaiu")


def drop_ascii_spellings(scores, os_counts, tat_counts):
    """
    Subtitles often lack Turkish letters ("istedigimi" next to "istediğimi"). An ASCII spelling is
    dropped when a spelling with Turkish letters is more frequent and real sentences (Tatoeba)
    barely use the ASCII one; genuine pairs such as "bas" / "baş" survive on their Tatoeba counts.
    """
    groups = collections.defaultdict(list)
    for w in scores:
        groups[w.translate(TR_FOLD)].append(w)
    for folded, words in groups.items():
        if len(words) < 2:
            continue
        accented = [w for w in words if w != folded]
        if not accented or folded not in scores:
            continue
        best = max(accented, key=lambda w: os_counts.get(w, 0) + 20 * tat_counts.get(w, 0))
        t_ascii, t_best = tat_counts.get(folded, 0), tat_counts.get(best, 0)
        if os_counts.get(best, 0) > os_counts.get(folded, 0) and t_ascii < max(2, 0.05 * t_best):
            del scores[folded]


def drop_typo_variants(scores, tat_counts, protect_top=3000, ratio=40.0):
    """
    Subtitle typos ("mehaba", "merhabe"): a word never seen in Tatoeba is dropped when a word one
    edit away (shared single-deletion variant) is at least [ratio] times more frequent.
    """
    ranked = sorted(scores.items(), key=lambda kv: -kv[1])
    best_for_key = {}
    for w, sc in ranked:
        for k in {w} | {w[:i] + w[i + 1:] for i in range(len(w))}:
            if k not in best_for_key:
                best_for_key[k] = (w, sc)
    dropped = 0
    for rank, (w, sc) in enumerate(ranked):
        if rank < protect_top or tat_counts.get(w, 0) > 0 or len(w) < 4:
            continue
        for k in {w} | {w[:i] + w[i + 1:] for i in range(len(w))}:
            other = best_for_key.get(k)
            if other and other[0] != w and other[1] >= ratio * sc:
                del scores[w]
                dropped += 1
                break
    return dropped


def build_language(lang, freq_path, tat_path, size, en_common=None):
    print(f"[{lang}] reading {os.path.basename(freq_path)}", file=sys.stderr)
    os_counts = read_frequency_words(freq_path, lang)
    print(f"[{lang}] reading {os.path.basename(tat_path)}", file=sys.stderr)
    tat_counts, cap, low, bigrams, sentences = tatoeba_stats(tat_path, lang)
    os_total = float(sum(os_counts.values()))
    tat_total = float(sum(tat_counts.values()))

    scores = {}
    for w, c in os_counts.items():
        t = tat_counts.get(w, 0)
        if t == 0 and c < 60:
            continue  # rare and never seen in real sentences: mostly subtitle noise
        if lang == "tr" and en_common and w in en_common and t < 3:
            continue  # untranslated English in Turkish subtitles
        scores[w] = 0.7 * c / os_total + 0.3 * t / tat_total
    for w, t in tat_counts.items():
        if w in scores or not valid_word(lang, w) or t < 3:
            continue
        if "'" in w:  # contractions exist only in Tatoeba ("don't", "I'm"), not "Tom's"
            base, suffix = w.split("'", 1)
            bc, bl = cap.get(base, 0), low.get(base, 0)
            is_name = base in TATOEBA_NAMES or (bc + bl >= 3 and bc >= 0.85 * (bc + bl))
            if suffix == "s" and base != "it" and is_name:
                continue  # possessive of a name
            scores[w] = t / tat_total
        elif os_counts.get(w, 0) == 0 and t >= 8:
            scores[w] = 0.3 * t / tat_total
    for name in TATOEBA_NAMES:
        if name in scores:
            scores[name] *= 0.05
    if lang == "tr":
        drop_ascii_spellings(scores, os_counts, tat_counts)
    print(f"[{lang}] dropped {drop_typo_variants(scores, tat_counts)} typo variants", file=sys.stderr)

    ranked =sorted(scores.items(), key=lambda kv: -kv[1])[:size]
    words = [display_form(lang, w, cap, low) for w, _ in ranked]
    in_dict = {w for w, _ in ranked}
    display = {w: d for (w, _), d in zip(ranked, words)}
    pronoun_i = {"i", "i'm", "i'll", "i've", "i'd"} if lang == "en" else set()
    proper = {w for w, d in display.items() if d != w and w not in pronoun_i}

    # Next-word tables: top continuations for frequent previous words.
    table = []
    for prev, nexts in bigrams.items():
        total = sum(nexts.values())
        if prev != "<s>" and (total < 4 or prev not in in_dict):
            continue
        keep = 40 if prev == "<s>" else 8
        best = []
        for w, c in nexts.most_common(keep * 4):
            if c < 2 or w not in in_dict or w in TATOEBA_NAMES or w in proper:
                continue
            best.append(display[w])
            if len(best) >= keep:
                break
        if best:
            table.append((total, prev, best))
    table.sort(key=lambda t: -t[0])
    print(f"[{lang}] {len(words)} words, {len(table)} bigram rows from {sentences} sentences", file=sys.stderr)
    return words, table


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("downloads")
    ap.add_argument("--tr-size", type=int, default=150000)
    ap.add_argument("--en-size", type=int, default=60000)
    ap.add_argument("--max-bigram-rows", type=int, default=30000)
    ap.add_argument("--out", default=os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "assets"))
    args = ap.parse_args()
    d = args.downloads

    en_words, en_table = build_language(
        "en", os.path.join(d, "en_full.txt"), os.path.join(d, "eng_sentences.tsv.bz2"), args.en_size)
    en_common = {w.lower() for w in en_words[:5000]}
    tr_words, tr_table = build_language(
        "tr", os.path.join(d, "tr_full.txt"), os.path.join(d, "tur_sentences.tsv.bz2"), args.tr_size, en_common)

    os.makedirs(args.out, exist_ok=True)
    for lang, words, table in (("tr", tr_words, tr_table), ("en", en_words, en_table)):
        with open(os.path.join(args.out, f"dict_{lang}.txt"), "w", encoding="utf-8", newline="\n") as f:
            f.write("\n".join(words) + "\n")
        with open(os.path.join(args.out, f"bigram_{lang}.txt"), "w", encoding="utf-8", newline="\n") as f:
            for _, prev, best in table[: args.max_bigram_rows]:
                f.write(prev + "\t" + " ".join(best) + "\n")
    print("done", file=sys.stderr)


if __name__ == "__main__":
    main()
