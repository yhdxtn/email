"""No live account files, network, services, secrets, or production configuration."""
import contextlib
import hashlib
import hmac
import json
import os
from pathlib import Path
import secrets
import sqlite3
import sys
import tempfile
import threading
import time
import types
import unittest
from unittest.mock import patch
import uuid

from agent import accounts as store, inbox
from agent.errors import AgentError
from agent.schema import validate, validate_change

# The local export contains only the connector-specific part of agent/.
# Supply unrelated service dependencies for import; use the actual RPC code.
stubs = {
    "agent.backup": types.SimpleNamespace(BackupStore=None, no_symlinks=None),
    "agent.diagnostics": types.SimpleNamespace(run=None),
    "agent.node": types.SimpleNamespace(Node=None, ADAPTER=None),
}
with patch.dict(sys.modules, stubs):
    from connector import Connector


HASH = "{SHA512-CRYPT}$6$rounds=100000$fake$" + "A" * 86
GIB = 2**30
DOMAIN = "astrogate.sbs"
ONE = "one@" + DOMAIN
PLUS = "two+tag@" + DOMAIN
ALIAS = "forward@" + DOMAIN
TARGET = "target@" + DOMAIN


def creation(name):
    return {"address": name, "passwordHash": HASH, "quotaBytes": GIB}


def row(name, quota="1G"):
    home = f"/var/vmail/{DOMAIN}/{name.split('@')[0]}"
    return {"active": True, "line": f"{name}:fake-old:42:43::{home}::userdb_quota_rule=*:storage={quota}"}


def request(method, params, job=None):
    return {"version": 1, "jobId": job or str(uuid.uuid4()), "method": method, "params": params}


