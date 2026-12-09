"""cmd_run_config — manage project-level Jugg run configurations (including remote compile)."""
from __future__ import annotations

import getpass
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import jugglib

_ACTIONS = ("list", "get", "fields", "select", "create", "set", "delete")

_COPY_CONFIG_KEY_MAP = {
    "user": "remoteSshUser",
    "password": "remoteSshPassword",
    "ip": "remoteSshIp",
    "port": "remoteSshPort",
}

_COPY_CONFIG_IGNORED_KEYS = frozenset(("ssh_login_cmd",))

_PASSWORD_ERROR_HINT = (
    "Plaintext remoteSshPassword is not allowed in CLI arguments. "
    "Use --ssh-key <path>, --password-env <ENV_VAR>, --password-stdin, "
    "--password-prompt, --file <json>, or --unset remoteSshPassword."
)


def _usage_error(message: str = "") -> None:
    if message:
        print(f"jugg run-config: {message}", file=sys.stderr)
    print(
        "Usage: jugg run-config [list]\n"
        "       jugg run-config get [--target <name|uuid>]\n"
        "       jugg run-config fields\n"
        "       jugg run-config select <name|uuid>\n"
        "       jugg run-config create <name> [--from <name|uuid>] [--select] "
        "[--set key=value]... [--json <json>] [--file <path|->] [--save-as-default] [credential-option]\n"
        "       jugg run-config set <key> <value> [--target <name|uuid>] [--save-as-default]\n"
        "       jugg run-config set [--target <name|uuid>] [--set key=value]... [--unset <key>]... "
        "[--json <json>] [--file <path|->] [--reset-remote] [--from-default-remote] "
        "[--save-as-default] [credential-option]\n"
        "       jugg run-config delete <name|uuid>",
        file=sys.stderr,
    )
    sys.exit(2)


def _split_opt(arg: str) -> tuple[str, str | None]:
    if arg.startswith("--") and "=" in arg:
        idx = arg.index("=")
        return arg[:idx], arg[idx + 1:]
    return arg, None


def _take_value(args: list[str], index: int, inline_val: str | None, flag: str) -> tuple[str, int]:
    if inline_val is not None:
        return inline_val, index + 1
    if index + 1 >= len(args):
        _usage_error(f"{flag} requires a value")
    return args[index + 1], index + 2


def _parse_bool_flag(inline_val: str | None, flag: str) -> bool:
    if inline_val is None:
        return True
    lowered = inline_val.lower()
    if lowered == "true":
        return True
    if lowered == "false":
        return False
    _usage_error(f"{flag} must be true or false")
    return False


def _load_json_object(raw: str, source_label: str, allow_copy_config: bool) -> dict:
    try:
        parsed = json.loads(raw)
    except ValueError as exc:
        _usage_error(f"invalid JSON in {source_label}: {exc}")
    if not isinstance(parsed, dict):
        _usage_error(f"{source_label} must contain a JSON object")
    normalized = {}
    for key, value in parsed.items():
        if not isinstance(key, str):
            _usage_error(f"{source_label} keys must be strings")
        if allow_copy_config and key in _COPY_CONFIG_IGNORED_KEYS:
            continue
        mapped_key = _COPY_CONFIG_KEY_MAP.get(key, key) if allow_copy_config else key
        if mapped_key == "remoteSshPort" and isinstance(value, str) and value.strip().isdigit():
            normalized[mapped_key] = int(value.strip())
        else:
            normalized[mapped_key] = value
    return normalized


def _reject_cli_plaintext_password(key: str, value: object) -> None:
    if key == "remoteSshPassword" and isinstance(value, str) and value != "":
        _usage_error(_PASSWORD_ERROR_HINT)


def _read_password_from_env(var_name: str) -> str:
    name = var_name.strip()
    if not name:
        _usage_error("--password-env requires an environment variable name")
    if name not in os.environ:
        print(
            f"jugg run-config: environment variable '{name}' is not set. "
            f"Set it locally first (for example: export {name}='...') and retry.",
            file=sys.stderr,
        )
        sys.exit(2)
    return os.environ[name]


def _read_password_from_stdin() -> str:
    line = sys.stdin.readline()
    return line.rstrip("\r\n")


def _read_password_from_prompt() -> str:
    if not sys.stdin.isatty():
        print(
            "jugg run-config: --password-prompt requires an interactive terminal (TTY). "
            "Use --password-env <ENV_VAR>, --password-stdin, or --ssh-key <path> in non-interactive shells.",
            file=sys.stderr,
        )
        sys.exit(2)
    return getpass.getpass("Remote SSH password: ")


def _parse_set_pair(raw: str) -> tuple[str, str]:
    if "=" not in raw:
        _usage_error(f"--set expects key=value, got '{raw}'")
    idx = raw.index("=")
    key = raw[:idx].strip()
    value = raw[idx + 1:]
    if not key:
        _usage_error(f"--set expects non-empty key in '{raw}'")
    _reject_cli_plaintext_password(key, value)
    return key, value


