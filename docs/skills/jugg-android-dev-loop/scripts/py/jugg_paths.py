"""Global Jugg storage discovery shared by the CLI and agent hooks."""
import hashlib
import os
import sys
from pathlib import Path

_DARWIN_F_GETPATH = 50
_DARWIN_MAXPATHLEN = 1024


_global_root_override = None


def set_global_root_override(root):
    """Override global_root() in-process (e.g. from CLI --config); pass None to clear."""
    global _global_root_override
    _global_root_override = None if root is None else Path(root)


def global_root(home=None):
    if home is None:
        if _global_root_override is not None:
            return _global_root_override
        env_root = os.environ.get("JUGG_ROOT_DIR", "").strip()
        if env_root:
            return Path(os.path.expanduser(env_root))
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


def _strip_windows_extended_prefix(path):
    if path[:8].upper() == "\\\\?\\UNC\\":
        return "\\\\" + path[8:]
    if path.startswith("\\\\?\\"):
        return path[4:]
    return path


def _normalize_windows_drive(path):
    if len(path) >= 2 and path[1] == ":" and path[0].isalpha():
        return path[0].upper() + path[1:]
    return path


def _resolve_existing_darwin(path):
    import fcntl

    flags = os.O_RDONLY | getattr(os, "O_NONBLOCK", 0) | getattr(os, "O_CLOEXEC", 0)
    fd = os.open(path, flags)
    try:
        raw = fcntl.fcntl(fd, _DARWIN_F_GETPATH, b"\x00" * _DARWIN_MAXPATHLEN)
    finally:
        os.close(fd)
    resolved = os.fsdecode(raw.split(b"\x00", 1)[0])
    return resolved or path


def _resolve_existing_windows(path):
    import ctypes
    from ctypes import wintypes

    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    create_file = kernel32.CreateFileW
    create_file.argtypes = [
        wintypes.LPCWSTR,
        wintypes.DWORD,
        wintypes.DWORD,
        wintypes.LPVOID,
        wintypes.DWORD,
        wintypes.DWORD,
        wintypes.HANDLE,
    ]
    create_file.restype = wintypes.HANDLE

    get_final_path = kernel32.GetFinalPathNameByHandleW
    get_final_path.argtypes = [
        wintypes.HANDLE,
        wintypes.LPWSTR,
        wintypes.DWORD,
        wintypes.DWORD,
    ]
    get_final_path.restype = wintypes.DWORD

    close_handle = kernel32.CloseHandle
    close_handle.argtypes = [wintypes.HANDLE]
    close_handle.restype = wintypes.BOOL

    invalid_handle = ctypes.c_void_p(-1).value
    share_all = 0x00000001 | 0x00000002 | 0x00000004
    open_existing = 3
    backup_semantics = 0x02000000

    handle = create_file(path, 0, share_all, None, open_existing, backup_semantics, None)
    if handle in (None, 0, invalid_handle):
        raise OSError(ctypes.get_last_error(), "CreateFileW failed", path)
    try:
        required = get_final_path(handle, None, 0, 0)
        if required == 0:
            raise OSError(ctypes.get_last_error(), "GetFinalPathNameByHandleW failed", path)
        buf = ctypes.create_unicode_buffer(required)
        length = get_final_path(handle, buf, required, 0)
        if length == 0 or length >= required:
            raise OSError(ctypes.get_last_error(), "GetFinalPathNameByHandleW failed", path)
        return _strip_windows_extended_prefix(buf.value)
    finally:
        close_handle(handle)


def _resolve_with_existing_ancestor(path, resolve_existing):
    current = path
    tail = []
    while True:
        try:
            canonical_prefix = resolve_existing(current)
            if tail:
                return os.path.join(canonical_prefix, *reversed(tail))
            return canonical_prefix
        except OSError:
            parent, name = os.path.split(current)
            if parent == current:
                return None
            if name:
                tail.append(name)
            current = parent


def _canonical_project_path(project_dir):
    # Match Java File.canonicalPath by resolving symlinks and true on-disk casing on macOS/Windows.
    resolved = os.path.realpath(str(project_dir))
    if sys.platform == "darwin":
        canonical = _resolve_with_existing_ancestor(resolved, _resolve_existing_darwin)
        return Path(canonical if canonical is not None else resolved)
    if sys.platform == "win32":
        try:
            canonical = _resolve_with_existing_ancestor(resolved, _resolve_existing_windows)
        except (ImportError, AttributeError):
            canonical = None
        if canonical is not None:
            return Path(_normalize_windows_drive(canonical))
        try:
            fallback = str(Path(resolved).resolve())
        except (OSError, RuntimeError):
            fallback = resolved
        return Path(_normalize_windows_drive(_strip_windows_extended_prefix(fallback)))
    return Path(resolved)


def standalone_project_log_dir(project_dir, root=None):
    """Return the global standalone log directory matching JuggPathManager.standaloneCliLogDir."""
    resolved = _canonical_project_path(project_dir)
    digest = hashlib.sha256(str(resolved).encode("utf-8")).hexdigest()[:8]
    base = global_root() if root is None else Path(root)
    return base / "log" / f"{resolved.name}_{digest}" / "standlone_cli"
