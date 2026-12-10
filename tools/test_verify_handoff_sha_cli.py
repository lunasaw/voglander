#!/usr/bin/env python3
"""End-to-end CLI tests for verify_handoff_sha.py.

Every case runs the script as a subprocess so the observed exit code and
streams match what a reviewer gets from a real shell invocation.
"""

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("verify_handoff_sha.py")
EXPECTED = "06728883da48b0a6668a54597e07204e4b181f44"
OTHER = "b9f67bfcbe658caa7024e32515d68ec0dc577614"
SENTINEL = "INTERNAL-RECEIPT-BODY-7f21"


def run_cli(args, stdin_text=None):
    """Run the tool with ``args`` and optional stdin text."""
    return subprocess.run(
        [sys.executable, str(SCRIPT), *args],
        input=stdin_text,
        capture_output=True,
        text=True,
        timeout=30,
        check=False,
    )


def combined_output(result):
    return f"{result.stdout}\n{result.stderr}"


class CliInputChannelTest(unittest.TestCase):
    """File and stdin must behave identically."""

    def test_valid_receipt_from_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            receipt = Path(tmp) / "receipt.txt"
            receipt.write_text(
                f"待验收 | Refs #189 | 候选 SHA: {EXPECTED}\n",
                encoding="utf-8",
            )
            result = run_cli([EXPECTED, str(receipt)])

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("OK", result.stdout)

    def test_valid_receipt_from_stdin(self):
        result = run_cli(
            [EXPECTED, "-"],
            stdin_text=f"待验收 | Refs #189 | 候选 SHA: {EXPECTED}\n",
        )

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("OK", result.stdout)

    def test_file_and_stdin_agree(self):
        text = f"待验收 | Refs #189 | 候选 SHA: {EXPECTED}\n"
        with tempfile.TemporaryDirectory() as tmp:
            receipt = Path(tmp) / "receipt.txt"
            receipt.write_text(text, encoding="utf-8")
            from_file = run_cli([EXPECTED, str(receipt)])
        from_stdin = run_cli([EXPECTED, "-"], stdin_text=text)

        self.assertEqual(from_file.returncode, from_stdin.returncode)


class CliRejectInvalidCandidateTest(unittest.TestCase):
    """Malformed candidate fields must exit with code 2."""

    def assert_rejected_as_invalid(self, candidate, label):
        result = run_cli([EXPECTED, "-"], stdin_text=f"候选 SHA: {candidate}\n")
        self.assertEqual(
            result.returncode,
            2,
            f"{label}: expected exit code 2, got {result.returncode} "
            f"({combined_output(result)!r})",
        )

    def test_rejects_39_hex_characters(self):
        self.assert_rejected_as_invalid(EXPECTED[:39], "39 hex characters")

    def test_rejects_41_hex_characters(self):
        self.assert_rejected_as_invalid(EXPECTED + "a", "41 hex characters")

    def test_rejects_41_uppercase_hex_characters(self):
        self.assert_rejected_as_invalid(EXPECTED.upper() + "A", "41 upper hex")

    def test_rejects_sticky_hex_suffix(self):
        self.assert_rejected_as_invalid(EXPECTED + "f", "sticky hex suffix")

    def test_rejects_sticky_letters(self):
        self.assert_rejected_as_invalid(EXPECTED + "xyz", "sticky letters")

    def test_rejects_sticky_leading_letters(self):
        self.assert_rejected_as_invalid("sha" + EXPECTED, "sticky prefix")

    def test_rejects_non_hex_inside(self):
        self.assert_rejected_as_invalid(
            "g" + EXPECTED[1:], "non-hex character"
        )

    def test_rejects_valid_and_overflow_lines_together(self):
        text = (
            f"候选 SHA: {EXPECTED}\n"
            f"候选 SHA: {EXPECTED}a\n"
        )
        result = run_cli([EXPECTED, "-"], stdin_text=text)
        self.assertEqual(result.returncode, 2, combined_output(result))

    def test_rejects_valid_and_short_lines_together(self):
        text = (
            f"候选 SHA: {EXPECTED}\n"
            f"候选 SHA: {EXPECTED[:12]}\n"
        )
        result = run_cli([EXPECTED, "-"], stdin_text=text)
        self.assertEqual(result.returncode, 2, combined_output(result))

    def test_rejects_valid_and_sticky_lines_together(self):
        text = (
            f"候选 SHA: {EXPECTED}\n"
            f"候选 SHA: {EXPECTED}xyz\n"
        )
        result = run_cli([EXPECTED, "-"], stdin_text=text)
        self.assertEqual(result.returncode, 2, combined_output(result))

    def test_shell_escape_does_not_excuse_sticky_text(self):
        result = run_cli(
            [EXPECTED, "-"],
            stdin_text=f"候选 SHA: {EXPECTED}xyz\\n",
        )
        self.assertEqual(result.returncode, 2, combined_output(result))


