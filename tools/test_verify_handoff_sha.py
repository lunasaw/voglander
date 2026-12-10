#!/usr/bin/env python3
"""
Unit tests for verify_handoff_sha.py

Tests cover:
- Valid SHA matching
- Missing marker/field
- Invalid SHA format
- SHA mismatch
- Multiple conflicting SHAs
- Case insensitivity
- Boundary conditions
"""

import unittest
from io import StringIO
import sys
from verify_handoff_sha import extract_candidate_sha, verify_sha, normalize_sha


class TestNormalizeSha(unittest.TestCase):
    """Test SHA normalization."""

    def test_lowercase_conversion(self):
        """Should convert uppercase to lowercase."""
        self.assertEqual(
            normalize_sha("ABCDEF1234567890ABCDEF1234567890ABCDEF12"),
            "abcdef1234567890abcdef1234567890abcdef12"
        )

    def test_strip_whitespace(self):
        """Should strip leading/trailing whitespace."""
        self.assertEqual(
            normalize_sha("  abcdef1234567890abcdef1234567890abcdef12  "),
            "abcdef1234567890abcdef1234567890abcdef12"
        )

    def test_mixed_case(self):
        """Should handle mixed case."""
        self.assertEqual(
            normalize_sha("AbCdEf1234567890aBcDeF1234567890AbCdEf12"),
            "abcdef1234567890abcdef1234567890abcdef12"
        )


class TestExtractCandidateSha(unittest.TestCase):
    """Test candidate SHA extraction from comment text."""

    def test_valid_sha_extraction(self):
        """Should extract valid SHA with marker."""
        text = "待验收 | Refs #189 | 候选 SHA: b9f67bfcbe658caa7024e32515d68ec0dc577614"
        sha, error = extract_candidate_sha(text)
        self.assertEqual(sha, "b9f67bfcbe658caa7024e32515d68ec0dc577614")
        self.assertEqual(error, "")

    def test_missing_marker(self):
        """Should fail when marker is missing."""
        text = "待验收 | Refs #189 | SHA: b9f67bfcbe658caa7024e32515d68ec0dc577614"
        sha, error = extract_candidate_sha(text)
        self.assertIsNone(sha)
        self.assertIn("Missing", error)

    def test_missing_sha_field(self):
        """Should fail when SHA field is missing."""
        text = "待验收 | Refs #189 | 候选 SHA:"
        sha, error = extract_candidate_sha(text)
        self.assertIsNone(sha)
        self.assertIn("Missing", error)

    def test_invalid_sha_length(self):
        """Should fail when SHA is not 40 characters."""
        text = "待验收 | Refs #189 | 候选 SHA: b9f67bfc"
        sha, error = extract_candidate_sha(text)
        self.assertIsNone(sha)
        self.assertIn("Missing", error)

    def test_invalid_sha_characters(self):
        """Should fail when SHA contains invalid characters."""
        text = "待验收 | Refs #189 | 候选 SHA: g9f67bfcbe658caa7024e32515d68ec0dc577614"
        sha, error = extract_candidate_sha(text)
        self.assertIsNone(sha)
        self.assertIn("Missing", error)

    def test_multiple_different_shas(self):
        """Should fail when multiple conflicting SHAs found."""
        text = """
        候选 SHA: b9f67bfcbe658caa7024e32515d68ec0dc577614
        候选 SHA: a1234567890123456789012345678901234567890
        """
        sha, error = extract_candidate_sha(text)
        self.assertIsNone(sha)
        self.assertIn("Multiple conflicting", error)

    def test_multiple_same_sha(self):
        """Should succeed when same SHA appears multiple times."""
        text = """
        候选 SHA: b9f67bfcbe658caa7024e32515d68ec0dc577614
        候选 SHA: b9f67bfcbe658caa7024e32515d68ec0dc577614
        """
        sha, error = extract_candidate_sha(text)
        self.assertEqual(sha, "b9f67bfcbe658caa7024e32515d68ec0dc577614")
        self.assertEqual(error, "")

    def test_case_insensitive_matching(self):
        """Should treat uppercase and lowercase as same SHA."""
        text = """
        候选 SHA: B9F67BFCBE658CAA7024E32515D68EC0DC577614
        候选 SHA: b9f67bfcbe658caa7024e32515d68ec0dc577614
        """
        sha, error = extract_candidate_sha(text)
        self.assertEqual(sha, "b9f67bfcbe658caa7024e32515d68ec0dc577614")
        self.assertEqual(error, "")

    def test_chinese_colon(self):
        """Should accept Chinese colon (：) in marker."""
        text = "待验收 | Refs #189 | 候选 SHA：b9f67bfcbe658caa7024e32515d68ec0dc577614"
        sha, error = extract_candidate_sha(text)
        self.assertEqual(sha, "b9f67bfcbe658caa7024e32515d68ec0dc577614")
        self.assertEqual(error, "")

    def test_whitespace_variations(self):
        """Should handle various whitespace around marker."""
        text = "候选  SHA  :  b9f67bfcbe658caa7024e32515d68ec0dc577614"
        sha, error = extract_candidate_sha(text)
        self.assertEqual(sha, "b9f67bfcbe658caa7024e32515d68ec0dc577614")
        self.assertEqual(error, "")


