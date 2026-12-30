"""Transactional adapter for the existing, local Astrogate passwd-file installation."""
from __future__ import annotations

import base64
from contextlib import contextmanager
from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import tempfile
import time

from .errors import AgentError
from .schema import CONSOLE_DOMAIN as DOMAIN, email, validate_change

TABLES = ("vmailbox", "virtual", "sender_login")
LITERAL_TRANSPORT = "lmtp:unix:private/dovecot-lmtp-literal"
QUOTA = re.compile(r"(?<!\S)userdb_quota_rule=\*:storage=([1-9][0-9]{0,12})([BKMGT])(?=\s|$)")
ENV = {"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "LANG": "C"}


def _invalid():
    raise AgentError("ACCOUNT_STATE_INVALID", 503)


def _pairs(pairs):
    data = {}
    for key, value in pairs:
        if key in data:
            _invalid()
        data[key] = value
    return data


def _home(address):
    return f"/var/vmail/{DOMAIN}/{address.split('@')[0]}"


def _fields(address, user):
    """Keep unknown passwd-file fields verbatim. Never include them in an RPC response."""
    line = user["line"]
    if not isinstance(line, str) or any(c in line for c in "\0\r\n"):
        _invalid()
    parts = line.split(":", 7)
    if (len(parts) != 8 or parts[0] != address or not parts[1] or
            parts[5] != _home(address) or parts[7].count("userdb_quota_rule=") != 1):
        _invalid()
    match = QUOTA.search(parts[7])
    if not match:
        _invalid()
    return parts, match


def _quota_rule(value):
    for suffix, power in (("G", 30), ("M", 20), ("K", 10), ("B", 0)):
        if value % (1 << power) == 0:
            return f"userdb_quota_rule=*:storage={value >> power}{suffix}"


def _public(address, user):
    _, match = _fields(address, user)
    quota = int(match[1]) << (10 * "BKMGT".index(match[2]))
    if not 1048576 <= quota <= 1099511627776:
        _invalid()
    state = "deleted" if user.get("deleted") else "active" if user["active"] else "disabled"
    return {"address": address, "state": state, "quotaBytes": quota}


def _parse(raw):
    try:
        state = json.loads(raw, object_pairs_hook=_pairs)
        users, aliases = state["users"], state["aliases"]
        if not isinstance(users, dict) or not isinstance(aliases, dict):
            _invalid()
        for address, user in users.items():
            email(address, {DOMAIN})
            if (not isinstance(user, dict) or type(user["active"]) is not bool or
                    type(user.get("deleted", False)) is not bool or
                    user.get("deleted") and user["active"]):
                _invalid()
            _public(address, user)
        for alias, target in aliases.items():
            email(alias, {DOMAIN})
            if alias in users or target not in users:
                _invalid()
        return state
    except (ValueError, KeyError, TypeError, AgentError):
        raise AgentError("ACCOUNT_STATE_INVALID", 503) from None


def _table(raw):
    data = {}
    for line in raw.decode().splitlines():
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        fields = line.split()
        if len(fields) != 2 or fields[0] in data:
            raise AgentError("ACCOUNT_MAPPING_MISMATCH", 503)
        data[fields[0]] = fields[1]
    return data


def _render(state):
    active = {a: u for a, u in state["users"].items() if u["active"] and not u.get("deleted")}
    aliases = {a: b for a, b in state["aliases"].items() if b in active}
    maps = {
        "vmailbox": {a: f"{DOMAIN}/{a.split('@')[0]}/" for a in active},
        "virtual": aliases,
        "sender_login": {**{a: a for a in active}, **aliases},
    }
    return {
        "users": "".join(u["line"] + "\n" for u in active.values()).encode(),
        **{name: "".join(f"{a} {b}\n" for a, b in table.items()).encode() for name, table in maps.items()},
    }


@dataclass(frozen=True)
class _File:
    data: bytes
    uid: int
    gid: int
    mode: int


def _read(path):
    st = path.lstat()
    if not stat.S_ISREG(st.st_mode) or st.st_nlink != 1:
        _invalid()
    return _File(path.read_bytes(), st.st_uid, st.st_gid, stat.S_IMODE(st.st_mode))


def _sync_dir(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def _metadata(fd, original):
    os.fchown(fd, original.uid, original.gid)
    os.fchmod(fd, original.mode)


def _stage(path, data, original=None):
    fd, name = tempfile.mkstemp(prefix=".console-", dir=path.parent)
    temp = Path(name)
    try:
        with os.fdopen(fd, "wb") as stream:
            stream.write(data)
            stream.flush()
            if original is not None:
                _metadata(stream.fileno(), original)
            os.fsync(stream.fileno())
        return temp
    except BaseException:
        temp.unlink(missing_ok=True)
        raise


def _replace(path, data, original=None):
    temp = _stage(path, data, original)
    try:
        os.replace(temp, path)
        _sync_dir(path.parent)
    finally:
        temp.unlink(missing_ok=True)


def _run(*argv):
    return subprocess.run(
        argv, env=ENV, check=True, timeout=8, stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
    ).stdout


def _vmail_ids():
    import pwd
    account = pwd.getpwnam("vmail")
    return account.pw_uid, account.pw_gid


class AccountStore:
    def __init__(self, root=Path("/")):
        self.root = root
        self.base = root / "etc/astrogate-mail"
        self.lock_file = root / "run/astrogate-mail-admin.lock"
        self.journal = self.base / ".console-rollback"
        self.literal = root / "etc/postfix/astrogate_literal"
        self.paths = {
            "accounts.json": self.base / "accounts.json",
            "users": root / "etc/dovecot/users",
            **{name + ext: root / "etc/postfix" / (name + ext)
               for name in TABLES for ext in ("", ".db")},
        }

    @contextmanager
    def _lock(self, write):
        import fcntl
        if os.geteuid() != 0:
            raise AgentError("ACCOUNT_STATE_INVALID", 503)
        fd = os.open(self.lock_file, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
        try:
            deadline = time.monotonic() + 5
            while True:
                try:
                    fcntl.flock(fd, (fcntl.LOCK_EX if write else fcntl.LOCK_SH) | fcntl.LOCK_NB)
                    break
                except BlockingIOError:
                    if time.monotonic() >= deadline:
                        raise AgentError("ACCOUNT_STORE_BUSY", 503) from None
                    time.sleep(0.05)
            yield
        finally:
            os.close(fd)

    def list_accounts(self):
        try:
            with self._lock(False):
                if self.journal.exists():
                    raise AgentError("ROLLBACK_FAILED", 503)
                state = _parse(_read(self.paths["accounts.json"]).data)
                return {"items": [_public(a, u) for a, u in state["users"].items()]}
        except AgentError:
            raise
        except Exception:
            raise AgentError("ACCOUNT_STATE_INVALID", 503) from None

    def _plan(self, state, action, items):
        users, aliases = state["users"], state["aliases"]
        targets = set(aliases.values())
        literal = _table(_read(self.literal).data) if any("+" in i["address"] for i in items) else {}
        for item in items:
            address = item["address"]
            if "+" in address and literal.get(address) != LITERAL_TRANSPORT:
                raise AgentError("PLUS_ADDRESS_UNMAPPED", 409)
            if action == "create":
                if address in users or address in aliases:
                    raise AgentError("ADDRESS_EXISTS", 409)
                home = self.root / _home(address).lstrip("/")
                # A dangling symlink is also an occupied name. Do not create a Maildir.
                try:
                    home.lstat()
                except FileNotFoundError:
                    pass
                else:
                    raise AgentError("MAILDIR_EXISTS", 409)
                uid, gid = _vmail_ids()
                line = f"{address}:{item['passwordHash']}:{uid}:{gid}::{_home(address)}::{_quota_rule(item['quotaBytes'])}"
                users[address] = {"active": True, "line": line}
                continue

            user = users.get(address)
            if not user:
                raise AgentError("MAILBOX_NOT_FOUND", 404)
            if bool(user.get("deleted")) != (action == "restore"):
                raise AgentError("INVALID_MAILBOX_STATE", 409)
            if action in {"disable", "delete"} and address in targets:
                raise AgentError("ALIAS_IN_USE", 409)
            if action == "delete":
                user.update(active=False, deleted=True)
            elif action == "restore":
                user.pop("deleted")
                user["active"] = False
            elif action in {"enable", "disable"}:
                user["active"] = action == "enable"
            else:
                parts, match = _fields(address, user)
                if action == "password":
                    parts[1] = item["passwordHash"]
                else:
                    parts[7] = parts[7][:match.start()] + _quota_rule(item["quotaBytes"]) + parts[7][match.end():]
                user["line"] = ":".join(parts)
        return [_public(i["address"], users[i["address"]]) for i in items]

    def _verify(self, rendered):
        # Validate every key, including unrelated accounts and the absence of removed keys.
        expected = rendered["users"].splitlines()
        actual = _read(self.paths["users"]).data.splitlines()
        if sorted(expected) != sorted(actual):
            raise AgentError("ACCOUNT_MAPPING_MISMATCH", 503)
        for name in TABLES:
            path = self.paths[name]
            expected_map = _table(rendered[name])
            if (_table(_read(path).data) != expected_map or
                    _table(_run("postmap", "-s", "hash:" + str(path))) != expected_map):
                raise AgentError("ACCOUNT_MAPPING_MISMATCH", 503)

    def _compile(self, name, data):
        source = _stage(self.paths[name], data)
        binary = Path(str(source) + ".db")
        try:
            _run("postmap", "hash:" + str(source))
            if _table(_run("postmap", "-s", "hash:" + str(source))) != _table(data):
                raise AgentError("ACCOUNT_MAPPING_MISMATCH", 503)
            return _read(binary).data
        finally:
            binary.unlink(missing_ok=True)
            source.unlink(missing_ok=True)

    def _backup(self, old, changed):
        history = self.base / "history"
        history.mkdir(mode=0o700, exist_ok=True)
        if not stat.S_ISDIR(history.lstat().st_mode):
            _invalid()
        _replace(history / f"{time.time_ns()}.json", old["accounts.json"].data)
        # Durable before the first rename. Only fixed, known paths can be recovered.
        undo = {
            name: [base64.b64encode(old[name].data).decode("ascii"), hashlib.sha256(data).hexdigest()]
            for name, data in changed.items()
        }
        _replace(self.journal, json.dumps(undo, separators=(",", ":")).encode())

    def _clear_journal(self):
        self.journal.unlink()
        _sync_dir(self.base)

    def _rollback(self):
        try:
            undo = json.loads(_read(self.journal).data, object_pairs_hook=_pairs)
            if "accounts.json" not in undo or not set(undo) <= set(self.paths):
                _invalid()
            restore = {}
            for name, (saved, after) in undo.items():
                current = _read(self.paths[name])
                data = base64.b64decode(saved, validate=True)
                if current.data != data:
                    # Never overwrite an intervening out-of-band administrator change.
                    if hashlib.sha256(current.data).hexdigest() != after:
                        _invalid()
                    restore[name] = (data, current)
            for name, (data, original) in restore.items():
                _replace(self.paths[name], data, original)
            self._verify(_render(_parse(_read(self.paths["accounts.json"]).data)))
            _run("systemctl", "reload", "postfix", "dovecot")
            self._clear_journal()
        except Exception:
            raise AgentError("ROLLBACK_FAILED", 503) from None

    def recover(self):
        if self.journal.exists():
            with self._lock(True):
                if self.journal.exists():
                    self._rollback()

    def _commit(self, old, state, action, items):
        rendered = _render(state)
        changed = {"accounts.json": json.dumps(state, ensure_ascii=False, indent=2).encode()}
        for name, data in rendered.items():
            if old[name].data != data:
                changed[name] = data
                if name in TABLES:
                    changed[name + ".db"] = self._compile(name, data)
        self._backup(old, changed)
        try:
            for name, data in changed.items():
                _replace(self.paths[name], data, old[name])
            for name, data in changed.items():
                current = _read(self.paths[name])
                if current != _File(data, old[name].uid, old[name].gid, old[name].mode):
                    raise AgentError("ACCOUNT_MAPPING_MISMATCH", 503)
            self._verify(rendered)
            _run("systemctl", "reload", "postfix", "dovecot")
            if action in {"disable", "delete", "password"}:
                for item in items:
                    _run("doveadm", "kick", item["address"])
            self._clear_journal()
        except BaseException:
            if self.journal.exists():
                self._rollback()
            raise

    def change(self, params):
        validate_change(params)
        action, items = params["action"], params["items"]
        try:
            with self._lock(True):
                if self.journal.exists():
                    self._rollback()
                old = {name: _read(path) for name, path in self.paths.items()}
                state = _parse(old["accounts.json"].data)
                prior = _render(state)
                result = self._plan(state, action, items)
                self._verify(prior)
                self._commit(old, state, action, items)
                return {"action": action, "count": len(items), "items": result}
        except AgentError:
            raise
        except Exception:
            raise AgentError("OPERATION_UNCONFIRMED", 503) from None
