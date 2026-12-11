#!/usr/bin/env python3
"""
Unit tests for verify_handoff_sha.py

Tests cover:
- SHA normalization
- Candidate field extraction with strict 40-character validation
- Delimiters, casing and input channels
- Exit code contract including code 2 for malformed fields
- Absence of receipt content in messages
"""

import unittest

from verify_handoff_sha import (
    EXIT_CONFLICT,
    EXIT_INVALID_FORMAT,
    EXIT_MISMATCH,
    EXIT_MISSING,
    EXIT_OK,
    EXIT_USAGE,
    extract_candidate_shas,
    normalize_sha,
    verify_sha,
)

SHA = "b9f67bfcbe658caa7024e32515d68ec0dc577614"
OTHER = "0123456789abcdef0123456789abcdef01234567"
SENTINEL = "INTERNAL-RECEIPT-BODY-7f21"


class TestNormalizeSha(unittest.TestCase):
    """Test SHA normalization."""

    def test_lowercase_conversion(self):
        self.assertEqual(normalize_sha(SHA.upper()), SHA)

    def test_strip_whitespace(self):
        self.assertEqual(normalize_sha(f"  {SHA}  "), SHA)

    def test_mixed_case(self):
        mixed = "".join(
            char.upper() if index % 2 else char
            for index, char in enumerate(SHA)
        )
        self.assertEqual(normalize_sha(mixed), SHA)


