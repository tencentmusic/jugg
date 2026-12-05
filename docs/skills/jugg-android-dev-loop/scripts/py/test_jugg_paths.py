import hashlib
import os
import tempfile
import unittest
from pathlib import Path
from jugg_paths import global_root, standalone_project_log_dir


class GlobalRootTest(unittest.TestCase):
    def test_locator_and_invalid_fallback(self):
        with tempfile.TemporaryDirectory() as directory:
            home = Path(directory)
            self.assertEqual(home / ".jugg", global_root(home))
            locator = home / ".juggdir"
            for text in ("invalid", "juggdir: relative", "juggdir: ", "other: /tmp", "juggdir: /a\njuggdir: /b"):
                locator.write_text(text, encoding="utf-8")
                self.assertEqual(home / ".jugg", global_root(home))
            target = home / "space 中文"
            locator.write_text("juggdir: " + str(target) + "\n", encoding="utf-8")
            self.assertEqual(target, global_root(home))
            locator.write_bytes(b"\xff")
            self.assertEqual(home / ".jugg", global_root(home))

    def test_standalone_project_log_dir_matches_canonical_project_hash(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / ".jugg"
            project = Path(directory) / "demo_app"
            project.mkdir()
            alias = Path(directory) / "demo_alias"
            alias.symlink_to(project)

            resolved = Path(os.path.realpath(str(project)))
            digest = hashlib.sha256(str(resolved).encode("utf-8")).hexdigest()[:8]
            expected = root / "log" / f"{resolved.name}_{digest}" / "standlone_cli"

            self.assertEqual(expected, standalone_project_log_dir(project, root=root))
            self.assertEqual(expected, standalone_project_log_dir(alias, root=root))


if __name__ == "__main__":
    unittest.main()