def build_params(args: list[str]) -> dict:
    if not args:
        return {"action": "list"}

    action = args[0]
    if action not in _ACTIONS:
        _usage_error(f"unknown action '{action}'")
    rest = args[1:]

    if action in ("list", "fields"):
        if rest:
            _usage_error(f"{action} does not accept extra arguments")
        return {"action": action}

    if action in ("select", "delete"):
        if len(rest) != 1 or rest[0].startswith("--"):
            _usage_error(f"{action} requires exactly one <name|uuid> argument")
        return {"action": action, "target": rest[0]}

    if action == "get":
        target = None
        i = 0
        while i < len(rest):
            opt, inline_val = _split_opt(rest[i])
            if opt == "--target":
                target, i = _take_value(rest, i, inline_val, "--target")
            else:
                _usage_error(f"unknown argument '{rest[i]}' for get")
        params: dict = {"action": "get"}
        if target is not None:
            params["target"] = target
        return params

    return _build_mutation_params(action, rest)


def _build_mutation_params(action: str, rest: list[str]) -> dict:
    positionals: list[str] = []
    target: str | None = None
    from_target: str | None = None
    select_flag: bool | None = None
    reset_remote = False
    from_default_remote = False
    save_as_default = False
    unset_keys: list[str] = []
    set_pairs: list[tuple[str, str]] = []
    json_raw: str | None = None
    file_path: str | None = None
    ssh_key: str | None = None
    password_env: str | None = None
    password_stdin = False
    password_prompt = False

    i = 0
    while i < len(rest):
        arg = rest[i]
        if not arg.startswith("--"):
            positionals.append(arg)
            i += 1
            continue

        opt, inline_val = _split_opt(arg)
        if opt == "--target":
            if action != "set":
                _usage_error("--target is only valid for get and set")
            target, i = _take_value(rest, i, inline_val, opt)
        elif opt == "--from":
            if action != "create":
                _usage_error("--from is only valid for create")
            from_target, i = _take_value(rest, i, inline_val, opt)
        elif opt == "--select":
            if action != "create":
                _usage_error("--select is only valid for create")
            select_flag = _parse_bool_flag(inline_val, opt)
            i += 1
        elif opt == "--set":
            raw_pair, i = _take_value(rest, i, inline_val, opt)
            set_pairs.append(_parse_set_pair(raw_pair))
        elif opt == "--unset":
            if action != "set":
                _usage_error("--unset is only valid for set")
            key, i = _take_value(rest, i, inline_val, opt)
            if not key.strip():
                _usage_error("--unset requires a non-empty field name")
            unset_keys.append(key.strip())
        elif opt == "--json":
            json_raw, i = _take_value(rest, i, inline_val, opt)
        elif opt == "--file":
            file_path, i = _take_value(rest, i, inline_val, opt)
        elif opt in ("--reset-remote", "--resetRemote"):
            if action != "set":
                _usage_error("--reset-remote is only valid for set")
            reset_remote = _parse_bool_flag(inline_val, opt)
            i += 1
        elif opt in ("--from-default-remote", "--fromDefaultRemote"):
            if action != "set":
                _usage_error("--from-default-remote is only valid for set")
            from_default_remote = _parse_bool_flag(inline_val, opt)
            i += 1
        elif opt in ("--save-as-default", "--saveAsDefault"):
            save_as_default = _parse_bool_flag(inline_val, opt)
            i += 1
        elif opt in ("--ssh-key", "--sshKey"):
            ssh_key, i = _take_value(rest, i, inline_val, opt)
            if not ssh_key.strip():
                _usage_error("--ssh-key requires a non-empty key file path")
        elif opt in ("--password-env", "--passwordEnv"):
            password_env, i = _take_value(rest, i, inline_val, opt)
        elif opt in ("--password-stdin", "--passwordStdin"):
            password_stdin = _parse_bool_flag(inline_val, opt)
            i += 1
        elif opt in ("--password-prompt", "--passwordPrompt"):
            password_prompt = _parse_bool_flag(inline_val, opt)
            i += 1
        else:
            _usage_error(f"unknown option '{arg}' for {action}")

    credential_sources = sum(
        1
        for flag in (
            ssh_key is not None,
            password_env is not None,
            password_stdin,
            password_prompt,
        )
        if flag
    )
    if credential_sources > 1:
        _usage_error(
            "choose at most one credential option: "
            "--ssh-key, --password-env, --password-stdin, or --password-prompt"
        )
    if password_stdin and file_path == "-":
        _usage_error("--password-stdin cannot be combined with --file -")

    # Validate positional arguments and option conflicts before touching files, stdin, or TTY prompts.
    has_batch_flags = bool(
        set_pairs
        or unset_keys
        or json_raw is not None
        or file_path is not None
        or reset_remote
        or from_default_remote
        or credential_sources > 0
    )
    single_pair: tuple[str, str] | None = None
    if action == "create":
        if len(positionals) != 1 or not positionals[0].strip():
            _usage_error("create requires exactly one <name> positional argument")
    else:
        if len(positionals) == 2:
            if has_batch_flags:
                _usage_error(
                    "single-field 'set <key> <value>' cannot be combined with "
                    "--set, --unset, --json, --file, --reset-remote, --from-default-remote, or credential options"
                )
            key, value = positionals[0], positionals[1]
            if "=" in key or not key.strip():
                _usage_error(
                    "single-field syntax is 'set <key> <value>'; use '--set key=value' for multi-field updates"
                )
            _reject_cli_plaintext_password(key, value)
            single_pair = (key, value)
        elif len(positionals) != 0:
            _usage_error(
                "expected 'set <key> <value>' or explicit options (--set key=value, --unset, --json, --file)"
            )
        if not has_batch_flags and single_pair is None and not save_as_default:
            _usage_error(
                "set requires '<key> <value>' or at least one of "
                "--set, --unset, --json, --file, --reset-remote, --from-default-remote, --save-as-default"
            )

    config: dict = {}
    if file_path is not None:
        try:
            if file_path == "-":
                raw_file = sys.stdin.read()
            else:
                with open(file_path, "r", encoding="utf-8") as fh:
                    raw_file = fh.read()
        except OSError as exc:
            print(f"jugg run-config: failed to read --file '{file_path}': {exc}", file=sys.stderr)
            sys.exit(2)
        config.update(_load_json_object(raw_file, f"--file {file_path}", allow_copy_config=True))

    if json_raw is not None:
        json_obj = _load_json_object(json_raw, "--json", allow_copy_config=False)
        for key, value in json_obj.items():
            _reject_cli_plaintext_password(key, value)
        config.update(json_obj)

    for key, value in set_pairs:
        config[key] = value

    if single_pair is not None:
        config[single_pair[0]] = single_pair[1]

    if ssh_key is not None:
        config["remoteSshPassword"] = ssh_key
    elif password_env is not None:
        config["remoteSshPassword"] = _read_password_from_env(password_env)
    elif password_stdin:
        config["remoteSshPassword"] = _read_password_from_stdin()
    elif password_prompt:
        config["remoteSshPassword"] = _read_password_from_prompt()

    params: dict = {"action": action}
    if action == "create":
        params["name"] = positionals[0]
        if from_target is not None:
            params["from"] = from_target
        if select_flag is not None:
            params["select"] = select_flag
        if config:
            params["config"] = config
        if save_as_default:
            params["saveAsDefault"] = True
        return params

    if target is not None:
        params["target"] = target
    if config:
        params["config"] = config
    if unset_keys:
        params["unset"] = unset_keys
    if reset_remote:
        params["resetRemote"] = True
    if from_default_remote:
        params["fromDefaultRemote"] = True
    if save_as_default:
        params["saveAsDefault"] = True
    return params


