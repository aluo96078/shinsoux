#!/usr/bin/env python3
"""Record HTTP fixtures from the provisioned ADR-0014 testbed into fixtures/server-source/.

  TESTBED=/tmp/shinsou-testbed python3 -I record_fixtures.py <repo>/fixtures/server-source

For every exchange it writes <server>/<name>.body (raw bytes) and an entry in <server>/index.json
with method, path, status and a short header allow-list. Before writing:
  * "http://127.0.0.1:<port>" becomes "http://<server>.fixture.lan" (a private-LAN name, so the
    replayed URLs exercise the same HTTP-on-LAN policy as a real self-hosted server);
  * every credential (API keys, OPDS/image keys, JWTs, refresh tokens, cookies) is replaced by a
    fixed placeholder, and the run fails if a known secret still appears anywhere.
"""

from __future__ import annotations

import base64
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

KEEP_HEADERS = ("content-type", "www-authenticate", "location", "content-length", "server")
PLACEHOLDERS: dict[str, str] = {}
# JSON fields whose values are credentials even when they rotate per request (Kavita refresh tokens).
SECRET_FIELDS = {"token", "refreshToken", "apiKey", "key", "password"}
# Shapes that must never survive into a fixture: JWTs and ASP.NET data-protection tokens.
# Percent-decoding levels the write guard reads a fixture at (a doubly encoded link included).
URL_DECODE_LEVELS = 3
LEAK_PATTERNS = [re.compile(rb"eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}"), re.compile(rb"CfDJ8[A-Za-z0-9_-]{20,}")]


def _escaped(value: str) -> str:
    """[value] as a JSON string writes it, quotes and backslashes escaped (without the quotes)."""
    return json.dumps(value, ensure_ascii=False)[1:-1]


def _strings(node):
    """Every key and string value of a decoded JSON document, as the reader gets them back."""
    if isinstance(node, dict):
        for key, value in node.items():
            yield key
            yield from _strings(value)
    elif isinstance(node, list):
        for value in node:
            yield from _strings(value)
    elif isinstance(node, str):
        yield node


def _form_unquote(data: bytes) -> bytes:
    """[data] as a form decoder reads it: `+` is a space, then `%XX` escapes decoded."""
    return urllib.parse.unquote_to_bytes(data.replace(b"+", b" "))


def _readings(data: bytes) -> list[bytes]:
    """[data] as written, and, when it is JSON, each string in it decoded: an escaped `\"` or
    `\u0041` hides a secret from a byte search, never from whoever reads the fixture. Then every
    form as a URL or a form reads it, at each level a server or proxy may decode, either way at
    each level (`%252B` read as a form, then as a URL): `%2F` in an echoed link is the `/` of an
    opaque credential to whoever follows it. Decoded as bytes, so a body that is not UTF-8 (an
    image, its metadata) keeps every byte it has, the escapes in it decoded too."""
    out = [data]
    try:
        parsed = json.loads(data.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError):
        pass
    else:
        out.extend(value.encode("utf-8") for value in _strings(parsed))
    level = set(out)
    seen = set(level)
    for _ in range(URL_DECODE_LEVELS):
        level = {decode(form) for form in level for decode in (urllib.parse.unquote_to_bytes, _form_unquote)} - seen
        seen |= level
    return list(seen)

def leaks(data: bytes) -> bool:
    return any(
        any(s.encode() in form or _escaped(s).encode() in form for s in PLACEHOLDERS)
        or any(pattern.search(form) for pattern in LEAK_PATTERNS)
        for form in _readings(data)
    )


def write_checked(path: Path, data: bytes) -> None:
    """Writes [data] only once it is known to hold no secret: a leaking artifact never reaches the disk."""
    if leaks(data):
        sys.exit(f"secret would leak into {path}; nothing was written")
    path.write_bytes(data)


def _encodings(value: str) -> list[str]:
    """[value] as written and as a URL or form encodes it, `/` kept or escaped, upper- or lower-case hex."""
    encoded = {urllib.parse.quote(value), urllib.parse.quote(value, safe=""),
               urllib.parse.quote_plus(value), urllib.parse.quote_plus(value, safe="")}
    lower = {re.sub(r"%[0-9A-F]{2}", lambda m: m.group(0).lower(), form) for form in encoded}
    return [value, *sorted(encoded | lower, key=len, reverse=True)]


