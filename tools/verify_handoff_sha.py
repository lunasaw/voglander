#!/usr/bin/env python3
"""
Offline SHA handoff verification tool for delivery receipts.

Validates that the candidate SHA in a delivery comment matches the expected
PR head. The candidate field is checked as a whole token: it must be exactly
40 hexadecimal characters, so truncated, over-long, or text-suffixed values
are rejected. No network calls, no task dispatching, no deployment.

Usage:
  python3 verify_handoff_sha.py <expected_sha> <comment_file>
  cat comment.txt | python3 verify_handoff_sha.py <expected_sha> -

Exit codes:
  0 - SHA matches
  1 - Missing marker or empty candidate field
  2 - Invalid candidate SHA format (not exactly 40 hexadecimal characters)
  3 - SHA mismatch
  4 - Multiple distinct candidate SHAs
  5 - Invalid arguments or unreadable input
"""

import sys
import re
from typing import List, Tuple


# Marker pattern: the candidate SHA label followed by a colon.
MARKER = re.compile(r'候选\s*SHA\s*[:：]')

# A candidate must be exactly 40 hexadecimal characters, nothing more.
FULL_SHA = re.compile(r'^[0-9a-f]{40}$')

# Punctuation that may legally delimit a field value in prose or Markdown.
# Only these characters are trimmed from the token edges before validation,
# so a value glued to a letter is never silently accepted.
BOUNDARY_CHARS = "|,;:!?()[]{}<>'\"`*_~、，；：。！？（）【】「」『』“”‘’"

EXIT_OK = 0
EXIT_MISSING = 1
EXIT_INVALID_FORMAT = 2
EXIT_MISMATCH = 3
EXIT_CONFLICT = 4
EXIT_USAGE = 5


def normalize_sha(sha: str) -> str:
    """Normalize SHA to lowercase without surrounding whitespace."""
    return sha.strip().lower()


def _first_token_after(text: str, start: int) -> str:
    """Return the first whitespace-delimited token after ``start``.

    Shell examples may end the token with a literal newline escape and
    an optional closing quote. Preserve all other escapes for validation.
    """
    remainder = text[start:]
    if not remainder:
        return ""
    first_line = remainder.splitlines()[0]
    tokens = first_line.split()
    if not tokens:
        return ""
    token = tokens[0]
    value, separator, suffix = token.partition("\\")
    if value and separator and suffix in ("n", "n'", 'n"'):
        return value
    return token


def _trim_boundaries(token: str) -> str:
    """Trim only legal delimiter punctuation from both token edges."""
    return token.strip(BOUNDARY_CHARS)


def extract_candidate_shas(text: str) -> Tuple[int, List[str], str]:
    """
    Extract and validate every candidate SHA field in ``text``.

    Returns:
        (exit_code, shas, error_message) - ``shas`` holds normalized values
        only when the return code is ``EXIT_OK``.
    """
    matches = list(MARKER.finditer(text))

    if not matches:
        return EXIT_MISSING, [], "ERROR: Missing candidate SHA marker or value"

    shas: List[str] = []
    for match in matches:
        token = _trim_boundaries(_first_token_after(text, match.end()))
        if not token:
            return EXIT_MISSING, [], "ERROR: Missing candidate SHA marker or value"

        normalized = normalize_sha(token)
        if not FULL_SHA.match(normalized):
            return (
                EXIT_INVALID_FORMAT,
                [],
                "ERROR: Invalid candidate SHA format "
                "(expected exactly 40 hexadecimal characters)",
            )
        shas.append(normalized)

    return EXIT_OK, shas, ""


def verify_sha(expected: str, comment_text: str) -> Tuple[int, str]:
    """
    Verify candidate SHA matches expected.

    Returns:
        (exit_code, message)
    """
    expected = normalize_sha(expected)

    if not FULL_SHA.match(expected):
        return (
            EXIT_USAGE,
            "ERROR: Invalid expected SHA format "
            "(expected exactly 40 hexadecimal characters)",
        )

    candidate_code, candidates, error = extract_candidate_shas(comment_text)

    if candidate_code != EXIT_OK:
        return candidate_code, error

    unique_shas = set(candidates)
    if len(unique_shas) > 1:
        return (
            EXIT_CONFLICT,
            f"ERROR: Multiple conflicting SHAs found: {len(unique_shas)} different values",
        )

    candidate = candidates[0]
    if candidate != expected:
        return EXIT_MISMATCH, f"ERROR: SHA mismatch (expected: {expected[:8]}...)"

    return EXIT_OK, f"OK: SHA verified ({expected[:8]}...)"


def main() -> int:
    """Main entry point."""
    if len(sys.argv) != 3:
        print("Usage: verify_handoff_sha.py <expected_sha> <comment_file|->", file=sys.stderr)
        return EXIT_USAGE

    expected_sha = sys.argv[1]
    comment_source = sys.argv[2]

    # Read comment text
    try:
        if comment_source == '-':
            comment_text = sys.stdin.read()
        else:
            with open(comment_source, 'r', encoding='utf-8') as f:
                comment_text = f.read()
    except FileNotFoundError:
        print(f"ERROR: File not found: {comment_source}", file=sys.stderr)
        return EXIT_USAGE
    except Exception as e:
        print(f"ERROR: Failed to read input: {e}", file=sys.stderr)
        return EXIT_USAGE

    # Verify SHA
    exit_code, message = verify_sha(expected_sha, comment_text)

    # Print message to appropriate stream
    if exit_code == EXIT_OK:
        print(message)
    else:
        print(message, file=sys.stderr)

    return exit_code


if __name__ == '__main__':
    sys.exit(main())
