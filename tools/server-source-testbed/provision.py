#!/usr/bin/env python3
"""Provision the ADR-0014 testbed servers started by compose.yaml.

Creates a fixture account on every server, adds the synthetic library, triggers scans and writes
the resulting credentials to $TESTBED/credentials.json (mode 0600, never commit it).

  TESTBED=/tmp/shinsou-testbed python3 -I provision.py [--engine podman|docker]

Every step encodes a quirk found during P0 (see docs/reports/0014-server-source-p0.md).
"""

from __future__ import annotations

import base64
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

USER, EMAIL, PASSWORD = "fixture", "fixture@example.invalid", "fixture-pass"
KAVITA_PASSWORD = "Fixture-pass1"  # Kavita requires an upper-case letter and a digit.
PROJECT = "shinsou-server-source-testbed"


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """A redirect comes back as the 3xx it is, never followed: following it would copy the
    Authorization header (the fixture password, a bearer token) to wherever it points. Kept here
    and in record_fixtures.py alike: `python3 -I` puts neither script's directory on the path."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):  # noqa: D102
        return None


OPENER = urllib.request.build_opener(_NoRedirect)


def request(method: str, url: str, body: object | None = None, headers: dict[str, str] | None = None,
            basic: tuple[str, str] | None = None, raw: bool = False):
    data = None
    hdrs = dict(headers or {})
    if body is not None:
        data = json.dumps(body).encode()
        hdrs["Content-Type"] = "application/json"
    if basic:
        hdrs["Authorization"] = "Basic " + base64.b64encode(f"{basic[0]}:{basic[1]}".encode()).decode()
    req = urllib.request.Request(url, data=data, method=method, headers=hdrs)
    try:
        with OPENER.open(req, timeout=60) as resp:
            payload = resp.read()
            cookie = resp.headers.get("Set-Cookie")
            status = resp.status
    except urllib.error.HTTPError as err:
        payload, cookie, status = err.read(), None, err.code
    if raw:
        return status, payload, cookie
    try:
        return status, json.loads(payload or b"null")
    except json.JSONDecodeError:
        return status, payload.decode(errors="replace")


def wait_for(url: str, ok=(200, 401, 404), attempts: int = 60) -> None:
    for _ in range(attempts):
        try:
            status, _ = request("GET", url)
            if status in ok:
                return
        except (urllib.error.URLError, ConnectionError, TimeoutError):
            pass
        time.sleep(3)
    sys.exit(f"timed out waiting for {url}")


def container(name: str) -> str:
    return f"{PROJECT}_{name}_1"


def provision_komga() -> dict:
    base = "http://127.0.0.1:25600"
    wait_for(f"{base}/api/v1/claim")
    _, claim = request("GET", f"{base}/api/v1/claim")
    if not claim.get("isClaimed"):
        request("POST", f"{base}/api/v1/claim", headers={"X-Komga-Email": EMAIL, "X-Komga-Password": PASSWORD})
    auth = (EMAIL, PASSWORD)
    _, libs = request("GET", f"{base}/api/v1/libraries", basic=auth)
    names = {lib["name"] for lib in libs}
    for name, root in (("Manga", "/library/manga"), ("Books", "/library/books")):
        if name not in names:
            request("POST", f"{base}/api/v1/libraries", {"name": name, "root": root}, basic=auth)
    _, key = request("POST", f"{base}/api/v2/users/me/api-keys", {"comment": f"shinsou-fixture-{int(time.time())}"}, basic=auth)
    _, info = request("GET", f"{base}/actuator/info", basic=auth)
    return {"baseUrl": base, "email": EMAIL, "password": PASSWORD, "apiKey": key["key"],
            "version": info["build"]["version"]}


def provision_kavita() -> dict:
    base = "http://127.0.0.1:5000"
    wait_for(f"{base}/api/health")
    status, reg = request("POST", f"{base}/api/Account/register",
                          {"username": USER, "email": EMAIL, "password": KAVITA_PASSWORD})
    if status != 200:
        _, reg = request("POST", f"{base}/api/Account/login", {"username": USER, "password": KAVITA_PASSWORD})
    token = reg["token"]
    bearer = {"Authorization": f"Bearer {token}"}
    _, libs = request("GET", f"{base}/api/Library/libraries", headers=bearer)
    names = {lib["name"] for lib in libs}
    # type: 0 Manga, 2 Book. fileGroupTypes: 1 archive, 2 epub, 3 pdf, 4 images.
    # metadataProvider must be 3 for these library types on 0.9.x (0, 1 and 2 are rejected).
    for name, kind, folder in (("Manga", 0, "/library/manga"), ("Books", 2, "/library/books")):
        if name not in names:
            request("POST", f"{base}/api/Library/create",
                    {"name": name, "type": kind, "folders": [folder], "fileGroupTypes": [1, 2, 3, 4],
                     "excludePatterns": [], "metadataProvider": 3}, headers=bearer)
    _, libs = request("GET", f"{base}/api/Library/libraries", headers=bearer)
    for lib in libs:
        request("POST", f"{base}/api/Library/scan?libraryId={lib['id']}&force=true", headers=bearer)
    keys = {k["name"]: k["key"] for k in reg.get("authKeys", [])}
    return {"baseUrl": base, "username": USER, "password": KAVITA_PASSWORD, "apiKey": reg["apiKey"],
            "opdsKey": keys.get("opds"), "imageOnlyKey": keys.get("image-only"), "version": reg.get("kavitaVersion")}


def provision_suwayomi() -> dict:
    base = "http://127.0.0.1:4567"
    auth = (USER, PASSWORD)
    wait_for(f"{base}/api/graphql", ok=(200, 400, 404, 405))

    def gql(query: str):
        return request("POST", f"{base}/api/graphql", {"query": query}, basic=auth)[1]

    about = gql("{ aboutServer { name version buildType } }")["data"]["aboutServer"]
    mangas = gql('mutation { fetchSourceManga(input:{source:"0", type: POPULAR, page:1}) { mangas { id } } }')
    for manga in mangas["data"]["fetchSourceManga"]["mangas"]:
        gql(f"mutation {{ updateManga(input:{{id:{manga['id']}, patch:{{inLibrary:true}}}}) {{ manga {{ id }} }} }}")
        gql(f"mutation {{ fetchChapters(input:{{mangaId:{manga['id']}}}) {{ chapters {{ id }} }} }}")
    return {"baseUrl": base, "username": USER, "password": PASSWORD, "version": about["version"]}


def provision_codex(engine: str) -> dict:
    base = "http://127.0.0.1:9810"
    wait_for(f"{base}/opds/v1.2/")
    script = (
        "import os, django\n"
        "os.environ.setdefault('DJANGO_SETTINGS_MODULE','codex.settings')\n"
        "django.setup()\n"
        "from django.contrib.auth.models import User\n"
        "from codex.models import Library\n"
        f"u,_=User.objects.get_or_create(username='{USER}')\n"
        f"u.set_password('{PASSWORD}'); u.is_staff=True; u.is_superuser=True; u.save()\n"
        "Library.objects.get_or_create(path='/comics')\n"
    )
    # Codex resolves its database from the working directory unless CODEX_CONFIG_DIR is set.
    subprocess.run([engine, "exec", "-i", "-e", "CODEX_CONFIG_DIR=/config", "-w", "/tmp", container("codex"),
                    "/opt/codex/bin/python3", "-"], input=script.encode(), check=True)
    subprocess.run([engine, "restart", container("codex")], check=True, stdout=subprocess.DEVNULL)
    wait_for(f"{base}/opds/v1.2/")
    return {"baseUrl": base, "username": USER, "password": PASSWORD}


def provision_stump() -> dict:
    base = "http://127.0.0.1:10801"
    wait_for(f"{base}/api/v2/ping")
    request("POST", f"{base}/api/v2/auth/register", {"username": USER, "password": PASSWORD})
    _, _, cookie = request("POST", f"{base}/api/v2/auth/login", {"username": USER, "password": PASSWORD}, raw=True)
    headers = {"Cookie": cookie.split(";", 1)[0]} if cookie else {}
    request("POST", f"{base}/api/graphql",
            {"query": 'mutation { createLibrary(input:{name:"Manga", path:"/data/manga"}) { id } }'}, headers=headers)
    return {"baseUrl": base, "username": USER, "password": PASSWORD}


def provision_ubooquity(engine: str, testbed: Path) -> dict:
    # Ubooquity 3 reads preferences-2.json; OPDS is off by default. The library is anonymous.
    prefs = testbed / "data" / "ubooquity" / "preferences-2.json"
    wait_for("http://127.0.0.1:2202/", ok=(200, 404, 500))
    for _ in range(20):
        if prefs.exists():
            break
        time.sleep(3)
    subprocess.run([engine, "stop", container("ubooquity")], check=True, stdout=subprocess.DEVNULL)
    text = prefs.read_text()
    text = text.replace('"isOpdsProviderEnabled" : false', '"isOpdsProviderEnabled" : true')
    text = text.replace('"reverseProxyPrefix" : "ubooquity"', '"reverseProxyPrefix" : ""')
    prefs.write_text(text)
    subprocess.run([engine, "start", container("ubooquity")], check=True, stdout=subprocess.DEVNULL)
    wait_for("http://127.0.0.1:2202/opds-comics/", ok=(200,))
    return {"baseUrl": "http://127.0.0.1:2202"}


def main() -> None:
    engine = "podman"
    if "--engine" in sys.argv:
        engine = sys.argv[sys.argv.index("--engine") + 1]
    testbed = Path(os.environ.get("TESTBED", "/tmp/shinsou-testbed"))
    creds = {
        "komga": provision_komga(),
        "kavita": provision_kavita(),
        "suwayomi": provision_suwayomi(),
        "codex": provision_codex(engine),
        "stump": provision_stump(),
        "ubooquity": provision_ubooquity(engine, testbed),
    }
    out = testbed / "credentials.json"
    out.write_text(json.dumps(creds, indent=2))
    out.chmod(0o600)
    print(f"provisioned; credentials in {out}")


if __name__ == "__main__":
    main()