class TestVerifySha(unittest.TestCase):
    """Test SHA verification logic."""

    def test_matching_sha(self):
        """Should return 0 when SHAs match."""
        expected = "b9f67bfcbe658caa7024e32515d68ec0dc577614"
        text = f"候选 SHA: {expected}"
        code, msg = verify_sha(expected, text)
        self.assertEqual(code, 0)
        self.assertIn("OK", msg)

    def test_matching_sha_case_insensitive(self):
        """Should return 0 when SHAs match (case insensitive)."""
        expected = "b9f67bfcbe658caa7024e32515d68ec0dc577614"
        text = "候选 SHA: B9F67BFCBE658CAA7024E32515D68EC0DC577614"
        code, msg = verify_sha(expected, text)
        self.assertEqual(code, 0)
        self.assertIn("OK", msg)

    def test_sha_mismatch(self):
        """Should return 3 when SHAs don't match."""
        expected = "b9f67bfcbe658caa7024e32515d68ec0dc577614"
        text = "候选 SHA: a1234567890123456789012345678901234567890"
        code, msg = verify_sha(expected, text)
        self.assertEqual(code, 3)
        self.assertIn("mismatch", msg)

    def test_missing_marker(self):
        """Should return 1 when marker is missing."""
        expected = "b9f67bfcbe658caa7024e32515d68ec0dc577614"
        text = "No marker here"
        code, msg = verify_sha(expected, text)
        self.assertEqual(code, 1)
        self.assertIn("Missing", msg)

    def test_multiple_conflicting_shas(self):
        """Should return 4 when multiple different SHAs found."""
        expected = "b9f67bfcbe658caa7024e32515d68ec0dc577614"
        text = """
        候选 SHA: b9f67bfcbe658caa7024e32515d68ec0dc577614
        候选 SHA: a1234567890123456789012345678901234567890
        """
        code, msg = verify_sha(expected, text)
        self.assertEqual(code, 4)
        self.assertIn("Multiple conflicting", msg)

    def test_invalid_expected_sha_format(self):
        """Should return 5 when expected SHA format is invalid."""
        expected = "invalid"
        text = "候选 SHA: b9f67bfcbe658caa7024e32515d68ec0dc577614"
        code, msg = verify_sha(expected, text)
        self.assertEqual(code, 5)
        self.assertIn("Invalid expected SHA", msg)

    def test_non_hex_expected_sha(self):
        """Should return 5 when expected SHA contains non-hex chars."""
        expected = "g9f67bfcbe658caa7024e32515d68ec0dc577614"
        text = "候选 SHA: b9f67bfcbe658caa7024e32515d68ec0dc577614"
        code, msg = verify_sha(expected, text)
        self.assertEqual(code, 5)
        self.assertIn("Invalid expected SHA", msg)


class TestEdgeCases(unittest.TestCase):
    """Test edge cases and boundary conditions."""

    def test_empty_text(self):
        """Should handle empty text."""
        expected = "b9f67bfcbe658caa7024e32515d68ec0dc577614"
        text = ""
        code, msg = verify_sha(expected, text)
        self.assertEqual(code, 1)
        self.assertIn("Missing", msg)

    def test_text_with_only_whitespace(self):
        """Should handle text with only whitespace."""
        expected = "b9f67bfcbe658caa7024e32515d68ec0dc577614"
        text = "   \n\n\t  "
        code, msg = verify_sha(expected, text)
        self.assertEqual(code, 1)
        self.assertIn("Missing", msg)

    def test_sha_in_middle_of_long_text(self):
        """Should extract SHA from middle of long text."""
        expected = "b9f67bfcbe658caa7024e32515d68ec0dc577614"
        text = f"""
        This is a long comment with lots of text before the marker.

        候选 SHA: {expected}

        And lots of text after the marker as well.
        """
        code, msg = verify_sha(expected, text)
        self.assertEqual(code, 0)
        self.assertIn("OK", msg)

    def test_sha_at_end_of_line(self):
        """Should extract SHA at end of line."""
        expected = "b9f67bfcbe658caa7024e32515d68ec0dc577614"
        text = f"待验收 | Refs #189 | 候选 SHA: {expected}"
        code, msg = verify_sha(expected, text)
        self.assertEqual(code, 0)
        self.assertIn("OK", msg)

    def test_sha_with_trailing_newline(self):
        """Should handle SHA with trailing newline."""
        expected = "b9f67bfcbe658caa7024e32515d68ec0dc577614"
        text = f"候选 SHA: {expected}\n"
        code, msg = verify_sha(expected, text)
        self.assertEqual(code, 0)
        self.assertIn("OK", msg)


if __name__ == '__main__':
    unittest.main()
