"""Global Jugg storage discovery shared by the CLI and agent hooks."""
import hashlib
import os
from pathlib import Path


def global_root(home=None):
    home = Path.home() if home is None else Path(home)
    try:
        text = (home / ".juggdir").read_text(encoding="utf-8").strip()
        key, separator, value = text.partition(":")
        if key.strip() != "juggdir" or not separator or "\n" in text or "\r" in text or "\x00" in text:
            raise ValueError("Invalid Jugg directory locator")
        path = Path(value.strip())
        if not value.strip() or not path.is_absolute():
            raise ValueError("Jugg directory must be absolute")
        return path
    except (OSError, UnicodeError, ValueError):
        return home / ".jugg"


def standalone_project_log_dir(project_dir, root=None):
    """Return the global standalone log directory matching JuggPathManager.standaloneCliLogDir."""
    resolved = Path(os.path.realpath(str(project_dir)))
    digest = hashlib.sha256(str(resolved).encode("utf-8")).hexdigest()[:8]
    base = global_root() if root is None else Path(root)
    return base / "log" / f"{resolved.name}_{digest}" / "standlone_cli"
