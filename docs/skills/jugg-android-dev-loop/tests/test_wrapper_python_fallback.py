import os
import shlex
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

WRAPPER_PATH = Path(__file__).resolve().parent.parent / "scripts" / "jugg"
REAL_PYTHON = Path(sys.executable).resolve()


def _write_executable(path: Path, content: str) -> None:
    path.write_text(content, encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


def _prepare_minimal_posix_bin(bin_dir: Path) -> None:
    """Populate a controlled PATH directory with only POSIX utilities needed by scripts/jugg."""
    for tool in ("bash", "dirname", "readlink", "env"):
        resolved = shutil.which(tool)
        if not resolved:
            raise RuntimeError(f"Required POSIX utility not found on host: {tool}")
        (bin_dir / tool).symlink_to(resolved)


def _write_versioned_python_shim(
    shim_path: Path,
    spoof_dir: Path,
    version_tuple: tuple,
    *,
    probed_marker: Path = None,
    executed_marker: Path = None,
    refuse_non_probe: bool = True,
) -> None:
    """Create a Python shim that genuinely evaluates wrapper `-c` probes under a spoofed sys.version_info."""
    spoof_dir.mkdir(parents=True, exist_ok=True)
    major, minor, micro = version_tuple
    (spoof_dir / "sitecustomize.py").write_text(
        "import collections\n"
        "import sys\n"
        "_VersionInfo = collections.namedtuple('version_info', 'major minor micro releaselevel serial')\n"
        f"sys.version_info = _VersionInfo({major}, {minor}, {micro}, 'final', 0)\n",
        encoding="utf-8",
    )

    real_python = shlex.quote(str(REAL_PYTHON))
    spoof_path = shlex.quote(str(spoof_dir))
    lines = ["#!/bin/sh"]
    if probed_marker is not None:
        lines.append(f'echo "probed:$*" >> {shlex.quote(str(probed_marker))}')
    lines.extend([
        'if [ "$1" = "--version" ] || [ "$1" = "-V" ]; then',
        f'  echo "Python {major}.{minor}.{micro}"',
        "  exit 0",
        "fi",
        'if [ "$1" = "-c" ]; then',
        f'  PYTHONPATH={spoof_path}"${{PYTHONPATH:+:$PYTHONPATH}}" exec {real_python} "$@"',
        "fi",
    ])
    if executed_marker is not None:
        lines.append(f'echo "executed:$*" >> {shlex.quote(str(executed_marker))}')
    if refuse_non_probe:
        lines.extend([
            f'echo "python {major}.{minor}.{micro} should never execute jugg.py" >&2',
            "exit 99",
        ])
    else:
        lines.append(f'exec {real_python} "$@"')
    _write_executable(shim_path, "\n".join(lines) + "\n")


@unittest.skipIf(os.name == "nt", "POSIX shell wrapper test requires bash/readlink")
class WrapperPythonFallbackTest(unittest.TestCase):
    def setUp(self):
        self.assertGreaterEqual(sys.version_info[:2], (3, 7), "Test runner requires Python 3.7+")
        self.assertTrue(WRAPPER_PATH.is_file(), f"Wrapper script not found: {WRAPPER_PATH}")

    def _run_wrapper(self, bin_dir: Path, wrapper: Path = WRAPPER_PATH, args=None) -> subprocess.CompletedProcess:
        cmd = [str(wrapper)] + list(args if args is not None else ["--help"])
        env = {
            "PATH": str(bin_dir),
            "HOME": str(bin_dir.parent),
            "LANG": os.environ.get("LANG", "C.UTF-8"),
        }
        return subprocess.run(
            cmd,
            env=env,
            capture_output=True,
            text=True,
            timeout=15,
        )

    def test_skips_too_old_python3_and_falls_back_to_python(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            bin_dir = root / "bin"
            bin_dir.mkdir()
            _prepare_minimal_posix_bin(bin_dir)

            probed_marker = root / "old_python3_probed"
            executed_marker = root / "old_python3_executed"
            # Evaluate the wrapper's actual `-c` check with sys.version_info spoofed to 3.6.9.
            _write_versioned_python_shim(
                bin_dir / "python3",
                root / "spoof_369",
                (3, 6, 9),
                probed_marker=probed_marker,
                executed_marker=executed_marker,
                refuse_non_probe=True,
            )
            (bin_dir / "python").symlink_to(REAL_PYTHON)

            result = self._run_wrapper(bin_dir, args=["--help"])

            self.assertEqual(0, result.returncode, f"stderr={result.stderr!r}\nstdout={result.stdout!r}")
            self.assertIn("Usage: jugg", result.stdout + result.stderr)
            self.assertTrue(probed_marker.is_file(), "Expected wrapper to probe python3 first")
            self.assertFalse(executed_marker.exists(), "Wrapper must not execute jugg.py with old python3")

    def test_accepts_python_3_7_0_boundary_without_falling_back(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            bin_dir = root / "bin"
            bin_dir.mkdir()
            _prepare_minimal_posix_bin(bin_dir)

            probed_marker = root / "py370_probed"
            executed_marker = root / "py370_executed"
            fallback_marker = root / "fallback_python_used"
            # Boundary check: sys.version_info == (3, 7, 0) must pass `< (3, 7)` and be selected directly.
            _write_versioned_python_shim(
                bin_dir / "python3",
                root / "spoof_370",
                (3, 7, 0),
                probed_marker=probed_marker,
                executed_marker=executed_marker,
                refuse_non_probe=False,
            )
            _write_executable(
                bin_dir / "python",
                "#!/bin/sh\n"
                f'echo "fallback:$*" >> {shlex.quote(str(fallback_marker))}\n'
                'echo "fallback python should not be used for Python 3.7.0" >&2\n'
                "exit 98\n",
            )

            result = self._run_wrapper(bin_dir, args=["--help"])

            self.assertEqual(0, result.returncode, f"stderr={result.stderr!r}\nstdout={result.stdout!r}")
            self.assertIn("Usage: jugg", result.stdout + result.stderr)
            self.assertTrue(probed_marker.is_file(), "Expected wrapper to probe python3")
            self.assertTrue(executed_marker.is_file(), "Expected wrapper to execute jugg.py using Python 3.7.0 python3")
            self.assertFalse(fallback_marker.exists(), "Wrapper must not fall back to python when python3 is 3.7.0")

    def test_falls_back_to_python_when_python3_is_broken(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            bin_dir = root / "bin"
            bin_dir.mkdir()
            _prepare_minimal_posix_bin(bin_dir)

            executed_marker = root / "broken_python3_executed"
            _write_executable(
                bin_dir / "python3",
                "#!/bin/sh\n"
                'if [ "$1" != "-c" ]; then\n'
                f'  echo "unexpected:$*" >> {shlex.quote(str(executed_marker))}\n'
                "fi\n"
                'echo "python3: corrupted binary" >&2\n'
                "exit 126\n",
            )
            (bin_dir / "python").symlink_to(REAL_PYTHON)

            result = self._run_wrapper(bin_dir, args=["--help"])

            self.assertEqual(0, result.returncode, f"stderr={result.stderr!r}\nstdout={result.stdout!r}")
            self.assertIn("Usage: jugg", result.stdout + result.stderr)
            self.assertNotIn("corrupted binary", result.stderr)
            self.assertFalse(executed_marker.exists(), "Wrapper must not invoke jugg.py with broken python3")

    def test_fails_nonzero_with_clear_stderr_when_all_pythons_are_too_old(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            bin_dir = root / "bin"
            bin_dir.mkdir()
            _prepare_minimal_posix_bin(bin_dir)

            spoof_369 = root / "spoof_369"
            _write_versioned_python_shim(
                bin_dir / "python3",
                spoof_369,
                (3, 6, 9),
                refuse_non_probe=True,
            )
            _write_versioned_python_shim(
                bin_dir / "python",
                spoof_369,
                (3, 6, 9),
                refuse_non_probe=True,
            )

            result = self._run_wrapper(bin_dir, args=["--help"])

            self.assertEqual(127, result.returncode)
            self.assertEqual("", result.stdout)
            self.assertIn("Python 3.7+", result.stderr)

    def test_fails_nonzero_with_clear_stderr_when_no_python_exists_in_path(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            bin_dir = root / "bin"
            bin_dir.mkdir()
            _prepare_minimal_posix_bin(bin_dir)

            result = self._run_wrapper(bin_dir, args=["--help"])

            self.assertEqual(127, result.returncode)
            self.assertEqual("", result.stdout)
            self.assertIn("Python 3.7+", result.stderr)

    def test_resolves_script_dir_through_symlink_and_prefers_valid_python3(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            bin_dir = root / "bin"
            bin_dir.mkdir()
            _prepare_minimal_posix_bin(bin_dir)

            (bin_dir / "python3").symlink_to(REAL_PYTHON)
            _write_executable(
                bin_dir / "python",
                "#!/bin/sh\n"
                'echo "fallback python should not be used" >&2\n'
                "exit 98\n",
            )
            symlinked_wrapper = root / "jugg-link"
            symlinked_wrapper.symlink_to(WRAPPER_PATH)

            result = self._run_wrapper(bin_dir, wrapper=symlinked_wrapper, args=["--help"])

            self.assertEqual(0, result.returncode, f"stderr={result.stderr!r}\nstdout={result.stdout!r}")
            self.assertIn("Usage: jugg", result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