class TestExtractCandidateShas(unittest.TestCase):
    """Test candidate field extraction and strict validation."""

    def test_valid_sha_extraction(self):
        code, shas, error = extract_candidate_shas(
            f"待验收 | Refs #189 | 候选 SHA: {SHA}"
        )
        self.assertEqual(code, EXIT_OK)
        self.assertEqual(shas, [SHA])
        self.assertEqual(error, "")

    def test_missing_marker(self):
        code, shas, error = extract_candidate_shas(f"待验收 | Refs #189 | SHA: {SHA}")
        self.assertEqual(code, EXIT_MISSING)
        self.assertEqual(shas, [])
        self.assertIn("Missing", error)

    def test_empty_candidate_field(self):
        code, shas, _ = extract_candidate_shas("待验收 | Refs #189 | 候选 SHA:")
        self.assertEqual(code, EXIT_MISSING)
        self.assertEqual(shas, [])

    def test_candidate_field_on_next_line_is_missing(self):
        code, _, _ = extract_candidate_shas(f"候选 SHA:\n{SHA}")
        self.assertEqual(code, EXIT_MISSING)

    def test_39_characters_rejected(self):
        code, shas, _ = extract_candidate_shas(f"候选 SHA: {SHA[:39]}")
        self.assertEqual(code, EXIT_INVALID_FORMAT)
        self.assertEqual(shas, [])

    def test_41_characters_rejected(self):
        code, shas, _ = extract_candidate_shas(f"候选 SHA: {SHA}a")
        self.assertEqual(code, EXIT_INVALID_FORMAT)
        self.assertEqual(shas, [])

    def test_sticky_hex_suffix_rejected(self):
        code, _, _ = extract_candidate_shas(f"候选 SHA: {SHA}f")
        self.assertEqual(code, EXIT_INVALID_FORMAT)

    def test_sticky_letters_rejected(self):
        code, _, _ = extract_candidate_shas(f"候选 SHA: {SHA}xyz")
        self.assertEqual(code, EXIT_INVALID_FORMAT)

    def test_sticky_prefix_rejected(self):
        code, _, _ = extract_candidate_shas(f"候选 SHA: sha{SHA}")
        self.assertEqual(code, EXIT_INVALID_FORMAT)

    def test_non_hex_character_rejected(self):
        code, _, _ = extract_candidate_shas(f"候选 SHA: g{SHA[1:]}")
        self.assertEqual(code, EXIT_INVALID_FORMAT)

    def test_uppercase_normalized(self):
        code, shas, _ = extract_candidate_shas(f"候选 SHA: {SHA.upper()}")
        self.assertEqual(code, EXIT_OK)
        self.assertEqual(shas, [SHA])

    def test_multiple_valid_values_returned(self):
        text = f"候选 SHA: {SHA}\n候选 SHA: {OTHER}\n"
        code, shas, _ = extract_candidate_shas(text)
        self.assertEqual(code, EXIT_OK)
        self.assertEqual(sorted(shas), sorted([SHA, OTHER]))

    def test_same_value_repeated(self):
        text = f"候选 SHA: {SHA}\n候选 SHA: {SHA}\n"
        code, shas, _ = extract_candidate_shas(text)
        self.assertEqual(code, EXIT_OK)
        self.assertEqual(shas, [SHA, SHA])

    def test_valid_and_invalid_fields_rejected(self):
        text = f"候选 SHA: {SHA}\n候选 SHA: {SHA}a\n"
        code, _, _ = extract_candidate_shas(text)
        self.assertEqual(code, EXIT_INVALID_FORMAT)

    def test_chinese_colon(self):
        code, shas, _ = extract_candidate_shas(f"待验收 | Refs #189 | 候选 SHA：{SHA}")
        self.assertEqual(code, EXIT_OK)
        self.assertEqual(shas, [SHA])

    def test_whitespace_variations(self):
        code, shas, _ = extract_candidate_shas(f"候选  SHA  :  {SHA}")
        self.assertEqual(code, EXIT_OK)
        self.assertEqual(shas, [SHA])

    def test_backtick_delimited(self):
        code, shas, _ = extract_candidate_shas(f"候选 SHA: `{SHA}`")
        self.assertEqual(code, EXIT_OK)
        self.assertEqual(shas, [SHA])

    def test_markdown_bold(self):
        code, shas, _ = extract_candidate_shas(f"候选 SHA: **{SHA}**")
        self.assertEqual(code, EXIT_OK)
        self.assertEqual(shas, [SHA])

    def test_parenthesized(self):
        code, shas, _ = extract_candidate_shas(f"候选 SHA: ({SHA})")
        self.assertEqual(code, EXIT_OK)
        self.assertEqual(shas, [SHA])

    def test_pipe_delimited(self):
        code, shas, _ = extract_candidate_shas(f"| 候选 SHA: {SHA} |")
        self.assertEqual(code, EXIT_OK)
        self.assertEqual(shas, [SHA])

    def test_trailing_pipe_without_space(self):
        code, shas, _ = extract_candidate_shas(f"候选 SHA: {SHA}|")
        self.assertEqual(code, EXIT_OK)
        self.assertEqual(shas, [SHA])

    def test_cjk_full_stop(self):
        code, shas, _ = extract_candidate_shas(f"候选 SHA: {SHA}。")
        self.assertEqual(code, EXIT_OK)
        self.assertEqual(shas, [SHA])

    def test_fullwidth_parentheses(self):
        code, shas, _ = extract_candidate_shas(f"候选 SHA: （{SHA}）")
        self.assertEqual(code, EXIT_OK)
        self.assertEqual(shas, [SHA])

    def test_trailing_prose_on_same_line(self):
        code, shas, _ = extract_candidate_shas(f"候选 SHA: {SHA} 为本次候选。")
        self.assertEqual(code, EXIT_OK)
        self.assertEqual(shas, [SHA])

    def test_shell_escape_terminates_field(self):
        code, shas, _ = extract_candidate_shas(
            f"printf '待验收 | Refs #189 | 候选 SHA: {SHA}\\n' > receipt.txt"
        )
        self.assertEqual(code, EXIT_OK)
        self.assertEqual(shas, [SHA])

    def test_unknown_escape_is_invalid(self):
        code, shas, _ = extract_candidate_shas(f"候选 SHA: {SHA}\\note")
        self.assertEqual((code, shas), (EXIT_INVALID_FORMAT, []))

    def test_trailing_text_after_escaped_newline_is_invalid(self):
        code, shas, _ = extract_candidate_shas(f"候选 SHA: {SHA}\\nextra")
        self.assertEqual((code, shas), (EXIT_INVALID_FORMAT, []))

    def test_dangling_escape_is_invalid(self):
        code, shas, _ = extract_candidate_shas(f"候选 SHA: {SHA}\\")
        self.assertEqual((code, shas), (EXIT_INVALID_FORMAT, []))

    def test_shell_escape_does_not_excuse_sticky_text(self):
        code, _, _ = extract_candidate_shas(f"候选 SHA: {SHA}xyz\\n")
        self.assertEqual(code, EXIT_INVALID_FORMAT)

    def test_table_row_without_colon_is_not_a_candidate(self):
        code, _, _ = extract_candidate_shas(f"| 候选 SHA | `{SHA}` |")
        self.assertEqual(code, EXIT_MISSING)