def replace_secrets(text: str) -> str:
    """Every known secret in [text], as written or percent-encoded, replaced by its placeholder."""
    for value, placeholder in sorted(PLACEHOLDERS.items(), key=lambda kv: -len(kv[0])):
        for form in _encodings(value):
            text = text.replace(form, placeholder)
    return text


def redact_fields(node):
    if isinstance(node, dict):
        return {k: (f"REDACTED_{k.upper()}" if k in SECRET_FIELDS and isinstance(v, str)
                    and v not in PLACEHOLDERS.values() else redact_fields(v)) for k, v in node.items()}
    if isinstance(node, list):
        return [redact_fields(v) for v in node]
    return node


def secret(value: str | None, placeholder: str) -> None:
    if value:
        PLACEHOLDERS[value] = placeholder


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """A redirect is recorded as the 3xx it is, never followed: following it would copy the
    Authorization and X-API-Key headers to wherever it points."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):  # noqa: D102
        return None


OPENER = urllib.request.build_opener(_NoRedirect)


def http(method: str, url: str, body: object | None = None, basic: tuple[str, str] | None = None,
         headers: dict[str, str] | None = None) -> tuple[int, dict[str, str], bytes]:
    hdrs = dict(headers or {})
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        hdrs["Content-Type"] = "application/json"
    if basic:
        encoded = base64.b64encode(f"{basic[0]}:{basic[1]}".encode()).decode()
        # Known before anything is sent, so a response echoing either is scrubbed (or refused).
        secret(basic[1], "PASSWORD")
        secret(encoded, "BASIC_CREDENTIALS")
        hdrs["Authorization"] = "Basic " + encoded
    # From the headers as they are sent, so the whole `Basic …` value is known too.
    for name, value in hdrs.items():
        if name.lower() in ("authorization", "x-api-key"):
            secret(value, f"HEADER_{name.upper().replace('-', '_')}")
            scheme, _, credential = value.partition(" ")
            if name.lower() == "authorization" and credential and scheme.lower() != "basic":
                secret(credential.strip(), f"HEADER_{scheme.upper()}_CREDENTIAL")
    req = urllib.request.Request(url, data=data, method=method, headers=hdrs)
    try:
        with OPENER.open(req, timeout=60) as resp:
            return resp.status, {k.lower(): v for k, v in resp.headers.items()}, resp.read()
    except urllib.error.HTTPError as err:
        return err.code, {k.lower(): v for k, v in err.headers.items()}, err.read()


class Recorder:
    def __init__(self, out: Path, server: str, base: str) -> None:
        self.dir = out / server
        self.dir.mkdir(parents=True, exist_ok=True)
        self.server, self.base = server, base
        self.host = f"http://{server}.fixture.lan"
        self.entries: list[dict] = []

    def scrub(self, data: bytes) -> bytes:
        text_like = True
        try:
            text = data.decode("utf-8")
        except UnicodeDecodeError:
            text_like = False
        if not text_like:
            return data
        text = text.replace(self.base, self.host)
        try:
            parsed = json.loads(text)
        except json.JSONDecodeError:
            parsed = None
        if isinstance(parsed, (dict, list, str)):
            text = json.dumps(redact_fields(parsed), indent=1, ensure_ascii=False)
        # Also as a JSON string writes it (a password with a quote in it is escaped there): the
        # document was just written back with ensure_ascii=False, so `\u00e9` is `é` again.
        for value, placeholder in sorted(PLACEHOLDERS.items(), key=lambda kv: -len(kv[0])):
            text = text.replace(_escaped(value), placeholder)
        return replace_secrets(text).encode("utf-8")

    def record(self, name: str, method: str, path: str, body: object | None = None, *,
               basic: tuple[str, str] | None = None, headers: dict[str, str] | None = None,
               note: str = "", keep_body: bool = True) -> tuple[int, dict[str, str], bytes]:
        status, resp_headers, payload = http(method, self.base + path, body, basic, headers)
        auth = "basic" if basic else ("header" if headers else "none")
        entry = {
            "name": name,
            "method": method,
            "path": self.scrub(path.encode()).decode(),
            "auth": auth,
            "status": status,
            "headers": {k: self.scrub(v.encode()).decode() for k, v in resp_headers.items() if k in KEEP_HEADERS},
            "bodyBytes": len(payload),
        }
        if body is not None:
            entry["requestBody"] = json.loads(self.scrub(json.dumps(body).encode()))
        if note:
            entry["note"] = note
        if keep_body:
            write_checked(self.dir / f"{name}.body", self.scrub(payload))
            entry["body"] = f"{name}.body"
        self.entries.append(entry)
        return status, resp_headers, payload

    def finish(self) -> None:
        write_checked(self.dir / "index.json", (json.dumps({"server": self.server, "host": self.host,
                                                             "exchanges": self.entries}, indent=2) + "\n").encode())


def find(items, key, value):
    return next(item for item in items if item[key] == value)


def record_komga(out: Path, c: dict) -> None:
    r = Recorder(out, "komga", c["baseUrl"])
    basic = (c["email"], c["password"])
    secret(c["apiKey"], "KOMGA_API_KEY")
    key = {"X-API-Key": c["apiKey"]}
    r.record("claim-unauthenticated", "GET", "/api/v1/claim", note="Komga signature probe; no auth needed")
    r.record("libraries-unauthenticated", "GET", "/api/v1/libraries")
    r.record("actuator-info", "GET", "/actuator/info", basic=basic)
    r.record("libraries", "GET", "/api/v1/libraries", headers=key)
    _, _, series_raw = r.record("series", "GET", "/api/v1/series?size=20", headers=key)
    series = json.loads(series_raw)["content"]
    pixel = find(series, "name", "Pixel Tales")["id"]
    vector = find(series, "name", "Vector Pages")["id"]
    chronicle = find(series, "name", "Sample Chronicle")["id"]
    r.record("series-search", "GET", "/api/v1/series?search=pixel&size=20", headers=key)
    r.record("series-detail", "GET", f"/api/v1/series/{pixel}", headers=key)
    _, _, books_raw = r.record("series-books", "GET", f"/api/v1/series/{pixel}/books?size=50&sort=metadata.numberSort,asc", headers=key)
    book = json.loads(books_raw)["content"][0]["id"]
    _, _, pdf_raw = r.record("pdf-series-books", "GET", f"/api/v1/series/{vector}/books?size=50", headers=key)
    pdf_book = json.loads(pdf_raw)["content"][0]["id"]
    _, _, epub_raw = r.record("epub-series-books", "GET", f"/api/v1/series/{chronicle}/books?size=50", headers=key)
    epub_book = json.loads(epub_raw)["content"][0]["id"]
    r.record("book-pages", "GET", f"/api/v1/books/{book}/pages", headers=key)
    r.record("book-page-1", "GET", f"/api/v1/books/{book}/pages/1", headers=key, note="REST pages are 1-based")
    r.record("book-page-0", "GET", f"/api/v1/books/{book}/pages/0", headers=key, note="0 is rejected")
    r.record("pdf-book-pages", "GET", f"/api/v1/books/{pdf_book}/pages", headers=key)
    r.record("pdf-page-1-accept-any", "GET", f"/api/v1/books/{pdf_book}/pages/1", headers={**key, "Accept": "*/*"},
             keep_body=False, note="with Accept: */* a PDF page comes back as a one-page PDF")
    r.record("pdf-page-1-accept-image", "GET", f"/api/v1/books/{pdf_book}/pages/1",
             headers={**key, "Accept": "image/jpeg"}, keep_body=False, note="rendered to JPEG by the server")
    r.record("read-progress-patch", "PATCH", f"/api/v1/books/{book}/read-progress", {"page": 2, "completed": False}, headers=key)
    r.record("book-detail", "GET", f"/api/v1/books/{book}", headers=key)
    r.record("opds1-catalog", "GET", "/opds/v1.2/catalog", headers=key)
    r.record("opds1-search-description", "GET", "/opds/v1.2/search", headers=key)
    r.record("opds1-series", "GET", f"/opds/v1.2/series/{pixel}", headers=key,
             note="pse:count, pse:lastRead (Komga writes its 1-based REST page number), pageNumber 0-based")
    r.record("opds1-latest-books", "GET", "/opds/v1.2/books/latest", headers=key, note="book entries carry no series link")
    r.record("opds1-pse-page-0", "GET", f"/opds/v1.2/books/{book}/pages/0", headers=key)
    r.record("opds1-pse-page-out-of-range", "GET", f"/opds/v1.2/books/{book}/pages/4", headers=key)
    r.record("opds2-catalog", "GET", "/opds/v2/catalog", headers=key)
    r.record("opds2-series-epub", "GET", f"/opds/v2/series/{chronicle}", headers=key, note="belongsTo.series with position and links")
    r.record("opds2-series-comic", "GET", f"/opds/v2/series/{pixel}", headers=key)
    r.record("opds2-divina-manifest", "GET", f"/opds/v2/books/{book}/manifest", headers=key)
    r.record("opds2-auth-document", "GET", "/opds/v2/auth", headers=key)
    r.record("epub-file", "GET", f"/api/v1/books/{epub_book}/file", headers=key, keep_body=False)
    r.finish()


def record_kavita(out: Path, c: dict) -> None:
    r = Recorder(out, "kavita", c["baseUrl"])
    secret(c["apiKey"], "KAVITA_API_KEY")
    secret(c["opdsKey"], "KAVITA_OPDS_KEY")
    secret(c["imageOnlyKey"], "KAVITA_IMAGE_KEY")
    status, _, raw = http("POST", c["baseUrl"] + f"/api/Plugin/authenticate?apiKey={c['apiKey']}&pluginName=ShinsouX")
    auth = json.loads(raw)
    secret(auth["token"], "KAVITA_JWT")
    secret(auth["refreshToken"], "KAVITA_REFRESH_TOKEN")
    for k in auth.get("authKeys") or []:
        secret(k["key"], f"KAVITA_KEY_{k['name'].upper().replace('-', '_')}")
    bearer = {"Authorization": f"Bearer {auth['token']}"}
    r.record("health", "GET", "/api/health", note="Kavita signature probe; plain text Ok")
    r.record("libraries-unauthenticated", "GET", "/api/Library/libraries")
    r.record("plugin-authenticate", "POST", f"/api/Plugin/authenticate?apiKey={c['apiKey']}&pluginName=ShinsouX",
             note="API key -> JWT; response also lists the opds and image-only auth keys")
    r.record("libraries", "GET", "/api/Library/libraries", headers=bearer)
    filt = {"statements": [], "combination": 1, "sortOptions": {"sortField": 1, "isAscending": True}, "limitTo": 0}
    _, _, series_raw = r.record("series-v2", "POST", "/api/Series/v2?PageNumber=1&PageSize=20", filt, headers=bearer)
    series = json.loads(series_raw)
    pixel = find(series, "name", "Pixel Tales")
    saga = find(series, "name", "Synthetic Saga")
    vector = find(series, "name", "Vector Pages")
    r.record("series-detail", "GET", f"/api/Series/{pixel['id']}", headers=bearer)
    _, _, vols_raw = r.record("volumes-chapters", "GET", f"/api/Series/volumes?seriesId={pixel['id']}", headers=bearer,
                              note="loose chapters sit in a volume numbered -100000")
    r.record("volumes-volume-only", "GET", f"/api/Series/volumes?seriesId={saga['id']}", headers=bearer,
             note="volume-only files are chapters numbered -100000")
    chapter = json.loads(vols_raw)[0]["chapters"][0]
    r.record("chapter-info", "GET", f"/api/Reader/chapter-info?chapterId={chapter['id']}", headers=bearer)
    r.record("reader-image-page-0", "GET", f"/api/Reader/image?chapterId={chapter['id']}&page=0&apiKey={c['imageOnlyKey']}",
             note="0-based; image-only key is enough; no progress side effect")
    r.record("reader-image-bearer-only", "GET", f"/api/Reader/image?chapterId={chapter['id']}&page=0", headers=bearer,
             note="the image endpoint ignores the bearer token")
    _, _, vvols = http("GET", c["baseUrl"] + f"/api/Series/volumes?seriesId={vector['id']}", headers=bearer)
    pdf_chapter = json.loads(vvols)[0]["chapters"][0]["id"]
    r.record("reader-image-pdf", "GET", f"/api/Reader/image?chapterId={pdf_chapter}&page=0&apiKey={c['imageOnlyKey']}",
             note="PDF pages are not rendered server-side")
    r.record("progress-get", "GET", f"/api/Reader/get-progress?chapterId={chapter['id']}", headers=bearer)
    r.record("progress-post", "POST", "/api/Reader/progress",
             {"volumeId": chapter["volumeId"], "chapterId": chapter["id"], "pageNum": 2,
              "seriesId": pixel["id"], "libraryId": pixel["libraryId"]}, headers=bearer)
    r.record("want-to-read", "POST", "/api/want-to-read/v2?PageNumber=1&PageSize=20",
             {"statements": [], "combination": 1, "limitTo": 0}, headers=bearer)
    r.record("opds-root", "GET", f"/api/opds/{c['opdsKey']}", note="Content-Type application/xml; relative hrefs")
    r.record("opds-series", "GET", f"/api/opds/{c['opdsKey']}/series/{pixel['id']}",
             note="PSE attributes use the p5: prefix; titles carry a progress glyph; key in every URL")
    r.finish()


def record_suwayomi(out: Path, c: dict) -> None:
    r = Recorder(out, "suwayomi", c["baseUrl"])
    basic = (c["username"], c["password"])

    def gql(name: str, query: str, note: str = ""):
        return r.record(name, "POST", "/api/graphql", {"query": query}, basic=basic, note=note)

    r.record("graphql-unauthenticated", "POST", "/api/graphql", {"query": "{ aboutServer { name } }"},
             note="404 with WWW-Authenticate: Basic, not 401")
    gql("about-server", "{ aboutServer { name version buildType } }")
    gql("library", "{ mangas(condition:{inLibrary:true}) { nodes { id title thumbnailUrl status } } categories { nodes { id name } } }")
    gql("chapters", "{ chapters(condition:{mangaId:1}) { nodes { id name chapterNumber sourceOrder isRead lastPageRead pageCount } } }")
    _, _, pages_raw = gql("fetch-chapter-pages", "mutation { fetchChapterPages(input:{chapterId:1}) { pages chapter { pageCount } } }",
                          note="pages are server-relative REST URLs")
    first = json.loads(pages_raw)["data"]["fetchChapterPages"]["pages"][0]
    r.record("page-0", "GET", first, basic=basic)
    gql("update-progress", "mutation { updateChapter(input:{id:1, patch:{lastPageRead:2}}) { chapter { id lastPageRead isRead } } }")
    r.finish()


def record_opds_only(out: Path, name: str, c: dict, paths: list[tuple[str, str, str]]) -> None:
    r = Recorder(out, name, c["baseUrl"])
    basic = (c["username"], c["password"]) if "username" in c else None
    for fixture, path, note in paths:
        r.record(fixture, "GET", path, basic=basic, note=note)
    r.finish()


def main() -> None:
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    out = Path(sys.argv[1])
    creds = json.loads((Path(os.environ.get("TESTBED", "/tmp/shinsou-testbed")) / "credentials.json").read_text())
    record_komga(out, creds["komga"])
    record_kavita(out, creds["kavita"])
    record_suwayomi(out, creds["suwayomi"])
    record_opds_only(out, "codex", creds["codex"], [
        ("opds1-root", "/opds/v1.2/", "navigation; sort options appear as entries in acquisition feeds"),
        ("opds1-series", "/opds/v1.2/series/1?topCollection=series", "multi-line attributes; PSE type says jpeg"),
        ("pse-page-0", "/opds/bin/c/1/0/page.jpg", "Content-Type image/jpeg but the bytes are PNG"),
        ("pse-page-out-of-range", "/opds/bin/c/1/4/page.jpg", ""),
        ("opds2-root", "/opds/v2.0/", ""),
    ])
    _, _, stump_series = http("GET", creds["stump"]["baseUrl"] + "/opds/v1.2/series",
                              basic=(creds["stump"]["username"], creds["stump"]["password"]))
    pixel = re.search(rb"<title>Pixel Tales</title>\s*<id>([^<]+)</id>", stump_series)
    stump_paths = [
        ("opds1-catalog", "/opds/v1.2/catalog", ""),
        ("opds1-series-list", "/opds/v1.2/series", ""),
    ]
    if pixel:
        stump_paths.append(("opds1-series", f"/opds/v1.2/series/{pixel.group(1).decode()}", "pageNumber is 0-based (?zero_based=true)"))
    record_opds_only(out, "stump", creds["stump"], stump_paths)
    record_opds_only(out, "ubooquity", creds["ubooquity"], [
        ("opds-root", "/opds-comics/", "text/xml"),
        ("opds-folder", "/opds/comics/8/?displayFiles=true", "advertises PSE with {maxWidth}"),
        ("pse-broken", "/opds/comicreader/13?page=0&width=400", "PSE stream returns the catalog XML instead of an image"),
    ])
    # Each artifact was checked before it was written; this also catches a secret learned after a
    # file was written, and anything left in [out] from before.
    leaked = [p for p in out.rglob("*") if p.is_file() and leaks(p.read_bytes())]
    if leaked:
        sys.exit(f"secret leaked into {leaked}")
    print(f"recorded fixtures into {out}")


if __name__ == "__main__":
    main()
