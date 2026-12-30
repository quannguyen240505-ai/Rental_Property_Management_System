#!/usr/bin/env python3
"""Opt-in local QA acceptance probe. Never starts services or writes SQL."""
import argparse
import base64
import datetime
import hashlib
import http.client
import json
import os
import re
import subprocess
import sys
import urllib.parse
import uuid
from pathlib import Path

CLIENT = "auth-rental-role-verifier"
SCOPE = "rental.tenant-role.verify"
AUDIENCE = "rental-service"
MAX_BODY = 1024 * 1024
ACK = "I_CONFIRM_DISPOSABLE_LOCAL_QA"

class Failure(Exception):
    pass

def require(condition, label):
    if not condition:
        raise Failure(label)

def canonical_uuid(value):
    require(isinstance(value, str), "UUID type")
    try:
        result = uuid.UUID(value)
    except ValueError:
        raise Failure("UUID syntax") from None
    require(result.int != 0 and str(result) == value, "canonical nonzero UUID")
    return value

def origin(value):
    p = urllib.parse.urlsplit(value)
    require(p.scheme == "http" and p.hostname == "127.0.0.1" and
            p.port is not None and 1024 <= p.port <= 65535 and
            p.port not in (3306, 3307) and p.username is None and
            p.password is None and p.path in ("", "/") and not p.query and
            not p.fragment and p.netloc == f"127.0.0.1:{p.port}", "loopback QA origin required")
    return p.port

def sha(value):
    require(isinstance(value, str) and re.fullmatch(r"[0-9a-f]{40}", value),
            "full git SHA required")
    return value

def git_head(directory):
    return subprocess.check_output(["git", "-C", str(directory), "rev-parse", "HEAD"],
                                   text=True, stderr=subprocess.DEVNULL).strip()

def clean_checkout(directory, expected):
    require(git_head(directory) == sha(expected), "checkout SHA mismatch")
    require(not subprocess.check_output(
        ["git", "-C", str(directory), "status", "--porcelain", "--untracked-files=normal"],
        text=True, stderr=subprocess.DEVNULL).strip(), "checkout not clean")

def unique_pairs(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, "duplicate JSON key")
        result[key] = value
    return result

def call(port, method, path, payload=None, bearer=None, basic=None, key=None, form=False):
    headers = {"Accept": "application/json"}
    if bearer is not None:
        headers["Authorization"] = "Bearer " + bearer
    if basic is not None:
        headers["Authorization"] = "Basic " + basic
    if key is not None:
        headers["Idempotency-Key"] = key
    body = None
    if payload is not None:
        headers["Content-Type"] = "application/x-www-form-urlencoded" if form else "application/json"
        body = (urllib.parse.urlencode(payload) if form else json.dumps(payload)).encode()
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=15)
    try:
        connection.request(method, path, body=body, headers=headers)
        response = connection.getresponse()
        raw = response.read(MAX_BODY + 1)
        require(len(raw) <= MAX_BODY, "response too large")
        data = None
        if raw and "application/json" in (response.getheader("Content-Type") or ""):
            data = json.loads(raw, object_pairs_hook=unique_pairs)
        return response.status, data
    finally:
        connection.close()

def expect(result, status, label):
    require(result[0] == status, f"{label}: expected HTTP {status}, got {result[0]}")
    return result[1]

def secret(name):
    value = os.environ.get(name, "")
    require(bool(value), "missing environment credential: " + name)
    return value

def login(auth, name, password, role):
    data = expect(call(auth, "POST", "/api/auth/login", {"username": name, "password": password}),
                  200, "login")
    require(isinstance(data, dict) and data.get("role") == role and
            isinstance(data.get("accessToken"), str) and data["accessToken"], "login response")
    return data["accessToken"], canonical_uuid(data.get("userId"))

def workload(auth, client, password, audience, scope, status=200):
    basic = base64.b64encode((urllib.parse.quote_plus(client) + ":" +
                             urllib.parse.quote_plus(password)).encode()).decode()
    data = expect(call(auth, "POST", "/oauth2/token",
                       {"grant_type": "client_credentials", "audience": audience, "scope": scope},
                       basic=basic, form=True), status, "workload token")
    if status == 200:
        require(isinstance(data, dict) and data.get("scope") == scope and
                data.get("token_type", "").lower() == "bearer" and
                isinstance(data.get("access_token"), str) and data["access_token"], "workload response")
        return data["access_token"]
    return None

