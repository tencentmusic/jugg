import hashlib
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "scripts", "py"))

from jugg_paths import global_root, set_global_root_override, standalone_project_log_dir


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

    def test_global_root_prefers_override_and_env_ahead_of_juggdir(self):
        with tempfile.TemporaryDirectory() as directory:
            home = Path(directory) / "home"
            home.mkdir()
            juggdir_target = Path(directory) / "from-juggdir"
            env_target = Path(directory) / "from-env"
            override_target = Path(directory) / "from-override"
            (home / ".juggdir").write_text(f"juggdir: {juggdir_target}\n", encoding="utf-8")

            try:
                with patch.object(Path, "home", return_value=home), \
                     patch.dict(os.environ, {"JUGG_ROOT_DIR": str(env_target)}, clear=False):
                    self.assertEqual(env_target, global_root())
                    set_global_root_override(override_target)
                    self.assertEqual(override_target, global_root())
                    set_global_root_override(None)
                    self.assertEqual(env_target, global_root())
                with patch.object(Path, "home", return_value=home), \
                     patch.dict(os.environ, {"JUGG_ROOT_DIR": "   "}, clear=False):
                    self.assertEqual(juggdir_target, global_root())
            finally:
                set_global_root_override(None)

    def test_standalone_project_log_dir_matches_canonical_project_hash(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / ".jugg"
            project = Path(directory) / "demo_app"
            project.mkdir()

            resolved = project.resolve()
            digest = hashlib.sha256(str(resolved).encode("utf-8")).hexdigest()[:8]
            expected = root / "log" / f"{resolved.name}_{digest}" / "standlone_cli"

            self.assertEqual(expected, standalone_project_log_dir(project, root=root))

    def test_standalone_project_log_dir_follows_symlink(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / ".jugg"
            project = Path(directory) / "demo_app"
            project.mkdir()
            alias = Path(directory) / "demo_alias"
            try:
                alias.symlink_to(project)
            except OSError as exc:
                self.skipTest(f"symlink creation unavailable: {exc}")

            self.assertEqual(
                standalone_project_log_dir(project, root=root),
                standalone_project_log_dir(alias, root=root),
            )

    def test_standalone_project_log_dir_resolves_true_case_on_case_insensitive_fs(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / ".jugg"
            project = Path(directory) / "CaseTestApp" / "SubProject"
            project.mkdir(parents=True)
            wrong_case = str(project).lower()
            if not (os.path.exists(wrong_case) and os.path.samefile(project, wrong_case)):
                self.skipTest("filesystem is case-sensitive")

            expected_true_dir = standalone_project_log_dir(project, root=root)
            resolved = project.resolve()
            expected_digest = hashlib.sha256(str(resolved).encode("utf-8")).hexdigest()[:8]
            expected = root / "log" / f"SubProject_{expected_digest}" / "standlone_cli"

            self.assertEqual(expected, expected_true_dir)
            self.assertEqual(expected, standalone_project_log_dir(wrong_case, root=root))

            wrong_case_leaf = os.path.join(wrong_case, "MissingLeaf", "Nested")
            expected_leaf_path = resolved / "MissingLeaf" / "Nested"
            leaf_digest = hashlib.sha256(str(expected_leaf_path).encode("utf-8")).hexdigest()[:8]
            expected_leaf = root / "log" / f"Nested_{leaf_digest}" / "standlone_cli"
            self.assertEqual(expected_leaf, standalone_project_log_dir(wrong_case_leaf, root=root))

            alias = Path(directory) / "CaseAlias"
            try:
                alias.symlink_to(project)
            except OSError:
                alias = None
            if alias is not None:
                self.assertEqual(expected, standalone_project_log_dir(str(alias).lower(), root=root))


if __name__ == "__main__":
    unittest.main()