class CliAcceptLegalSeparatorsTest(unittest.TestCase):
    """Separators and casing around a well-formed value must still pass."""

    def assert_accepted(self, receipt):
        result = run_cli([EXPECTED, "-"], stdin_text=receipt)
        self.assertEqual(
            result.returncode,
            0,
            f"expected exit code 0 for {receipt!r}, got "
            f"{result.returncode} ({combined_output(result)!r})",
        )

    def test_backtick_wrapped(self):
        self.assert_accepted(f"候选 SHA: `{EXPECTED}`")

    def test_pipe_delimited(self):
        self.assert_accepted(f"| 候选 SHA: {EXPECTED} |")

    def test_trailing_pipe_without_space(self):
        self.assert_accepted(f"候选 SHA: {EXPECTED}|")

    def test_markdown_bold(self):
        self.assert_accepted(f"候选 SHA: **{EXPECTED}**")

    def test_parenthesized(self):
        self.assert_accepted(f"候选 SHA: ({EXPECTED})")

    def test_cjk_full_stop(self):
        self.assert_accepted(f"候选 SHA: {EXPECTED}。")

    def test_fullwidth_parentheses(self):
        self.assert_accepted(f"候选 SHA: （{EXPECTED}）")

    def test_uppercase_value(self):
        self.assert_accepted(f"候选 SHA: {EXPECTED.upper()}")

    def test_mixed_case_value(self):
        mixed = "".join(
            char.upper() if index % 2 else char
            for index, char in enumerate(EXPECTED)
        )
        self.assert_accepted(f"候选 SHA: {mixed}")

    def test_chinese_colon(self):
        self.assert_accepted(f"候选 SHA：{EXPECTED}")

    def test_surrounded_by_whitespace(self):
        self.assert_accepted(f"候选  SHA  :   {EXPECTED}   ")

    def test_trailing_newline_at_end_of_file(self):
        self.assert_accepted(f"候选 SHA: {EXPECTED}\n")

    def test_trailing_prose_on_same_line(self):
        self.assert_accepted(f"候选 SHA: {EXPECTED} 为本次候选。")

    def test_same_value_repeated(self):
        receipt = (
            f"候选 SHA: {EXPECTED}\n"
            f"| 候选 SHA | `{EXPECTED}` |\n"
        )
        self.assert_accepted(receipt)

    def test_shell_escape_terminates_field(self):
        receipt = (
            f"printf '待验收 | Refs #189 | 候选 SHA: {EXPECTED}\\n' > receipt.txt"
        )
        self.assert_accepted(receipt)

    def test_receipt_with_header_table_and_shell_example(self):
        receipt = (
            f"待验收 | Refs #189 | 候选 SHA: {EXPECTED}\n\n"
            "| 项 | 值 |\n"
            f"| --- | --- |\n"
            f"| 候选 SHA | `{EXPECTED}` |\n\n"
            "```bash\n"
            f"printf '候选 SHA: {EXPECTED}\\n' > receipt.txt\n"
            "```\n"
        )
        self.assert_accepted(receipt)


class CliExitCodeContractTest(unittest.TestCase):
    """Exit codes must match the documented contract."""

    def test_missing_marker_returns_one(self):
        result = run_cli([EXPECTED, "-"], stdin_text="没有标记的正文\n")
        self.assertEqual(result.returncode, 1, combined_output(result))

    def test_empty_candidate_field_returns_one(self):
        result = run_cli([EXPECTED, "-"], stdin_text="候选 SHA:\n")
        self.assertEqual(result.returncode, 1, combined_output(result))

    def test_mismatch_returns_three(self):
        result = run_cli([EXPECTED, "-"], stdin_text=f"候选 SHA: {OTHER}\n")
        self.assertEqual(result.returncode, 3, combined_output(result))

    def test_two_distinct_valid_values_return_four(self):
        text = f"候选 SHA: {EXPECTED}\n候选 SHA: {OTHER}\n"
        result = run_cli([EXPECTED, "-"], stdin_text=text)
        self.assertEqual(result.returncode, 4, combined_output(result))

    def test_wrong_argument_count_returns_five(self):
        result = run_cli([EXPECTED])
        self.assertEqual(result.returncode, 5, combined_output(result))

    def test_invalid_expected_sha_returns_five(self):
        result = run_cli(["abc", "-"], stdin_text=f"候选 SHA: {EXPECTED}\n")
        self.assertEqual(result.returncode, 5, combined_output(result))

    def test_missing_input_file_returns_five(self):
        missing = str(Path(tempfile.gettempdir()) / "no-such-receipt-9f3a.txt")
        result = run_cli([EXPECTED, missing])
        self.assertEqual(result.returncode, 5, combined_output(result))


class CliNoEchoTest(unittest.TestCase):
    """The tool must never echo receipt body content."""

    def assert_no_echo(self, result):
        output = combined_output(result)
        self.assertNotIn(
            SENTINEL,
            output,
            "receipt body content leaked to the terminal",
        )

    def test_success_does_not_echo(self):
        text = f"{SENTINEL}\n候选 SHA: {EXPECTED}\n{SENTINEL}\n"
        result = run_cli([EXPECTED, "-"], stdin_text=text)
        self.assertEqual(result.returncode, 0)
        self.assert_no_echo(result)

    def test_mismatch_does_not_echo_candidate(self):
        text = f"{SENTINEL}\n候选 SHA: {OTHER}\n"
        result = run_cli([EXPECTED, "-"], stdin_text=text)
        self.assertEqual(result.returncode, 3)
        self.assert_no_echo(result)
        self.assertNotIn(OTHER, combined_output(result))

    def test_invalid_format_does_not_echo_candidate(self):
        text = f"{SENTINEL}\n候选 SHA: {EXPECTED}xyz\n"
        result = run_cli([EXPECTED, "-"], stdin_text=text)
        self.assertEqual(result.returncode, 2)
        self.assert_no_echo(result)

    def test_missing_marker_does_not_echo(self):
        text = f"{SENTINEL}\nplain receipt body\n"
        result = run_cli([EXPECTED, "-"], stdin_text=text)
        self.assertEqual(result.returncode, 1)
        self.assert_no_echo(result)

    def test_conflict_does_not_echo(self):
        text = f"{SENTINEL}\n候选 SHA: {EXPECTED}\n候选 SHA: {OTHER}\n"
        result = run_cli([EXPECTED, "-"], stdin_text=text)
        self.assertEqual(result.returncode, 4)
        self.assert_no_echo(result)


if __name__ == "__main__":
    unittest.main()