def positive(data, target, contract):
    require(isinstance(data, dict) and data.get("eligible") is True and
            data.get("reasonCode") == "ELIGIBLE" and data.get("targetUserId") == target and
            data.get("contractId") == contract, "positive evidence identity")
    for field in ("tenantProfileId", "activationOperationId", "occupancyId"):
        canonical_uuid(data.get(field))
    require(type(data.get("contractVersion")) is int and data["contractVersion"] >= 0,
            "current contract version")
    stamp = datetime.datetime.fromisoformat(data["verifiedAt"].replace("Z", "+00:00"))
    require(stamp.utcoffset() == datetime.timedelta(0), "UTC evidence")
    age = (datetime.datetime.now(datetime.timezone.utc) - stamp).total_seconds()
    require(-2 <= age <= 10, "fresh evidence")

def run(args, results):
    require(os.environ.get("QA_E2E_ACK") == ACK, "explicit disposable QA acknowledgement required")
    auth, rental = origin(args.auth), origin(args.rental)
    require(auth != rental, "distinct service ports required")
    clean_checkout(args.backend_checkout, args.backend_sha)
    clean_checkout(args.frontend_checkout, args.frontend_sha)
    target_contract = canonical_uuid(args.active_contract)
    denied_contract = canonical_uuid(args.denied_contract)
    require(target_contract != denied_contract, "distinct fixtures required")
    owner, owner_id = login(auth, secret("QA_OWNER_USERNAME"), secret("QA_OWNER_PASSWORD"), "OWNER")
    customer, target = login(auth, secret("QA_CUSTOMER_USERNAME"), secret("QA_CUSTOMER_PASSWORD"), "CUSTOMER")
    require(owner_id != target, "distinct users")
    user_path = "/api/users/" + target
    role_path = user_path + "/role"
    verify_path = "/internal/tenant-role/verify"
    def record(name):
        results.append({"case": name, "result": "PASS"})
        print(name + " PASS", flush=True)
    def account():
        row = expect(call(auth, "GET", user_path, bearer=owner), 200, "account")
        require(isinstance(row, dict) and row.get("id") == target and row.get("status") == "ACTIVE",
                "target account identity/status")
        return row
    def history():
        rows = expect(call(auth, "GET", user_path + "/role-history", bearer=owner), 200, "history")
        require(isinstance(rows, list) and all(isinstance(x, dict) and x.get("targetUserId") == target
                                               for x in rows), "history shape")
        return rows
    require(account().get("role") == "CUSTOMER", "fresh CUSTOMER fixture required")
    before = history()
    record("PRECHECK")
    jwks = expect(call(auth, "GET", "/oauth2/jwks"), 200, "JWKS")
    require(isinstance(jwks, dict) and any(k.get("kty") == "RSA" and k.get("kid")
            and k.get("n") and k.get("e") and "d" not in k for k in jwks.get("keys", [])), "public RSA JWKS")
    client_secret = secret("QA_VERIFIER_CLIENT_SECRET")
    token = workload(auth, CLIENT, client_secret, AUDIENCE, SCOPE)
    verify_body = {"targetUserId": target, "contractId": target_contract}
    positive(expect(call(rental, "POST", verify_path, verify_body, bearer=token), 200, "verifier"), target, target_contract)
    record("WORKLOAD_REAL_JWT")
    expect(call(rental, "POST", verify_path, verify_body), 401, "missing token")
    expect(call(rental, "POST", verify_path, verify_body, bearer=customer), 401, "user token")
    workload(auth, CLIENT, client_secret, "billing-service", SCOPE, 400)
    workload(auth, CLIENT, client_secret, AUDIENCE, "rental.settlement.read", 400)
    record("WORKLOAD_DENIAL")
    wrong = expect(call(rental, "POST", verify_path,
                        {"targetUserId": owner_id, "contractId": target_contract}, bearer=token), 200, "wrong tenant")
    require(wrong.get("eligible") is False and wrong.get("reasonCode") == "TENANT_IDENTITY_MISMATCH", "wrong tenant denial")
    denied = expect(call(rental, "POST", verify_path,
                         {"targetUserId": target, "contractId": denied_contract}, bearer=token), 200, "denied fixture")
    require(denied.get("eligible") is False and denied.get("reasonCode") == args.denied_reason, "denied evidence")
    record("RENTAL_NEGATIVE")
    key = str(uuid.uuid4())
    payload = {"role": "TENANT", "reason": "QA verifier acceptance " + key,
               "contractReference": target_contract, "contractStatusConfirmed": False}
    expect(call(auth, "PATCH", role_path, payload, bearer=customer, key=key), 403, "customer forbidden")
    expect(call(auth, "PATCH", role_path, payload, bearer=owner), 400, "missing key")
    expect(call(auth, "PATCH", role_path, dict(payload, contractReference=denied_contract),
                bearer=owner, key=str(uuid.uuid4())), 409, "denied contract promotion")
    require(account().get("role") == "CUSTOMER" and history() == before, "negative request changed state")
    record("AUTH_NEGATIVE")
    # Mutation boundary: explicit acknowledgement and all prechecks must pass first.
    promoted = expect(call(auth, "PATCH", role_path, payload, bearer=owner, key=key), 200, "promotion")
    require(promoted.get("id") == target and promoted.get("role") == "TENANT" and
            promoted.get("status") == "ACTIVE", "promotion result")
    after = history()
    require(len(after) == len(before) + 1 and sum(
        row.get("previousRole") == "CUSTOMER" and row.get("newRole") == "TENANT" and
        row.get("contractReference") == target_contract and row.get("reason") == payload["reason"]
        and row.get("actorUserId") == owner_id for row in after) == 1, "single audit entry")
    record("PROMOTION")
    replay = expect(call(auth, "PATCH", role_path, payload, bearer=owner, key=key), 200, "replay")
    require(replay.get("id") == target and replay.get("role") == "TENANT" and history() == after, "replay audit")
    expect(call(auth, "PATCH", role_path, dict(payload, reason="different QA intent"),
                bearer=owner, key=key), 409, "changed replay")
    require(history() == after, "conflict changed audit")
    record("IDEMPOTENCY")
    expect(call(auth, "GET", "/api/users/me", bearer=customer), 401, "old customer token")
    fresh, fresh_id = login(auth, secret("QA_CUSTOMER_USERNAME"), secret("QA_CUSTOMER_PASSWORD"), "TENANT")
    require(fresh_id == target, "fresh identity")
    me = expect(call(auth, "GET", "/api/users/me", bearer=fresh), 200, "fresh session")
    require(me.get("id") == target and me.get("role") == "TENANT", "fresh role")
    record("TOKEN_REVOCATION")

