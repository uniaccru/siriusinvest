import random
from collections import deque
from dataclasses import dataclass, field
from itertools import accumulate
from uuid import NAMESPACE_OID, uuid5

import numpy as np
from generators.fraud_generator import SCENARIO_WEIGHTS, fraud_parameters
from generators.normal_generator import activity_weights, sample_amount_minor
from generators.profiles import assign_profiles

SCENARIOS, WEIGHTS = zip(*SCENARIO_WEIGHTS, strict=True)


@dataclass(frozen=True, slots=True)
class Transaction:
    index: int
    from_account: str
    to_account: str
    amount_minor: int
    scenario: str
    event_group: int | None = None

    @property
    def is_fraud(self):
        return self.scenario != "normal"


@dataclass(slots=True)
class Behavior:
    payees: deque = field(default_factory=lambda: deque(maxlen=32))


@dataclass(slots=True)
class LinkedEvent:
    sender: str
    recipient: str
    scenario: str
    group: int


class ScenarioGenerator:
    def __init__(self, pool, seed, fraud_rate):
        self.rng = random.Random(seed)
        self.amount_rng = np.random.default_rng(seed)
        self.fraud_rate = fraud_rate
        self.clients = tuple(sorted(pool.clients))
        self.accounts = tuple(sorted(pool.accounts))
        self.account_indices = {number: i for i, number in enumerate(self.accounts)}
        self.funded_senders = {
            login: tuple(number for number in accounts if pool.accounts[number].balance > 0)
            for login, accounts in pool.clients.items()
        }
        self.sending_clients = tuple(login for login in self.clients if self.funded_senders[login])
        identifiers = {login: uuid5(NAMESPACE_OID, login) for login in self.clients}
        assigned = assign_profiles(identifiers.values(), seed)
        self.profiles = {login: assigned[uid] for login, uid in identifiers.items()}
        self.weights = tuple(accumulate(activity_weights([self.profiles[login] for login in self.sending_clients])))
        self.profile_by_account = {
            number: self.profiles[login] for login, accounts in pool.clients.items() for number in accounts
        }
        self.behavior = {login: Behavior() for login in self.clients}
        self.owner = {number: login for login, accounts in pool.clients.items() for number in accounts}
        self.collectors = self.rng.sample(self.accounts, max(1, len(self.accounts) // 20))
        self.link = None

    def recipient(self, sender, payees, prefer_new):
        known = [number for number in payees if number != sender]
        if known and not prefer_new:
            return self.rng.choice(known)
        excluded = self.account_indices[sender]
        for _ in range(8):
            idx = self.rng.randrange(len(self.accounts) - 1)
            candidate = self.accounts[idx + (idx >= excluded)]
            if candidate not in known:
                return candidate
        # Resolve small pools and the rare case where sampling found no new payee.
        return next((number for number in self.accounts if number != sender and number not in known), candidate)

    def next(self, index):
        # Two consecutive slots per fraud group. With start probability p/(2-p),
        # the long-run share of fraud slots is p, including both group members.
        scenario = "normal"
        group = None
        link = None
        if self.link or self.rng.random() < self.fraud_rate / (2 - self.fraud_rate):
            link = self.link
            scenario = link.scenario if link else self.rng.choices(SCENARIOS, WEIGHTS)[0]
        if link:
            sender, recipient = link.sender, link.recipient
            group = link.group
            if scenario == "money_mule":
                sender = link.recipient
                payees = self.behavior[self.owner[sender]].payees
                recipient = self.recipient(sender, payees, prefer_new=True)
            elif scenario == "account_takeover" and self.rng.random() < .5:
                recipient = None
            self.link = None
        else:
            login = self.rng.choices(self.sending_clients, cum_weights=self.weights)[0]
            sender = self.rng.choice(self.funded_senders[login])
            recipient = None

        params = fraud_parameters(scenario, self.amount_rng) if scenario != "normal" else None
        payees = self.behavior[self.owner[sender]].payees
        if recipient is None:
            prefer_new = params.prefer_new_payee if params else self.rng.random() < .25
            recipient = self.recipient(sender, payees, prefer_new)
            if scenario == "money_mule" and self.rng.random() < .8:
                collectors = [number for number in self.collectors if number != sender]
                if collectors:
                    recipient = self.rng.choice(collectors)
            if scenario != "normal" and not link:
                group = index
                self.link = LinkedEvent(sender, recipient, scenario, group)

        amount = sample_amount_minor(self.profile_by_account[sender], self.amount_rng)
        if params:
            amount = round(amount * params.amount_multiplier)
        amount = min(max(amount, 1), 50_000_00)
        if recipient not in payees:
            payees.append(recipient)
        return Transaction(index, sender, recipient, amount, scenario, group)
