#!/usr/bin/env python3
"""Regression tests for third-party compliance generation across LF and CRLF inputs."""

import hashlib
import json
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parents[1]
SCRIPT = REPO_ROOT / "tools" / "generate_third_party_compliance.rb"
COMPONENTS_CSV = REPO_ROOT / "third_party" / "components.csv"
LICENSES_DIR = REPO_ROOT / "third_party" / "licenses"


class GenerateThirdPartyComplianceTest(unittest.TestCase):
    """Ensure SBOM namespace hashing and generated notices are invariant to CRLF line endings."""

    def _run_generator(self, components_bytes):
        temp_dir = tempfile.TemporaryDirectory()
        self.addCleanup(temp_dir.cleanup)
        root = Path(temp_dir.name)
        (root / "tools").mkdir()
        (root / "third_party").mkdir()
        shutil.copy2(SCRIPT, root / "tools" / "generate_third_party_compliance.rb")
        shutil.copytree(LICENSES_DIR, root / "third_party" / "licenses")
        (root / "third_party" / "components.csv").write_bytes(components_bytes)

        result = subprocess.run(
            ["ruby", str(root / "tools" / "generate_third_party_compliance.rb")],
            capture_output=True,
            text=True,
        )
        self.assertEqual(0, result.returncode, result.stderr)
        return root

    def test_sbom_namespace_uses_lf_normalized_hash_for_crlf_components_csv(self):
        lf_bytes = COMPONENTS_CSV.read_bytes().replace(b"\r\n", b"\n")
        crlf_bytes = lf_bytes.replace(b"\n", b"\r\n")
        expected_hash = hashlib.sha256(lf_bytes).hexdigest()
        crlf_hash = hashlib.sha256(crlf_bytes).hexdigest()
        self.assertNotEqual(expected_hash, crlf_hash)

        root = self._run_generator(crlf_bytes)
        sbom = json.loads(
            (root / "third_party" / "sbom" / "jugg-third-party.spdx.json").read_text(encoding="utf-8")
        )
        expected_namespace = (
            "https://tencentmusic.github.io/jugg/?spdx=third-party-components-" + expected_hash
        )
        self.assertEqual(expected_namespace, sbom["documentNamespace"])

    def test_lf_and_crlf_components_csv_generate_identical_compliance_artifacts(self):
        lf_bytes = COMPONENTS_CSV.read_bytes().replace(b"\r\n", b"\n")
        crlf_bytes = lf_bytes.replace(b"\n", b"\r\n")

        lf_root = self._run_generator(lf_bytes)
        crlf_root = self._run_generator(crlf_bytes)

        for rel_path in (
            "THIRD_PARTY_NOTICES.md",
            "third_party/MODIFICATIONS.md",
            "third_party/sbom/jugg-third-party.spdx.json",
        ):
            self.assertEqual(
                (lf_root / rel_path).read_bytes(),
                (crlf_root / rel_path).read_bytes(),
                "Generated artifact differed between LF and CRLF inputs: " + rel_path,
            )


if __name__ == "__main__":
    unittest.main()