class TestConsole(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.store = store.AccountStore(self.root)
        self.original = {
            "users": {ONE: row(ONE), PLUS: row(PLUS, "50M"), TARGET: row(TARGET, "10G")},
            "aliases": {ALIAS: TARGET},
        }
        for path in self.store.paths.values():
            path.parent.mkdir(parents=True, exist_ok=True)
        self.store.literal.write_bytes(f"{PLUS} {store.LITERAL_TRANSPORT}\n".encode())
        self.save_state(self.original)
        self.calls = []
        self.fail = None

        def command(*args):
            self.calls.append(args)
            if self.fail and self.fail(args):
                raise OSError("simulated internal failure " + HASH)
            if args[0] == "postmap":
                text = Path(args[-1].removeprefix("hash:"))
                compiled = Path(str(text) + ".db")
                if args[1] == "-s":
                    return compiled.read_bytes().replace(b" ", b"\t")
                compiled.write_bytes(text.read_bytes())
            return b""

        self.store._lock = lambda write: contextlib.nullcontext()
        patches = [
            patch.object(store, "_run", side_effect=command),
            patch.object(store, "_vmail_ids", return_value=(42, 43)),
        ]
        if os.name != "posix":
            patches += [patch.object(store, "_metadata"), patch.object(store, "_sync_dir")]
        for p in patches:
            p.start()
            self.addCleanup(p.stop)
        self.agent = Connector.__new__(Connector)
        self.agent.accounts = self.store
        self.agent.config = {"instance_id": "synthetic"}
        self.agent.signing_key = secrets.token_bytes(32)
        self.agent.lock = threading.RLock()
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.row_factory = sqlite3.Row
        db.executescript("""
            CREATE TABLE nonces(nonce TEXT PRIMARY KEY, created INTEGER);
            CREATE TABLE jobs(id TEXT PRIMARY KEY, fingerprint TEXT, method TEXT,
                state TEXT, created INTEGER, result TEXT, error TEXT);
        """)
        self.agent.node = types.SimpleNamespace(domains={DOMAIN}, db=db, atomic=lambda: db)

    def save_state(self, state):
        rendered = store._render(state)
        self.store.paths["accounts.json"].write_bytes(json.dumps(state).encode())
        for name, raw in rendered.items():
            self.store.paths[name].write_bytes(raw)
            if name in store.TABLES:
                self.store.paths[name + ".db"].write_bytes(raw)

    def rpc(self, body, replay=False):
        raw = json.dumps(body).encode()
        nonce = secrets.token_urlsafe(32)
        timestamp = str(int(time.time()))
        signed = f"{timestamp}\n{nonce}\nsynthetic\n".encode() + raw
        headers = {"X-Instance-ID": "synthetic", "X-Timestamp": timestamp, "X-Nonce": nonce,
                   "X-Signature": hmac.new(self.agent.signing_key, signed, hashlib.sha256).hexdigest()}
        result = self.agent.process(headers, raw)
        if replay:
            self.rejected("TASK_NONCE_REPLAY", self.agent.process, headers, raw)
        return result

    def rejected(self, code, fn, *args, **kwargs):
        with self.assertRaises(AgentError) as error:
            fn(*args, **kwargs)
        self.assertEqual(error.exception.code, code)
        self.assertNotIn(HASH, str(error.exception))

    def batch(self, action, *items):
        return self.store.change({"action": action, "items": list(items)})

    def snapshot(self):
        return {name: store._read(path) for name, path in self.store.paths.items()}

    def test_schema(self):
        for code, action, items in (
            ("INVALID_BATCH_SIZE", "create", []),
            ("INVALID_BATCH_SIZE", "enable", [{"address": ONE}] * 51),
            ("INVALID_ACTION", [], [{"address": ONE}]),
            ("INVALID_ACTION", "purge", [{"address": ONE}]),
            ("DUPLICATE_ADDRESS", "disable", [{"address": ONE}] * 2),
            ("PARAMETER_SCHEMA_MISMATCH", "disable", [creation(ONE)]),
            ("PARAMETER_SCHEMA_MISMATCH", "create", [dict(creation(ONE), password="bad")]),
            ("PASSWORD_HASH_FORMAT_UNSUPPORTED", "create", [dict(creation(ONE), passwordHash=HASH+"\n")]),
            ("INVALID_QUOTA", "create", [dict(creation(ONE), quotaBytes=True)]),
            ("INVALID_QUOTA", "quota", [{"address": ONE, "quotaBytes": 2**40+1}]),
            ("INVALID_ADDRESS", "create", [creation("../name@" + DOMAIN)]),
            ("DOMAIN_NOT_ALLOWED", "disable", [{"address": "a@other.invalid"}]),
        ):
            self.rejected(code, validate_change, {"action": action, "items": items})
        read = request("console.list", {})
        self.rejected("METHOD_NOT_ALLOWED", validate, read, {DOMAIN}, set())
        self.rejected("DOMAIN_NOT_ALLOWED", validate, read, set(), set(), console=True)
        self.rejected("PARAMETER_SCHEMA_MISMATCH", self.rpc, request("console.list", {"items": []}))
        self.rejected("TASK_IDENTITY_OR_EXPIRY_INVALID", self.agent.process, {}, b"{}")

    def test_large_signed_list_and_idempotent_change(self):
        self.original["users"].update({f"u{i}@{DOMAIN}": row(f"u{i}@{DOMAIN}", "10M") for i in range(2605)})
        self.save_state(self.original)
        read = request("console.list", {})
        result = self.rpc(read, replay=True)
        self.assertEqual(len(result["items"]), 2608)
        self.assertEqual(result["items"][1], {"address": PLUS, "state": "active", "quotaBytes": 50 << 20})
        self.assertNotIn("fake-old", json.dumps(result))
        self.assertLess(len(json.dumps(result)), 1024 * 1024)
        db = self.agent.node.db
        self.assertEqual(db.execute("select count(*) from jobs").fetchone()[0], 0)
        change = request("console.change", {"action": "create", "items": [creation(f"fresh{i}@{DOMAIN}") for i in range(50)]})
        outcome = self.rpc(change)
        self.assertEqual(outcome["count"], 50)
        self.assertEqual(self.rpc(change), outcome)
        self.assertEqual(len(self.rpc(read)["items"]), 2658)
        self.assertEqual(db.execute("select count(*) from jobs").fetchone()[0], 1)
        self.assertNotIn(HASH, db.execute("select result from jobs").fetchone()[0])
        self.rejected("IDEMPOTENCY_CONFLICT", self.rpc, request("console.list", {}, change["jobId"]))
        self.assertEqual(self.calls.count(("systemctl", "reload", "postfix", "dovecot")), 1)

    def test_legacy_scope_and_fixed_quota(self):
        self.rejected("METHOD_NOT_SUPPORTED_BY_CONNECTOR", self.rpc, request("mailbox.list", {}))
        self.rejected("METHOD_NOT_SUPPORTED_BY_CONNECTOR", self.rpc, request("mailbox.disable", {"address": ONE}))
        self.rejected("INVALID_ADDRESS", self.rpc, request("mailbox.create", creation(PLUS)))
        self.rejected("QUOTA_UNSUPPORTED", self.rpc, request("mailbox.create", dict(creation(ONE), quotaBytes=2*GIB)))
        new = "fresh@" + DOMAIN
        out = self.rpc(request("mailbox.create", creation(new)))
        self.assertEqual(out, {"address": new, "state": "active", "quotaBytes": GIB, "maildirPreserved": True})
        self.batch("delete", {"address": new})
        self.rejected("ADDRESS_EXISTS", self.rpc, request("mailbox.create", creation(new)))

    def test_plus_quota_password_and_retention(self):
        item = {"address": PLUS}
        home = self.root / store._home(PLUS).lstrip("/")
        home.mkdir(parents=True)
        (home / "marker").write_bytes(b"preserve")
        before = self.snapshot()
        saved_literal = self.store.literal.read_bytes()
        self.batch("password", dict(item, passwordHash=HASH))
        self.assertIn(("doveadm", "kick", PLUS), self.calls)
        quota = 2**20 + 1
        self.assertEqual(self.batch("quota", dict(item, quotaBytes=quota))["items"][0]["quotaBytes"], quota)
        self.batch("disable", item)
        self.assertNotIn(PLUS, self.store.paths["users"].read_text())
        self.assertNotIn(PLUS, self.store.paths["vmailbox.db"].read_text())
        self.assertNotIn(PLUS, self.store.paths["sender_login.db"].read_text())
        self.assertEqual(self.batch("delete", item)["items"][0]["state"], "deleted")
        self.rejected("INVALID_MAILBOX_STATE", self.batch, "enable", item)
        self.rejected("INVALID_MAILBOX_STATE", self.batch, "password", dict(item, passwordHash=HASH))
        self.assertEqual(self.batch("restore", item)["items"][0]["state"], "disabled")
        self.assertEqual(self.batch("enable", item)["items"][0]["state"], "active")
        self.assertEqual(self.calls.count(("doveadm", "kick", PLUS)), 3)
        self.assertEqual((home / "marker").read_bytes(), b"preserve")
        self.assertEqual(saved_literal, self.store.literal.read_bytes())
        after = self.snapshot()
        self.assertIn(HASH.encode(), after["users"].data)
        self.assertIn(b"storage=1048577B", after["users"].data)
        self.assertIn(self.original["users"][ONE]["line"].encode(), after["users"].data)
        for name in before:
            self.assertEqual((before[name].uid, before[name].gid, before[name].mode),
                             (after[name].uid, after[name].gid, after[name].mode))

    def test_conflict_protection_and_all_or_nothing(self):
        before = self.snapshot()
        new_name = "fresh@" + DOMAIN
        self.rejected("ADDRESS_EXISTS", self.batch, "create", creation(new_name), creation(ALIAS))
        self.rejected("MAILBOX_NOT_FOUND", self.batch, "disable", {"address": ONE}, {"address": new_name})
        for action in ("disable", "delete"):
            self.rejected("ALIAS_IN_USE", self.batch, action, {"address": ONE}, {"address": TARGET})
        self.rejected("PLUS_ADDRESS_UNMAPPED", self.batch, "create", creation("fresh+x@" + DOMAIN))
        (self.root / store._home(new_name).lstrip("/")).mkdir(parents=True)
        self.rejected("MAILDIR_EXISTS", self.batch, "create", creation(new_name))
        self.assertEqual(before, self.snapshot())
        self.assertFalse(self.calls)
        self.store.paths["sender_login.db"].write_bytes(b"unexpected value\n")
        before = self.snapshot()
        self.rejected("ACCOUNT_MAPPING_MISMATCH", self.batch, "disable", {"address": ONE})
        self.assertEqual(before, self.snapshot())

    def test_rollback_on_kick_failure_and_private_backup(self):
        before = self.snapshot()
        self.fail = lambda argv: argv == ("doveadm", "kick", PLUS)
        self.rejected("OPERATION_UNCONFIRMED", self.batch, "disable", {"address": ONE}, {"address": PLUS})
        self.assertEqual(before, self.snapshot())
        self.assertFalse(self.store.journal.exists())
        backups = list((self.store.base / "history").glob("*.json"))
        self.assertEqual(len(backups), 1)
        self.assertEqual(backups[0].read_bytes(), before["accounts.json"].data)
        self.assertEqual(self.calls.count(("systemctl", "reload", "postfix", "dovecot")), 2)

    def test_compiler_error_never_changes_live_files(self):
        before = self.snapshot()
        self.fail = lambda argv: argv[0] == "postmap" and "-s" not in argv
        self.rejected("OPERATION_UNCONFIRMED", self.batch, "create", creation("test@" + DOMAIN))
        self.assertEqual(before, self.snapshot())
        self.assertFalse(self.store.journal.exists())
        self.assertFalse(list(self.root.rglob(".console-*")))

    def test_write_failure_in_middle_of_two_account_change(self):
        before = self.snapshot()
        real_replace = store._replace
        failed = False

        def fail_once(path, *args):
            nonlocal failed
            if not failed and path == self.store.paths["sender_login"]:
                failed = True
                raise OSError("simulated disk error")
            real_replace(path, *args)

        with patch.object(store, "_replace", side_effect=fail_once):
            self.rejected("OPERATION_UNCONFIRMED", self.batch, "delete", {"address": ONE}, {"address": PLUS})
        self.assertTrue(failed)
        self.assertEqual(before, self.snapshot())
        self.assertFalse(self.store.journal.exists())

    def test_malformed_store_and_wrong_literal_transport(self):
        self.store.literal.write_bytes(f"{PLUS} unexpected\n".encode())
        self.rejected("PLUS_ADDRESS_UNMAPPED", self.batch, "password", {"address": PLUS, "passwordHash": HASH})
        self.original["users"][ONE]["line"] = self.original["users"][ONE]["line"].replace("/one:", "/other:")
        self.save_state(self.original)
        self.rejected("ACCOUNT_STATE_INVALID", self.store.list_accounts)
        self.rejected("ACCOUNT_STATE_INVALID", self.batch, "create", creation("other@" + DOMAIN))
        self.assertFalse(self.calls)

    def test_failed_rollback_stops_reads_and_recovers(self):
        before = self.snapshot()
        self.fail = lambda argv: argv[0] == "systemctl"
        self.rejected("ROLLBACK_FAILED", self.batch, "delete", {"address": ONE})
        self.assertTrue(self.store.journal.exists())
        self.rejected("ROLLBACK_FAILED", self.store.list_accounts)
        self.fail = None
        self.store.recover()
        self.assertFalse(self.store.journal.exists())
        self.assertEqual(before, self.snapshot())

    def test_interrupted_commit_refuses_to_overwrite_outside_changes(self):
        before = self.snapshot()
        changed = {"accounts.json": b"new", "users": b"new"}
        self.store._backup(before, changed)
        self.store.paths["accounts.json"].write_bytes(b"new")
        self.store.paths["users"].write_bytes(b"outside")
        self.rejected("ROLLBACK_FAILED", self.store.recover)
        self.assertEqual(self.store.paths["users"].read_bytes(), b"outside")
        self.store.paths["users"].write_bytes(before["users"].data)
        self.store.recover()
        self.assertEqual(before, self.snapshot())


if __name__ == "__main__":
    unittest.main()
