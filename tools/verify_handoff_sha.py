#!/usr/bin/env python3
"""
Offline SHA handoff verification tool for HiFox delivery comments.

Validates that the candidate SHA in a delivery comment matches the expected PR head.
No network calls, no task dispatching, no deployment.

Usage:
  python3 verify_handoff_sha.py <expected_sha> <comment_file>
  cat comment.txt | python3 verify_handoff_sha.py <expected_sha> -

Exit codes:
  0 - SHA matches
  1 - Missing marker or SHA field
  2 - Invalid SHA format
  3 - SHA mismatch
  4 - Multiple conflicting SHAs
  5 - Invalid arguments
"""

import sys
import re
from typing import Optional, Tuple


# SHA marker pattern: "候选 SHA:" followed by hex string
SHA_MARKER = r'候选\s*SHA\s*[:：]\s*([0-9a-fA-F]{40})'


def normalize_sha(sha: str) -> str:
    """Normalize SHA to lowercase."""
    return sha.lower().strip()


def extract_candidate_sha(text: str) -> Tuple[Optional[str], str]:
    """
    Extract candidate SHA from comment text.

    Returns:
        (sha, error_message) - sha is None if error occurred
    """
    matches = re.findall(SHA_MARKER, text)

    if not matches:
        return None, "ERROR: Missing '候选 SHA:' marker or SHA field"

    # Normalize all found SHAs
    normalized = [normalize_sha(m) for m in matches]

    # Check for conflicts
    unique_shas = set(normalized)
    if len(unique_shas) > 1:
        return None, f"ERROR: Multiple conflicting SHAs found: {len(unique_shas)} different values"

    sha = normalized[0]

    # Validate SHA format (should be caught by regex, but double-check)
    if not re.match(r'^[0-9a-f]{40}$', sha):
        return None, f"ERROR: Invalid SHA format: {sha}"

    return sha, ""


def verify_sha(expected: str, comment_text: str) -> Tuple[int, str]:
    """
    Verify candidate SHA matches expected.

    Returns:
        (exit_code, message)
    """
    # Normalize expected SHA
    expected = normalize_sha(expected)

    # Validate expected SHA format
    if not re.match(r'^[0-9a-f]{40}$', expected):
        return 5, f"ERROR: Invalid expected SHA format: {expected}"

    # Extract candidate SHA
    candidate, error = extract_candidate_sha(comment_text)

    if candidate is None:
        return 1 if "Missing" in error else 4, error

    # Compare SHAs (case-insensitive)
    if candidate != expected:
        return 3, f"ERROR: SHA mismatch (expected: {expected[:8]}..., found: {candidate[:8]}...)"

    return 0, f"OK: SHA verified ({expected[:8]}...)"


def main():
    """Main entry point."""
    if len(sys.argv) != 3:
        print("Usage: verify_handoff_sha.py <expected_sha> <comment_file|->", file=sys.stderr)
        return 5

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
        return 5
    except Exception as e:
        print(f"ERROR: Failed to read input: {e}", file=sys.stderr)
        return 5

    # Verify SHA
    exit_code, message = verify_sha(expected_sha, comment_text)

    # Print message to appropriate stream
    if exit_code == 0:
        print(message)
    else:
        print(message, file=sys.stderr)

    return exit_code


if __name__ == '__main__':
    sys.exit(main())
