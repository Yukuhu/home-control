"""Each test writes a small repository and checks the links in it."""
import io
from contextlib import redirect_stdout
from pathlib import Path
import tempfile
import unittest

import check


class LinksTest(unittest.TestCase):

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.write("docs/guide.md", "# The guide\n\n## Logs & log levels\n")

    def write(self, name, text):
        file = self.root / name
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(text, encoding="utf-8")

    def problems(self, text, name="README.md"):
        self.write(name, text)
        return check.problems(self.root)

    def test_links_that_lead_somewhere_pass(self):
        self.assertEqual([], self.problems(
            "[guide](docs/guide.md) [logs](docs/guide.md#logs--log-levels) [folder](docs/) [here](#top)\n\n# Top\n"))

    def test_a_file_that_is_not_there_is_named_with_its_line(self):
        self.assertEqual(["README.md:3: docs/gone.md does not exist"], self.problems("one\n\n[gone](docs/gone.md)\n"))

    def test_an_anchor_without_its_heading_is_named(self):
        self.assertEqual(["README.md:1: docs/guide.md has no heading for #logs"],
                         self.problems("[logs](docs/guide.md#logs)\n"))
        self.assertEqual(["README.md:1: README.md has no heading for #gone"], self.problems("[here](#gone)\n"))

    def test_links_are_relative_to_their_own_file(self):
        self.assertEqual(["docs/dev/a.md:1: docs/dev/guide.md does not exist"],
                         self.problems("[wrong](guide.md) [right](../guide.md)\n", "docs/dev/a.md"))

    def test_a_link_out_of_the_repository_does_not_lead_anywhere(self):
        self.assertEqual(["README.md:1: ../elsewhere.md is outside the repository"],
                         self.problems("[out](../elsewhere.md)\n"))

    def test_other_sites_are_not_asked(self):
        self.assertEqual([], self.problems("[a](https://example.com/x#y) [b](mailto:a@example.com) [c](//example.com)\n"))

    def test_links_to_this_repository_on_github_are_checked_in_pages_and_forms_too(self):
        link = "https://github.com/Yukuhu/home-control/blob/main/docs/guide.md"
        self.write("src/main/resources/templates/setup.html", f'<p>\n<a href="{link}#the-guide">x</a>\n<a href="{link}#no">')
        self.write(".github/ISSUE_TEMPLATE/1-bug.yml", f"value: |\n  See [it]({link}x).\n")
        self.assertEqual([".github/ISSUE_TEMPLATE/1-bug.yml:2: docs/guide.mdx does not exist",
                          "src/main/resources/templates/setup.html:3: docs/guide.md has no heading for #no"],
                         check.problems(self.root))

    def test_code_holds_no_links_and_no_headings(self):
        self.assertEqual(["README.md:7: README.md has no heading for #comment"], self.problems(
            "`[a](gone.md)` ``[`b`](gone.md)``\n```sh\n# comment\n[c](gone.md)\n```\n\n[d](#comment)\n"))

    def test_a_link_whose_text_is_code_is_checked(self):
        self.assertEqual(["README.md:1: gone.md does not exist"], self.problems("[`code`](gone.md)\n"))

    def test_a_shorter_or_other_fence_does_not_end_a_code_block(self):
        self.assertEqual([], self.problems("````md\n```\n~~~\n[a](gone.md)\n```\n````\n"))

    def test_reference_links_are_checked(self):
        self.assertEqual(["README.md:3: gone.md does not exist"], self.problems("[a][one]\n\n[one]: gone.md\n"))

    def test_a_footnote_and_a_lone_backtick_are_plain_text(self):
        self.assertEqual(["README.md:3: gone.md does not exist"],
                         self.problems("a ` b[^1]\n\n[c](gone.md) `\n\n[^1]: words\n"))

    def test_an_anchor_is_spelled_as_github_spells_it(self):
        self.write("docs/names.md", "# What a device's status means\n## `cast` & [Mac](x) **bold** snake_case\n"
                                    "## Über → uns ##\n## Twice\n## Twice\n<a id=\"by-hand\"></a>\n")
        self.write("docs/x", "")
        self.assertEqual([], self.problems(
            "[1](docs/names.md#what-a-devices-status-means) [2](docs/names.md#cast--mac-bold-snake_case) "
            "[3](docs/names.md#über--uns) [4](docs/names.md#twice-1) [5](docs/names.md#by-hand) "
            "[6](docs/names.md#%C3%BCber--uns)\n"))

    def test_an_anchor_in_a_file_that_is_no_guide_is_left_alone(self):
        self.write("build.gradle.kts", "")
        self.assertEqual([], self.problems("[line](build.gradle.kts#L10)\n"))

    def test_the_command_fails_when_a_link_leads_nowhere(self):
        output = io.StringIO()
        with redirect_stdout(output):
            self.assertEqual(0, check.main(self.root))
            self.write("README.md", "[gone](gone.md)")
            self.assertEqual(1, check.main(self.root))
        self.assertIn("Every link in the documentation leads somewhere.", output.getvalue())
        self.assertIn("README.md:1: gone.md does not exist", output.getvalue())


if __name__ == "__main__":
    unittest.main()