def _print_plain(action: str, data: dict) -> None:
    if action == "list":
        items = data.get("items", [])
        if not items:
            print("(no run configurations)")
            return
        for item in items:
            marker = "*" if item.get("isCurrent") else " "
            mode = "remote" if item.get("isRemoteCompile") else "local"
            remote = f" ({item['remoteTarget']})" if item.get("remoteTarget") else ""
            print(
                f"{marker} {item.get('name', '')} [{item.get('id', '')}] "
                f"target={item.get('buildTarget', 'APP')} mode={mode}{remote} "
                f"cmd={item.get('compileCommand', '')}"
            )
        return
    if action == "fields":
        for field in data.get("fields", []):
            sensitive_tag = " [sensitive]" if field.get("sensitive") else ""
            print(
                f"{field['key']} ({field['group']}, {field['type']}, "
                f"default={json.dumps(field['defaultValue'], ensure_ascii=False)}){sensitive_tag} "
                f"— {field['description']}"
            )
        return
    print(json.dumps(data, ensure_ascii=False, indent=2))


def cmd_run_config(args: list[str]) -> None:
    params = build_params(args)
    project_dir = jugglib.resolve_project_dir()
    port = jugglib.resolve_port()
    request_params = {"projectDir": project_dir}
    request_params.update(params)

    structured = jugglib.extract_structured(jugglib.raw_call(port, "run-config", request_params))
    if jugglib.json_mode:
        print(json.dumps(structured, ensure_ascii=False))
        if structured.get("status") != "OK":
            sys.exit(1)
        return

    if structured.get("status") == "OK":
        _print_plain(params["action"], structured.get("data", {}))
        return

    data = structured.get("data", {})
    msg = structured.get("message", "run-config request failed.")
    if isinstance(data, dict) and data.get("fieldPath"):
        print(f"{msg} (field: {data['fieldPath']})", file=sys.stderr)
    else:
        print(msg, file=sys.stderr)
    sys.exit(1)
