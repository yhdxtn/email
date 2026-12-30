"""Synthetic Maildir and signed RPC tests. No access to a local mail service."""
from contextlib import contextmanager
from email.message import EmailMessage
import json
import os
from pathlib import Path
import time
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from agent import inbox, mailtext
import test_console as core


def mail(subject="Monthly report", body="Please review the draft.", sender="Team <team@example.org>"):
    msg = EmailMessage()
    msg["From"] = sender
    msg["Subject"] = subject
    msg.set_content(body)
    return msg


class PosixFiles:
    """Emulate Linux openat using only the test temporary directory on Windows."""
    O_DIRECTORY, O_NOFOLLOW, O_NOATIME, O_NONBLOCK, O_RDONLY = 1, 2, 4, 8, 0
    path = os.path
    fstat = staticmethod(os.fstat)
    read = staticmethod(os.read)

    def __init__(self, root):
        self.root = root

    def open(self, name, flags, dir_fd=None):
        assert flags in (7, 14)
        p = Path(name) if dir_fd is None else dir_fd / str(name).replace(":", "~")
        assert p.is_relative_to(self.root)
        if p.is_symlink():
            raise OSError
        if flags & self.O_DIRECTORY:
            if not p.is_dir():
                raise FileNotFoundError
            return p
        return os.open(p, os.O_RDONLY | os.O_BINARY)

    @staticmethod
    def close(fd):
        if not isinstance(fd, Path):
            os.close(fd)

    @staticmethod
    @contextmanager
    def scandir(directory):
        yield (SimpleNamespace(name=p.name.replace("~", ":"), stat=p.stat) for p in directory.iterdir())


