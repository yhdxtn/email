"""Read local Maildir snapshots without Dovecot side effects or persistent caches."""
from __future__ import annotations

from contextlib import closing, contextmanager, ExitStack
from dataclasses import dataclass
import heapq
import hmac
import os
import re
import stat
import time

from .accounts import _parse, _read, _vmail_ids
from .errors import AgentError
from .mailtext import MAX_BYTES, PROTECTED, presentation
from .schema import CONSOLE_DOMAIN, MAIL_READS, email

MAX_BOX = 10000
MAX_TOTAL = 50000
MAX_ACTIVITY_USERS = 10000
PAGE = 20
NAME = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9._=,+-]{0,245}(?::2,[A-Za-z]*)?")


@dataclass
class _Budget:
    deadline: float
    count: int = 0

    def check(self):
        if self.count > MAX_TOTAL or time.monotonic() >= self.deadline:
            raise AgentError("INBOX_LIMIT_EXCEEDED", 503)


@contextmanager
def _directory(parent, name):
    # Linux openat for every path component, rooted at an administrator-defined path.
    fd = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_DIRECTORY | os.O_NOATIME, dir_fd=parent)
    try:
        yield fd
    finally:
        os.close(fd)


@dataclass
class _Entry:
    directory: int
    name: str
    info: os.stat_result
    unread: bool

    def message_id(self, key, address):
        # Bind the ID to this mailbox. Preserve it across new -> cur and flag changes.
        stable = self.name.partition(":")[0]
        data = f"{address}\0{stable}\0{self.info.st_dev}\0{self.info.st_ino}\0{self.info.st_mtime_ns}"
        return hmac.digest(key, data.encode("ascii"), "sha256").hex()


def _entries(stack, domain_dir, address, uid, budget):
    start = budget.count
    try:
        account = stack.enter_context(_directory(domain_dir, address.split("@")[0]))
        box = stack.enter_context(_directory(account, "Maildir"))
    except FileNotFoundError:
        return
    for folder in ("new", "cur"):
        try:
            directory = stack.enter_context(_directory(box, folder))
        except FileNotFoundError:
            continue
        with os.scandir(directory) as listing:
            for item in listing:
                budget.count += 1
                if budget.count - start > MAX_BOX:
                    raise AgentError("INBOX_LIMIT_EXCEEDED", 503)
                budget.check()
                if not NAME.fullmatch(item.name):
                    continue
                flags = item.name.partition(":2,")[2]
                if "T" in flags:
                    continue
                try:
                    info = item.stat(follow_symlinks=False)
                except FileNotFoundError:
                    continue
                if (stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_uid == uid
                        and info.st_mtime_ns > 0):
                    yield _Entry(directory, item.name, info, "S" not in flags)


def _read_entry(entry):
    if not 0 < entry.info.st_size <= MAX_BYTES:
        return PROTECTED
    flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_NOATIME | os.O_NONBLOCK
    try:
        fd = os.open(entry.name, flags, dir_fd=entry.directory)
    except FileNotFoundError:
        return None
    try:
        def unchanged():
            st = os.fstat(fd)
            old = entry.info
            return (stat.S_ISREG(st.st_mode) and st.st_nlink == 1 and st.st_uid == old.st_uid
                    and os.path.samestat(st, old) and st.st_size == old.st_size
                    and st.st_mtime_ns == old.st_mtime_ns)
        if not unchanged():
            return None
        data = os.read(fd, entry.info.st_size + 1)
        if len(data) != entry.info.st_size or not unchanged():
            return None
    finally:
        os.close(fd)
    return presentation(data)


def _page(domain_dir, address, uid, key, budget, method, params):
    with ExitStack() as stack:
        records = _entries(stack, domain_dir, address, uid, budget)
        if method == "console.message":
            with closing(records):
                page = [entry for entry in records if hmac.compare_digest(entry.message_id(key, address), params["id"])]
            more = False
        else:
            recent = method == "console.recent"
            offset = 0 if recent else params["offset"]
            limit = 1 if recent else PAGE
            top = heapq.nlargest(offset + limit + (0 if recent else 1), records,
                                key=lambda rec: (rec.info.st_mtime_ns, rec.name.partition(":")[0]))
            page = top[offset:offset + limit]
            more = len(top) > offset + limit
        items = []
        for entry in page:
            budget.check()
            result = _read_entry(entry)
            budget.check()
            if result is None:
                continue
            sender, subject, text, protected = result
            summary = {"id": entry.message_id(key, address), "sender": sender, "subject": subject,
                       "receivedAt": entry.info.st_mtime_ns // 1_000_000, "unread": entry.unread,
                       "protected": protected}
            if method == "console.message":
                return {"item": summary, "text": text}
            items.append(summary)
        if method == "console.message":
            raise AgentError("MESSAGE_NOT_FOUND", 404)
        if method == "console.recent":
            return {"address": address, "latest": items[0] if items else None}
        return {"items": items, "more": more}


def _activity(domain_dir, users, uid, budget):
    """Order mailboxes by delivery mtime, without opening any message."""
    if len(users) > MAX_ACTIVITY_USERS:
        raise AgentError("INBOX_LIMIT_EXCEEDED", 503)
    ranked = []
    for address, user in users.items():
        budget.check()
        if not user["active"] or user.get("deleted"):
            continue
        # _parse has already checked this address and its home against CONSOLE_DOMAIN.
        with ExitStack() as stack:
            entries = _entries(stack, domain_dir, address, uid, budget)
            latest = max((e.info.st_mtime_ns for e in entries if e.info.st_size), default=0)
        if latest:
            ranked.append((-latest, address))
    ranked.sort()
    budget.check()
    return {"addresses": [address for _, address in ranked]}


def read_mail(store, signing_key, method, params):
    if method not in MAIL_READS:
        raise AgentError("METHOD_NOT_ALLOWED", 403)
    addresses = []
    if method != "console.activity":
        addresses = params["addresses"] if method == "console.recent" else [params["address"]]
    try:
        with store._lock(False), ExitStack() as stack:
            if store.journal.exists():
                raise AgentError("ROLLBACK_FAILED", 503)
            users = _parse(_read(store.paths["accounts.json"]).data)["users"]
            for address in addresses:
                email(address, {CONSOLE_DOMAIN})
                if address not in users:
                    raise AgentError("MAILBOX_NOT_FOUND", 404)
                if not users[address]["active"] or users[address].get("deleted"):
                    raise AgentError("INVALID_MAILBOX_STATE", 409)
            budget = _Budget(time.monotonic() + 5)
            uid, _ = _vmail_ids()
            domain_dir = None
            for component in (store.root, "var", "vmail", CONSOLE_DOMAIN):
                domain_dir = stack.enter_context(_directory(domain_dir, component))
            if method == "console.activity":
                return _activity(domain_dir, users, uid, budget)
            key = hmac.digest(signing_key, b"astrogate-maildir-id-v1", "sha256")
            pages = [_page(domain_dir, a, uid, key, budget, method, params) for a in addresses]
            return {"items": pages} if method == "console.recent" else pages[0]
    except AgentError:
        raise
    except Exception:
        raise AgentError("INBOX_UNAVAILABLE", 503) from None