def main():
    p = argparse.ArgumentParser(description=__doc__)
    for flag in ("auth", "rental", "backend-checkout", "backend-sha", "frontend-checkout",
                 "frontend-sha", "active-contract", "denied-contract", "evidence"):
        p.add_argument("--" + flag, required=True)
    p.add_argument("--denied-reason", required=True, choices=[
        "CONTRACT_NOT_ACTIVE", "ACTIVATION_NOT_CONFIRMED", "TENANT_IDENTITY_MISMATCH", "CONTRACT_NOT_FOUND"])
    args = p.parse_args()
    evidence = Path(args.evidence).resolve()
    # Refuse overwrites and avoid storing credentials, raw HTTP or tokens.
    results = []
    try:
        with evidence.open("x", encoding="utf-8") as out:
            report = {"backend_sha": args.backend_sha, "frontend_sha": args.frontend_sha,
                      "started_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
                      "cases": results, "status": "FAIL"}
            try:
                run(args, results)
                report["status"] = "PASS"
            except Failure as ex:
                report["failure"] = str(ex)
            except Exception as ex:
                report["failure"] = "Unexpected " + type(ex).__name__
            finally:
                out.write(json.dumps(report, indent=2) + "\n")
        print("Evidence SHA256:", hashlib.sha256(evidence.read_bytes()).hexdigest())
        print("Overall:", report["status"])
        return 0 if report["status"] == "PASS" else 1
    except FileExistsError:
        print("Evidence file already exists; refusing overwrite", file=sys.stderr)
        return 2

if __name__ == "__main__":
    sys.exit(main())