class TestVerifySha(unittest.TestCase):
    """Test SHA verification logic."""

    def test_matching_sha(self):
        code, msg = verify_sha(SHA, f"候选 SHA: {SHA}")
        self.assertEqual(code, EXIT_OK)
        self.assertIn("OK", msg)

    def test_matching_sha_case_insensitive(self):
        code, msg = verify_sha(SHA, f"候选 SHA: {SHA.upper()}")
        self.assertEqual(code, EXIT_OK)
        self.assertIn("OK", msg)

    def test_expected_sha_with_surrounding_spaces(self):
        code, _ = verify_sha(f"  {SHA}  ", f"候选 SHA: {SHA}")
        self.assertEqual(code, EXIT_OK)

    def test_sha_mismatch(self):
        code, msg = verify_sha(SHA, f"候选 SHA: {OTHER}")
        self.assertEqual(code, EXIT_MISMATCH)
        self.assertIn("mismatch", msg)

    def test_missing_marker(self):
        code, msg = verify_sha(SHA, "No marker here")
        self.assertEqual(code, EXIT_MISSING)
        self.assertIn("Missing", msg)

    def test_empty_candidate_field(self):
        code, _ = verify_sha(SHA, "候选 SHA:")
        self.assertEqual(code, EXIT_MISSING)

    def test_invalid_candidate_format(self):
        code, msg = verify_sha(SHA, f"候选 SHA: {SHA}a")
        self.assertEqual(code, EXIT_INVALID_FORMAT)
        self.assertIn("Invalid candidate SHA format", msg)

    def test_multiple_conflicting_shas(self):
        text = f"候选 SHA: {SHA}\n候选 SHA: {OTHER}\n"
        code, msg = verify_sha(SHA, text)
        self.assertEqual(code, EXIT_CONFLICT)
        self.assertIn("Multiple conflicting", msg)

    def test_invalid_expected_sha_format(self):
        code, msg = verify_sha("invalid", f"候选 SHA: {SHA}")
        self.assertEqual(code, EXIT_USAGE)
        self.assertIn("Invalid expected SHA", msg)

    def test_short_expected_sha_format(self):
        code, _ = verify_sha(SHA[:39], f"候选 SHA: {SHA}")
        self.assertEqual(code, EXIT_USAGE)

    def test_non_hex_expected_sha(self):
        code, msg = verify_sha(f"g{SHA[1:]}", f"候选 SHA: {SHA}")
        self.assertEqual(code, EXIT_USAGE)
        self.assertIn("Invalid expected SHA", msg)


class TestNoEcho(unittest.TestCase):
    """Messages must never contain receipt body content."""

    def assert_message_clean(self, message):
        self.assertNotIn(SENTINEL, message)

    def test_success_message_is_clean(self):
        _, message = verify_sha(SHA, f"{SENTINEL}\n候选 SHA: {SHA}\n")
        self.assert_message_clean(message)

    def test_mismatch_message_does_not_include_candidate(self):
        _, message = verify_sha(SHA, f"{SENTINEL}\n候选 SHA: {OTHER}\n")
        self.assert_message_clean(message)
        self.assertNotIn(OTHER, message)

    def test_invalid_format_message_is_clean(self):
        _, message = verify_sha(SHA, f"{SENTINEL}\n候选 SHA: {SHA}xyz\n")
        self.assert_message_clean(message)
        self.assertNotIn("xyz", message)

    def test_missing_message_is_clean(self):
        _, message = verify_sha(SHA, f"{SENTINEL}\nplain body\n")
        self.assert_message_clean(message)

    def test_conflict_message_is_clean(self):
        _, message = verify_sha(SHA, f"{SENTINEL}\n候选 SHA: {SHA}\n候选 SHA: {OTHER}\n")
        self.assert_message_clean(message)


class TestEdgeCases(unittest.TestCase):
    """Test edge cases and boundary conditions."""

    def test_empty_text(self):
        code, msg = verify_sha(SHA, "")
        self.assertEqual(code, EXIT_MISSING)
        self.assertIn("Missing", msg)

    def test_text_with_only_whitespace(self):
        code, _ = verify_sha(SHA, "   \n\n\t  ")
        self.assertEqual(code, EXIT_MISSING)

    def test_sha_in_middle_of_long_text(self):
        text = (
            "This is a long comment with lots of text before the marker.\n\n"
            f"候选 SHA: {SHA}\n\n"
            "And lots of text after the marker as well.\n"
        )
        code, _ = verify_sha(SHA, text)
        self.assertEqual(code, EXIT_OK)

    def test_sha_with_trailing_newline(self):
        code, _ = verify_sha(SHA, f"候选 SHA: {SHA}\n")
        self.assertEqual(code, EXIT_OK)

    def test_sha_with_crlf_line_ending(self):
        code, _ = verify_sha(SHA, f"候选 SHA: {SHA}\r\n")
        self.assertEqual(code, EXIT_OK)

    def test_no_trailing_newline(self):
        code, _ = verify_sha(SHA, f"候选 SHA: {SHA}")
        self.assertEqual(code, EXIT_OK)


if __name__ == '__main__':
    unittest.main()