class TestInbox(unittest.TestCase):
    save_state = core.TestConsole.save_state
    rejected = core.TestConsole.rejected
    rpc = core.TestConsole.rpc

    def setUp(self):
        core.TestConsole.setUp(self)
        self.domain = self.root / "var/vmail" / core.DOMAIN
        self.domain.mkdir(parents=True)
        installed = [patch.object(inbox, "_vmail_ids", return_value=(self.root.stat().st_uid, 0))]
        if os.name == "nt":
            installed.append(patch.object(inbox, "os", PosixFiles(self.root)))
        for p in installed:
            p.start()
            self.addCleanup(p.stop)

    def deliver(self, content, address=core.ONE, seq=0, folder="new"):
        box = self.domain / address.split("@")[0] / "Maildir" / folder
        box.mkdir(parents=True, exist_ok=True)
        name = f"1770000000.M{seq}P1.synthetic,S=222"
        path = box / name
        path.write_bytes(content if isinstance(content, bytes) else content.as_bytes())
        os.utime(path, (1770000000 + seq,) * 2)
        return path

    def inbox(self, address=core.ONE, offset=0):
        return self.rpc(core.request("console.inbox", {"address": address, "offset": offset}))

    def message(self, id, address=core.ONE):
        return self.rpc(core.request("console.message", {"address": address, "id": id}))

    def test_safe_read_no_persistence_and_move_preserves_id(self):
        path = self.deliver(mail("项目进展", "请审阅附件中的计划。"))
        before = path.stat()
        recent = self.rpc(core.request("console.recent", {"addresses": [core.ONE, core.PLUS]}), replay=True)
        self.assertIsNone(recent["items"][1]["latest"])
        item = recent["items"][0]["latest"]
        self.assertEqual(item, self.inbox()["items"][0])
        self.assertEqual(item["sender"], "team@example.org")
        self.assertEqual(item["subject"], "项目进展")
        self.assertEqual(item["receivedAt"], 1770000000000)
        self.assertTrue(item["unread"])
        self.assertFalse(item["protected"])
        self.assertNotIn(path.name, json.dumps(recent))
        self.assertRegex(item["id"], "^[a-f0-9]{64}$")
        msg = self.message(item["id"])
        self.assertEqual(msg["text"], "请审阅附件中的计划。")
        self.assertEqual(msg["item"], item)
        self.assertTrue(path.exists())
        self.assertEqual(path.stat().st_mtime_ns, before.st_mtime_ns)
        if os.name == "posix":
            self.assertEqual(path.stat().st_atime_ns, before.st_atime_ns)
        cur = path.parent.parent / "cur"
        cur.mkdir()
        path.rename(cur / (path.name + ("~" if os.name == "nt" else ":") + "2,S"))
        self.assertFalse(self.message(item["id"])["item"]["unread"])
        self.deliver(mail(), core.PLUS)
        self.rejected("MESSAGE_NOT_FOUND", self.message, item["id"], core.PLUS)
        self.assertEqual(self.agent.node.db.execute("SELECT count(*) FROM jobs").fetchone()[0], 0)

    def test_schema_state_and_limits(self):
        for code, inputs in (
            ("INVALID_BATCH_SIZE", [core.ONE] * 51),
            ("DUPLICATE_ADDRESS", [core.ONE, core.ONE]),
            ("DOMAIN_NOT_ALLOWED", ["user@example.org"]),
            ("INVALID_ADDRESS", ["../user@" + core.DOMAIN]),
            ("MAILBOX_NOT_FOUND", [core.ALIAS]),
        ):
            self.rejected(code, self.rpc, core.request("console.recent", {"addresses": inputs}))
        for offset in (False, -1, 10001):
            self.rejected("INVALID_OFFSET", self.inbox, core.ONE, offset)
        self.rejected("INVALID_MESSAGE_ID", self.message, "../private")
        self.original["users"][core.ONE]["active"] = False
        self.save_state(self.original)
        self.rejected("INVALID_MAILBOX_STATE", self.inbox)
        self.rejected("INVALID_MAILBOX_STATE", self.message, "a" * 64)
        self.original["users"][core.ONE]["deleted"] = True
        self.save_state(self.original)
        self.rejected("INVALID_MAILBOX_STATE", self.inbox)

    def test_no_authentication_content_in_any_response(self):
        samples = [
            mail("验证码：一二三四", "仅限本人使用"),
            mail("Please read", "O\u200bT P is sensitive."),
            mail("Status", "１２３ ４５６"),
            mail("Message", "A7B9C2"),
            mail("Account activation", "PRIVATE"),
            mail("Meeting", "Visit https://example.org/sign-in?t=hidden"),
            mail("Meeting", "Pass%77ord is hidden"),
            mail("Meeting", "Pass: private"),
            mail("Review", "See //internal/path"),
            mail("Team", "Please respond", "LOGIN <team@example.org>"),
            mail("Team", "Please respond", "abc12345@example.org"),
            mail("お知らせ", "次の認証を完了してください"),
            mail("请查看", "这是你的登录密钥"),
            mail("Document", "Confidential code: test"),
        ]
        ambiguous = mail()
        ambiguous.add_alternative("<p>Veri<b>fica</b>tion</p>", subtype="html")
        samples.append(ambiguous)
        for i, msg in enumerate(samples):
            self.deliver(msg, seq=i)
        page = self.inbox()
        self.assertEqual(len(page["items"]), len(samples))
        for item in page["items"]:
            self.assertTrue(item["protected"], item["receivedAt"])
            self.assertEqual(item["subject"], "内容已保护")
            self.assertEqual(item["sender"], "")
            self.assertEqual(self.message(item["id"]), {"item": item, "text": ""})
        recent = self.rpc(core.request("console.recent", {"addresses": [core.ONE]}))
        self.assertTrue(recent["items"][0]["latest"]["protected"])

    def test_html_attachment_oversize_and_malformed(self):
        msg = mail()
        msg.add_attachment(b"PRIVATE", maintype="application", subtype="pdf", filename="private.pdf")
        self.assertEqual(mailtext.presentation(msg.as_bytes())[2], "Please review the draft.")
        html = mail()
        html.set_content("<img src='https://remote.example.org/tracker'>", subtype="html")
        for i, payload in enumerate((html, b"bad headers", b"x" * (mailtext.MAX_BYTES+1))):
            self.deliver(payload, seq=i)
        for entry in self.inbox()["items"]:
            self.assertTrue(entry["protected"])
            self.assertFalse(self.message(entry["id"])["text"])

    def test_pagination_recent_and_no_hard_links(self):
        msg = mail().as_bytes()
        for i in range(25):
            self.deliver(msg, seq=i)
        blocked = self.deliver(msg, seq=26)
        os.link(blocked, self.root / "linked")
        first = self.inbox()
        self.assertTrue(first["more"])
        self.assertEqual(len(first["items"]), 20)
        self.assertEqual(first["items"][0]["receivedAt"], 1770000024000)
        second = self.inbox(offset=20)
        self.assertFalse(second["more"])
        self.assertEqual(len(second["items"]), 5)
        self.assertEqual(len({item["id"] for item in first["items"] + second["items"]}), 25)
        with patch.object(inbox, "MAX_BOX", 2):
            self.rejected("INBOX_LIMIT_EXCEEDED", self.inbox)
        with patch.object(inbox, "_read_entry", wraps=inbox._read_entry) as read:
            self.rpc(core.request("console.recent", {"addresses": [core.ONE]}))
            self.assertEqual(read.call_count, 1)

    def test_activity_metadata_only(self):
        request = core.request("console.activity", {})
        self.assertEqual(self.rpc(request), {"addresses": []})
        self.rejected("PARAMETER_SCHEMA_MISMATCH", self.rpc, core.request("console.activity", {"address": core.ONE}))
        self.deliver(b"one", seq=1)
        self.deliver(b"newer", seq=7, folder="cur")
        self.deliver(b"two", core.PLUS, seq=4)
        # Neither deleted Maildir messages nor hardlinks may affect the order.
        gone = self.deliver(b"gone", core.PLUS, seq=10, folder="cur")
        gone.rename(gone.with_name(gone.name + ("~" if os.name == "nt" else ":") + "2,T"))
        linked = self.deliver(b"linked", core.PLUS, seq=11)
        os.link(linked, self.root / "linked")
        self.deliver(b"disabled", core.TARGET, seq=8)
        self.original["users"][core.TARGET]["active"] = False
        deleted = "deleted@" + core.DOMAIN
        self.original["users"][deleted] = dict(core.row(deleted), active=False, deleted=True)
        self.deliver(b"deleted", deleted, seq=9)
        self.save_state(self.original)
        with patch.object(inbox, "_read_entry") as read, patch.object(inbox.os, "open", wraps=inbox.os.open) as opened:
            self.assertEqual(self.rpc(request, replay=True), {"addresses": [core.ONE, core.PLUS]})
            read.assert_not_called()
            self.assertTrue(opened.called)
            self.assertTrue(all(args[1] & inbox.os.O_DIRECTORY for args, kwargs in opened.call_args_list))
        self.assertEqual(self.agent.node.db.execute("SELECT count(*) FROM jobs").fetchone()[0], 0)
        for name in ("MAX_TOTAL", "MAX_BOX", "MAX_ACTIVITY_USERS"):
            with patch.object(inbox, name, 1):
                self.rejected("INBOX_LIMIT_EXCEEDED", self.rpc, request)
        with patch.object(inbox.time, "monotonic", side_effect=[0, 6]):
            self.rejected("INBOX_LIMIT_EXCEEDED", self.rpc, request)

    def test_activity_global_order_before_paging(self):
        addresses = [f"person{i:04}@{core.DOMAIN}" for i in range(2605)]
        self.original["users"].update({a: core.row(a) for a in addresses})
        self.save_state(self.original)
        for i, address in enumerate(addresses[:372]):
            self.deliver(b"synthetic", address, seq=i, folder="cur" if i % 2 else "new")
        ranked = self.rpc(core.request("console.activity", {}))
        self.assertEqual(ranked, {"addresses": addresses[:372][::-1]})

    def test_recent_fifty(self):
        addresses = [f"u{i}@{core.DOMAIN}" for i in range(50)]
        self.original["users"].update({a: core.row(a) for a in addresses})
        self.save_state(self.original)
        for address in addresses:
            self.deliver(mail(), address)
        start = time.monotonic()
        recent = self.rpc(core.request("console.recent", {"addresses": addresses}))
        self.assertLess(time.monotonic() - start, 5)
        self.assertLess(len(json.dumps(recent)), 50000)
        self.assertEqual(len(recent["items"]), 50)
        self.assertTrue(all(item["latest"] and not item["latest"]["protected"] for item in recent["items"]))


if __name__ == "__main__":
    unittest.main()
