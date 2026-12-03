"""Logto 1.46 create-only adapter. Independent source/freeze/operation witness supplied by caller."""

from urllib.parse import quote

from private_source import SOURCE, aliases, require, sha, valid_id


class Unresolved(Exception):
    pass


class Management146:
    def __init__(
        self,
        reader,
        witness,
        snapshot,
        manifest,
        pin,
        *,
        page_size=75,
        max_users=100000,
    ):
        require(
            sha(manifest) == pin
            and manifest["issuer"] == SOURCE
            and snapshot.tenant == manifest["tenant"]
            and snapshot.watermark == manifest["watermark"]
            and 1 <= page_size <= 100
            and 1 <= max_users,
            "ADAPTER_BOUNDARY",
        )
        self.read = reader
        self.witness = witness
        self.source = snapshot
        self.manifest = manifest.copy()
        self.pin = pin
        self.page_size = page_size
        self.max_users = max_users
        self._aliases = None
        self._window_lost = False

    def _bound(self, manifest):
        require(sha(manifest) == self.pin, "CHANGED_MANIFEST")
        if not self._window_lost:
            self._window_lost = (
                self.witness.frozen(manifest, self.source.artifact) is not True
            )
        require(not self._window_lost, "TARGET_WINDOW_UNPROVEN")

    def _list(self):
        self._bound(self.manifest)
        owners = {}
        ids = []
        seen = set()
        total = None
        for page in range(1, self.max_users // self.page_size + 3):
            reply = self.read(
                "GET", "/api/users", params={"page": page, "page_size": self.page_size}
            )
            require(
                reply.status_code == 200
                and reply.headers.get("Total-Number", "").isdigit(),
                "UNVERIFIABLE_PAGINATION",
            )
            n = int(reply.headers["Total-Number"])
            require(
                n <= self.max_users and (total is None or n == total),
                "TARGET_POPULATION_CHANGED",
            )
            total = n
            users = reply.json()
            require(
                isinstance(users, list)
                and len(users) == min(self.page_size, max(0, n - len(ids))),
                "TARGET_PAGE_INCOMPLETE",
            )
            for user in users:
                sub = user.get("id")
                require(valid_id(sub) and sub not in seen, "TARGET_IDENTITY_AMBIGUOUS")
                seen.add(sub)
                ids.append(sub)
                for a in aliases(user).items():
                    require(a not in owners, "TARGET_ALIAS_AMBIGUOUS")
                    owners[a] = sub
            if len(ids) == total:
                self._bound(self.manifest)
                return ids, owners
        raise ValueError("TARGET_POPULATION_LIMIT")

    def _user(self, sub):
        require(valid_id(sub), "INVALID_ID")
        path = "/api/users/" + quote(sub, safe="")
        res = self.read("GET", path)
        if res.status_code == 404:
            require(
                res.json().get("code") == "entity.not_found",
                "NONAUTHORITATIVE_NOT_FOUND",
            )
            return None, None
        require(res.status_code == 200, "USER_READ_FAILED")
        user = res.json()
        require(
            user.get("id") == sub and type(user.get("isSuspended")) is bool,
            "USER_READ_ID_OR_STATE",
        )
        rr = self.read("GET", path + "/mfa-verifications")
        require(rr.status_code == 200, "FACTORS_UNAVAILABLE")
        factors = rr.json()
        require(
            isinstance(factors, list)
            and all(
                isinstance(f, dict) and isinstance(f.get("id"), str) for f in factors
            ),
            "INVALID_FACTOR_READBACK",
        )
        return user, factors

    @staticmethod
    def _stages(item):
        return (
            ["create"]
            + (["totp"] if item.totp else [])
            + (["backup"] if item.fresh_codes else [])
        )

    def _state(self, item, intent, record):
        return self.witness.operations(
            intent,
            subject=item.subject,
            record_digest=sha(record),
            manifest_pin=self.pin,
        )

    def _owned_state(self, item, user, factors, entries, *, complete):
        if (
            not user
            or user["isSuspended"]
            or user.get("hasPassword") is not ("passwordDigest" in item.account)
            or aliases(user) != aliases(item.account)
        ):
            return False
        if not entries or entries.get("create", {}).get("status") != "ACK":
            return False
        if any(e["status"] != "ACK" for e in entries.values()):
            return False
        if complete and set(entries) != set(self._stages(item)):
            return False
        if entries["create"].get("objectId") != item.subject:
            return False
        bytype = {f["type"]: f for f in factors}
        expected = {
            k: v
            for k, v in (("totp", "Totp"), ("backup", "BackupCode"))
            if k in entries
        }
        if len(factors) != len(expected) or set(bytype) != set(expected.values()):
            return False
        for stage, typ in expected.items():
            if bytype[typ]["id"] != entries[stage].get("objectId"):
                return False
        return (
            "BackupCode" not in bytype or bytype["BackupCode"].get("remainCodes") == 10
        )

    def inspect(self, record, manifest, intent):
        self._bound(manifest)
        item = self.source.resolve(record)
        if self._aliases is None:
            _, self._aliases = self._list()
        collision = any(
            self._aliases.get(a) not in (None, item.subject)
            for a in aliases(item.account).items()
        )
        user, factors = self._user(item.subject)
        entries = self._state(item, intent, record)
        if entries and (
            any(e["status"] != "ACK" for e in entries.values()) or not user
        ):
            raise Unresolved("INDETERMINATE_ALREADY_DISPATCHED")
        complete = bool(
            entries and self._owned_state(item, user, factors, entries, complete=True)
        )
        if entries and not complete:
            if self._owned_state(item, user, factors, entries, complete=False):
                raise Unresolved("CONFIRMED_PREFIX_REQUIRES_RESUME")
        stamp = sha(
            {
                "manifest": self.pin,
                "intent": intent,
                "phaseReceipts": entries,
                "seen": bool(user),
                "complete": complete,
            }
        )
        return dict(
            kind="PRESENT" if user else "ABSENT",
            authoritative=True,
            subject=user["id"] if user else None,
            owner_tenant=manifest["tenant"]
            if complete
            else ("unattributed" if user else None),
            origin_intent=intent if complete else None,
            record_digest=sha(record) if complete else None,
            target_revision=stamp if user else None,
            alias_collision=collision,
            consumption_preserved=complete or user is None,
            operation_final_not_applied=False,
            update_contract="UNPROVEN",
            evidence_ref=stamp,
            lifecycle=("DISABLED" if user["isSuspended"] else "ACTIVE")
            if user
            else "ABSENT",
            write_window_valid=True,
            source_watermark=manifest["watermark"],
            issuer=SOURCE,
            target_ref=manifest["target_ref"],
            target_changes_contract="UNCHANGED_FROM_IMPORT" if complete else "UNPROVEN",
        )

    def _dispatch(self, item, record, intent, phase):
        self._bound(self.manifest)
        path = "/api/users"
        data = dict(item.account)
        if phase != "create":
            path += "/" + quote(item.subject, safe="") + "/mfa-verifications"
            data = (
                {"type": "Totp", "secret": item.totp}
                if phase == "totp"
                else {"type": "BackupCode", "codes": list(item.fresh_codes)}
            )
        self.witness.dispatch(
            manifest=self.manifest,
            artifact=self.source.artifact,
            pin=self.pin,
            intent=intent,
            subject=item.subject,
            record_digest=sha(record),
            stage=phase,
            path=path,
            body=data,
        )

    def mutate(
        self,
        record,
        manifest,
        intent,
        *,
        mode,
        expected_revision,
        preserve_consumption,
        never_enable_or_resurrect,
    ):
        require(
            mode == "CREATE"
            and expected_revision is None
            and preserve_consumption is True
            and never_enable_or_resurrect is True,
            "ATOMIC_UPDATE_UNAVAILABLE",
        )
        self._bound(manifest)
        o = self.inspect(record, manifest, intent)
        require(
            o["kind"] == "ABSENT" and not o["alias_collision"],
            "CREATE_REQUIRES_ABSENCE",
        )
        item = self.source.resolve(record)
        self._dispatch(item, record, intent, "create")
        self.resume_created(record, manifest, intent)

    def resume_created(self, record, manifest, intent):
        """Only perform a never-dispatched suffix after independently acknowledged, read-back prefix."""
        self._bound(manifest)
        item = self.source.resolve(record)
        for phase in self._stages(item):
            self._bound(manifest)
            entries = self._state(item, intent, record)
            user, factors = self._user(item.subject)
            require(
                self._owned_state(item, user, factors, entries, complete=False),
                "UNVERIFIED_PREFIX_NO_REPLAY",
            )
            require(
                list(entries) == self._stages(item)[: len(entries)],
                "INVALID_OPERATION_ORDER",
            )
            if phase not in entries:
                self._dispatch(item, record, intent, phase)
        view = self.inspect(record, manifest, intent)
        require(view["record_digest"] == sha(record), "COMPLETION_NOT_PROVEN")
        for ali in aliases(item.account).items():
            self._aliases[ali] = item.subject

    def population(self):
        ids, owners = self._list()
        stamp = sha(
            {
                "target": self.manifest["target_ref"],
                "window": self.manifest["freeze_evidence"],
                "ids": sorted(ids),
            }
        )
        return ids, stamp, sha({"manifest": self.pin, "population": stamp})

    def confirm_frozen_window(self, manifest, watermark):
        self._bound(manifest)
        _, now, _ = self.population()
        return now == watermark
