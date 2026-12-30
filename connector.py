from __future__ import annotations

import argparse

from agent.accounts import AccountStore
from agent.errors import AgentError
from agent.inbox import read_mail
from agent.schema import MAIL_READS
from agent.server import Agent, load_config, make_server


class Connector(Agent):
    console_enabled = True

    def __init__(self, config, lab=False):
        super().__init__(config, lab=lab)
        self.accounts = AccountStore()
        self.accounts.recover()

    def _dispatch(self, method, params):
        if method == "health.read":
            health = self.node.health()
            health["compatibility"] = {
                "supported": True, "adapter": "astrogate-mail-account-v2",
                "scope": "mailbox.create, console.list, console.change, console.recent, console.inbox, console.message",
            }
            health["writeEnabled"] = True
            return health
        if method == "console.list":
            return self.accounts.list_accounts()
        if method == "console.change":
            return self.accounts.change(params)
        if method in MAIL_READS:
            return read_mail(self.accounts, self.signing_key, method, params)
        if method == "mailbox.create":
            # Legacy RPC retains its narrower policy and original response.
            if "+" in params["address"]:
                raise AgentError("INVALID_ADDRESS", 400)
            if params["quotaBytes"] != 1073741824:
                raise AgentError("QUOTA_UNSUPPORTED", 409)
            created = self.accounts.change({"action": "create", "items": [params]})
            return {**created["items"][0], "maildirPreserved": True}
        if method in {"service.status", "diagnostics.read", "dns.local_preflight", "mail.queue.summary"}:
            return super()._dispatch(method, params)
        raise AgentError("METHOD_NOT_SUPPORTED_BY_CONNECTOR", 409)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--config", required=True)
    args = parser.parse_args()
    cfg = load_config(args.config)
    agent = Connector(cfg)
    server = make_server(agent, (cfg["bind"], cfg["port"]), tls=True)
    try:
        server.serve_forever()
    finally:
        server.server_close()
        agent.close()
