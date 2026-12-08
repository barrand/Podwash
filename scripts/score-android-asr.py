#!/usr/bin/env python3
"""Score a candidate's timed words against the shared short ASR fixture."""

import argparse
from dataclasses import dataclass
from functools import cache
import json
import math
from pathlib import Path
import re


ROOT = Path(__file__).resolve().parents[1]
FIXTURE = ROOT / "PodWash/PodWashTests/Fixtures/asr/asr_fixture_expected.json"
MAX_WORD_ERRORS = 2
MAX_BOUNDARY_DRIFT_MS = 200


@dataclass(frozen=True)
class Word:
    text: str
    start: float
    end: float


def normalize(raw):
    return re.sub(r"^[^a-z0-9]+|[^a-z0-9]+$", "", raw.lower())


def load_words(rows):
    if not isinstance(rows, list):
        raise ValueError("Expected an array of {word, start, end} entries")
    words = []
    for row in rows:
        raw = row["word"]
        start, end = row["start"], row["end"]
        if not (math.isfinite(start) and math.isfinite(end) and 0 <= start <= end):
            raise ValueError(f"Invalid timestamps for {raw!r}: {start!r}, {end!r}")
        normalized = normalize(raw)
        if normalized:
            words.append(Word(normalized, start, end))
    return words


def whisper_words(raw):
    """Join subword tokens using the lexical span, ignoring punctuation-only tokens."""
    words = []
    for segment in raw["transcription"]:
        spans = []
        parts = []
        offset = 0
        for token in segment["tokens"]:
            text = token["text"]
            if text.startswith("[_") and text.endswith("]"):
                continue
            spans.append((offset, offset + len(text), token))
            parts.append(text)
            offset += len(text)

        used = set()
        for match in re.finditer(r"\S+", "".join(parts)):
            raw_word = match.group()
            left = re.search(r"[A-Za-z0-9]", raw_word)
            right = re.search(r"[A-Za-z0-9][^A-Za-z0-9]*$", raw_word)
            if not left or not right:
                continue
            start = match.start() + left.start()
            end = match.start() + right.start() + 1
            overlaps = [(i, t) for i, (a, b, t) in enumerate(spans) if a < end and b > start]
            if not overlaps or any(i in used for i, _ in overlaps):
                raise ValueError(f"Token timing cannot distinguish the word {raw_word!r}")
            times = [token["offsets"] for _, token in overlaps]
            if any(t["from"] < 0 or t["to"] < t["from"] for t in times):
                raise ValueError(f"Missing or invalid timing for the word {raw_word!r}")
            used.update(i for i, _ in overlaps)
            words.append({
                "word": raw_word,
                "start": min(t["from"] for t in times) / 1000,
                "end": max(t["to"] for t in times) / 1000,
            })
    return load_words(words)


def sherpa_words(raw):
    tokens, starts, durations = raw["tokens"], raw["timestamps"], raw["durations"]
    if not tokens or len(tokens) != len(starts) or len(tokens) != len(durations):
        raise ValueError("Sherpa output needs a start and duration for every token")
    return whisper_words({"transcription": [{"tokens": [
        {"text": token, "offsets": {"from": start * 1000, "to": (start + duration) * 1000}}
        for token, start, duration in zip(tokens, starts, durations)
    ]}]})


def boundary_drifts(expected, actual):
    return abs(expected.start - actual.start), abs(expected.end - actual.end)


def score(expected, actual):
    # Use edit distance rather than comparing by position: a missing word
    # should not count the rest of the short clip as substitutions.
    @cache
    def align(i, j):
        if i == len(expected) or j == len(actual):
            return len(expected) - i + len(actual) - j, ()

        choices = []
        for next_i, next_j in ((i + 1, j), (i, j + 1)):
            errors, matches = align(next_i, next_j)
            choices.append((errors + 1, matches))

        errors, matches = align(i + 1, j + 1)
        if expected[i].text == actual[j].text:
            choices.append((errors, ((i, j),) + matches))
        else:
            choices.append((errors + 1, matches))

        # Prefer more matching words, then smaller total timing difference
        # when repeated tokens allow more than one minimum-edit alignment.
        def ranking(choice):
            edits, pairs = choice
            drift = sum(sum(boundary_drifts(expected[a], actual[b])) for a, b in pairs)
            return edits, -len(pairs), drift

        return min(choices, key=ranking)

    errors, pairs = align(0, 0)
    drifts = [seconds * 1000 for i, j in pairs for seconds in boundary_drifts(expected[i], actual[j])]
    max_drift = max(drifts) if drifts else None
    return {
        "reference_words": len(expected),
        "candidate_words": len(actual),
        "matched_words": len(pairs),
        "word_errors": errors,
        "max_boundary_drift_ms": round(max_drift, 3) if max_drift is not None else None,
        "word_timing_pass": errors <= MAX_WORD_ERRORS
        and max_drift is not None
        and round(max_drift, 3) <= MAX_BOUNDARY_DRIFT_MS,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("transcript", type=Path, help="JSON transcript to score")
    parser.add_argument("--format", choices=("timed-words", "whisper", "sherpa"), default="timed-words",
                        help="PodWash timed words in seconds, or raw whisper.cpp or sherpa-onnx output")
    parser.add_argument("--run", help="Select a run ID from a saved benchmark results file")
    args = parser.parse_args()
    try:
        expected = load_words(json.loads(FIXTURE.read_text(encoding="utf-8")))
        raw = json.loads(args.transcript.read_text(encoding="utf-8-sig"))
        if args.run:
            if args.format != "timed-words":
                raise ValueError("Saved benchmark runs contain normalized timed words")
            run = next((item for item in raw["runs"] if item["id"] == args.run), None)
            if not run or run["timed_words"] is None:
                raise ValueError(f"No timed words for run {args.run!r}")
            raw = run["timed_words"]
        loader = {"timed-words": load_words, "whisper": whisper_words, "sherpa": sherpa_words}[args.format]
        actual = loader(raw)
        result = score(expected, actual)
    except (OSError, KeyError, TypeError, ValueError) as error:
        parser.error(str(error))
    print(json.dumps(result, indent=2))
    return 0 if result["word_timing_pass"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
