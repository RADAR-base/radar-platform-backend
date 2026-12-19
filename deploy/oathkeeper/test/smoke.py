#!/usr/bin/env python3
"""Smoke test of deploy/oathkeeper/platform-backend.yaml. Run through smoke.sh.

Real: Oathkeeper v26.2.0 (the rules file, upstreams rewritten to this host), Hydra v2.2.0, Keto v26.2.0 with the RADAR
OPL, and the delegate-api jar. Stubs (this process): MP (47237), user-service (47238, behind Oathkeeper's
user-service rules, records what it receives) and project/config/data-sources services (47239, behind their rules).
Prints `ok`/`FAIL` per case; exit status 1 if any case failed."""
import base64, http.cookiejar, json, os, subprocess, sys, threading, time, urllib.error, urllib.parse, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

H = "http://127.0.0.1"
GW, OK_API, HYDRA, HYDRA_ADM, KETO_R, KETO_W = f"{H}:47231", f"{H}:47232", f"{H}:47233", f"{H}:47234", f"{H}:47235", f"{H}:47236"
DELEGATE = f"{H}:47230"
MP_PORT, US_PORT, SVC_PORT = 47237, 47238, 47239
TMP, JAR = os.environ["SMOKE_TMP"], os.environ["DELEGATE_JAR"]
D = "/api/v2/delegate"
SPACE_NAME = "my study's 2"
SPACE_PATH = urllib.parse.quote(SPACE_NAME, safe="'")  # my%20study's%202, as SEP UI's encodeURIComponent sends it

failures, statuses = [], []
seen_us = []  # what the user-service stub received: (method, path, id_token claims, authorization, body)
seen_mp = []  # Authorization headers MP got
seen_svc = []  # project/config/data-sources stub: (method, path, id_token claims)


def b64url(data):
    return base64.urlsafe_b64encode(data if isinstance(data, bytes) else data.encode()).rstrip(b"=").decode()


def claims(authorization):
    try:
        part = authorization.split(" ", 1)[1].split(".")[1]
        return json.loads(base64.urlsafe_b64decode(part + "=" * (-len(part) % 4)))
    except Exception:
        return None


def call(method, url, token=None, body=None, headers=None, jar=None):
    h = dict(headers or {})
    if token is not None:
        h["Authorization"] = token if " " in token else f"Bearer {token}"
    data = None
    if body is not None:
        data = body.encode() if isinstance(body, str) else json.dumps(body).encode()
        h.setdefault("Content-Type", "application/json")

    class NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, *a, **k):
            return None

    opener = urllib.request.build_opener(NoRedirect, urllib.request.HTTPCookieProcessor(jar if jar is not None else http.cookiejar.CookieJar()))
    try:
        r = opener.open(urllib.request.Request(url, data=data, headers=h, method=method), timeout=30)
    except urllib.error.HTTPError as e:
        r = e
    except Exception as e:
        return 0, str(e), {}
    text = r.read().decode(errors="replace")
    status = r.status if hasattr(r, "status") else r.code
    if url.startswith(GW):
        statuses.append((status, method, url))
    return status, text, dict(r.headers)


def check(name, ok, detail=""):
    print(f"{'ok  ' if ok else 'FAIL'}  {name}" + ("" if ok else f" :: {detail}"), flush=True)
    if not ok:
        failures.append(name)


def expect(name, want, method, path, token=None, body=None, contains=None, base=GW, headers=None):
    status, text, _ = call(method, base + path, token, body, headers)
    ok = status == want and (contains is None or contains in text)
    check(f"{want} {method} {path} {name}", ok, f"got {status}: {text[:200]}")
    return text


# ---------------- stubs ----------------
def project_dto(i, name, status, attributes=None):
    return {"id": i, "projectName": name, "description": "d", "location": "l", "projectStatus": status,
            "attributes": attributes or {}, "sourceTypes": [], "organizationName": "org1"}


MP_PROJECTS = [project_dto(1, "p1", "ONGOING", {"tags": "sleep,covid"}), project_dto(2, "p2", "ONGOING"),
               project_dto(3, SPACE_NAME, None), project_dto(4, "ended", "ENDED")]


def listed_project(i):
    e = []
    return {"projectId": str(i), "name": f"n{i}", "description": "", "status": "", "startDate": "", "endDate": "", "location": "",
            "population": {"ageRange": {"min": 0, "max": 0}, "maxParticipants": 0}, "domain": {"area": "", "keywords": e},
            "eligibility": {"inclusion": e, "exclusion": e},
            "design": {"phases": e, "measurements": e, "intervention": {"description": "", "deliveryModes": e}, "outcomes": {"primary": e, "secondary": e}},
            "technology": {"devices": e, "dataTypes": e, "frequency": "", "notes": None}, "analysis": {"features": e, "visualizations": e},
            "contact": {"email": "", "resources": e}}


class Stub(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def send(self, code, obj):
        b = (obj if isinstance(obj, str) else json.dumps(obj)).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def body(self):
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(n).decode() if n else ""

    def handle_any(self):
        port, path, body = self.server.server_address[1], self.path, self.body()
        auth = self.headers.get("Authorization") or ""
        if port == MP_PORT:
            seen_mp.append(auth)
            return self.send(200, MP_PROJECTS) if path == "/api/projects" and auth.startswith("Bearer ") else self.send(404, {})
        if port == US_PORT:
            seen_us.append((self.command, path, claims(auth), auth, body, self.headers.get("X-Forwarded-Access-Token")))
            parts = urllib.parse.urlparse(path).path.split("/")
            if self.command == "GET" and parts[-1] == "participants":
                project = urllib.parse.unquote(parts[-2])
                return self.send(200, [{"id": f"k-{project}", "projectId": project, "name": "n", "email": "e", "status": "ACTIVATED",
                                        "studyGroup": "", "enrollmentDate": "", "dateOfBirth": None, "personName": None}])
            return self.send(201 if self.command == "POST" else 200, [] if self.command == "GET" else {})
        # project-service, config-service, data-sources-service
        seen_svc.append((self.command, path, claims(auth)))
        if path == "/project-service/projects":
            return self.send(200, [listed_project(1), listed_project(2)])
        if path.startswith("/project-service/projects/") and path.count("/") == 3:
            return self.send(200, listed_project(int(path.rsplit("/", 1)[1])))
        return self.send(200, [] if path.endswith(("/groups", "/participants")) else {"path": path})

    do_GET = do_POST = do_PUT = do_DELETE = handle_any


# ---------------- Hydra, Keto ----------------
def hydra_clients():
    def cc(cid, aud, scope, method):
        return {"client_id": cid, "client_secret": "smoke-secret", "grant_types": ["client_credentials"], "audience": [aud],
                "scope": scope, "token_endpoint_auth_method": method}
    clients = [dict(cc("delegate-api", "res_ManagementPortal", "PROJECT.READ", "client_secret_basic"), audience=["res_ManagementPortal", "platform-backend"]),
               cc("agent", "platform-backend", "read", "client_secret_post"),
               {"client_id": "web", "client_secret": "smoke-secret", "grant_types": ["authorization_code"], "response_types": ["code"],
                "redirect_uris": ["http://localhost:9/cb"], "audience": ["platform-backend"], "scope": "openid",
                "token_endpoint_auth_method": "client_secret_post"}]
    for c in clients:
        call("DELETE", f"{HYDRA_ADM}/admin/clients/{c['client_id']}")
        s, t, _ = call("POST", f"{HYDRA_ADM}/admin/clients", body=c)
        assert s == 201, (s, t)


def client_token(cid):
    s, t, _ = call("POST", f"{HYDRA}/oauth2/token", headers={"Content-Type": "application/x-www-form-urlencoded"},
                   body=f"grant_type=client_credentials&client_id={cid}&client_secret=smoke-secret&audience=platform-backend&scope=read")
    assert s == 200, (s, t)
    return json.loads(t)["access_token"]


def user_token(user_name):
    """Authorization-code flow with login and consent accepted through Hydra's admin API; user_name as MP login."""
    jar, enc = http.cookiejar.CookieJar(), urllib.parse.quote
    fix = lambda u: u.replace("http://hydra:4444", HYDRA)
    loc = lambda h: h.get("Location") or h.get("location") or ""
    cb = enc("http://localhost:9/cb", safe="")
    _, _, h = call("GET", f"{HYDRA}/oauth2/auth?client_id=web&response_type=code&scope=openid&state=state-12345678&audience=platform-backend&redirect_uri={cb}", jar=jar)
    lc = loc(h).split("login_challenge=")[1].split("&")[0]
    _, t, _ = call("PUT", f"{HYDRA_ADM}/admin/oauth2/auth/requests/login/accept?login_challenge={lc}", body={"subject": f"kratos-{user_name}"}, jar=jar)
    _, _, h = call("GET", fix(json.loads(t)["redirect_to"]), jar=jar)
    cc = loc(h).split("consent_challenge=")[1].split("&")[0]
    _, t, _ = call("PUT", f"{HYDRA_ADM}/admin/oauth2/auth/requests/consent/accept?consent_challenge={cc}", jar=jar,
                   body={"grant_scope": ["openid"], "grant_access_token_audience": ["platform-backend"], "session": {"access_token": {"user_name": user_name}}})
    _, _, h = call("GET", fix(json.loads(t)["redirect_to"]), jar=jar)
    code = loc(h).split("code=")[1].split("&")[0]
    s, t, _ = call("POST", f"{HYDRA}/oauth2/token", headers={"Content-Type": "application/x-www-form-urlencoded"},
                   body=f"grant_type=authorization_code&code={code}&client_id=web&client_secret=smoke-secret&redirect_uri={cb}")
    assert s == 200, (s, t)
    return json.loads(t)["access_token"]


def tuple_(ns, obj, rel, subject):
    s, t, _ = call("PUT", f"{KETO_W}/admin/relation-tuples", body={"namespace": ns, "object": obj, "relation": rel, "subject_id": subject})
    assert s in (200, 201), (s, t)


def forged(payload, kid):
    """An RS256 JWT signed by a key nobody trusts (openssl), claiming whatever we like."""
    key = f"{TMP}/attacker.pem"
    if not os.path.exists(key):
        subprocess.run(["openssl", "genrsa", "-out", key, "2048"], check=True, capture_output=True)
    signing_input = b64url(json.dumps({"alg": "RS256", "typ": "JWT", "kid": kid})) + "." + b64url(json.dumps(payload))
    sig = subprocess.run(["openssl", "dgst", "-sha256", "-sign", key], input=signing_input.encode(), check=True, capture_output=True).stdout
    return signing_input + "." + b64url(sig)


def wait_for(what, f, secs=90):
    end = time.time() + secs
    while time.time() < end:
        try:
            if f():
                return
        except Exception:
            pass
        time.sleep(0.7)
    raise SystemExit(f"timeout waiting for {what}")


# ---------------- cases ----------------
def run():
    T = {n: user_token(n) for n in ["alice", "carol", "root"]}
    agent = client_token("agent")
    alice = T["alice"]
    now = int(time.time())

    print("# deny by default: unknown paths, other services, health, wrong methods", flush=True)
    expect("unknown path", 404, "GET", "/nope", alice)
    expect("unknown path", 404, "GET", "/", None)
    expect("unknown /api/v2 path", 404, "GET", "/api/v2/other/thing", alice)
    expect("unknown delegate path", 404, "GET", f"{D}/admin", alice)
    for p in ("/project-service/health", "/config-service/health", "/data-sources-service/health", "/project-service/other",
              "/config-service/projects/p1/other", "/data-sources-service/projects/p1/sources"):
        expect("internal service path not routed", 404, "GET", p, alice)
    expect("internal service, wrong method", 404, "DELETE", "/project-service/projects/1", alice)
    expect("internal service, no token", 401, "GET", "/project-service/projects")
    expect("delegate health not routed", 404, "GET", f"{D}/health")
    expect("delegate health not routed", 404, "GET", f"{D}/health/status")
    expect("user-service health not routed (no overlapping rule: never 500)", 404, "GET", "/user-service/health")
    expect("user-service unknown path", 404, "GET", "/user-service/project/p1/other", alice)
    expect("user-service no catch-all", 404, "GET", "/user-service/anything", alice)
    expect("wrong method", 404, "PATCH", f"{D}/users", alice, {})
    expect("wrong method", 404, "DELETE", f"{D}/users/x", alice)
    expect("wrong method", 404, "POST", f"{D}/projects/p1/status", None, {})
    expect("wrong method", 404, "DELETE", "/user-service/project/p1/user/x", alice)
    expect("near miss", 404, "GET", f"{D}/projects/p1/status/x")
    expect("path parameter with ; refused", 404, "GET", f"{D}/projects/p1;x/status", alice)
    expect("path parameter with ; refused (user-service)", 404, "GET", "/user-service/project/p1;x/users", alice)
    expect("near miss", 404, "GET", f"{D}/users/a/b", alice)

    print("# /api/internal (SEP UI auth app) is never routed", flush=True)
    for m, p in [("GET", "/api/internal/session"), ("POST", "/api/internal/study/p1/join"), ("GET", "/study/auth/api/internal/session"),
                 ("GET", f"{D}/api/internal/session")]:
        expect("internal API", 404, m, p, None, {} if m == "POST" else None, headers={"x-internal-api-key": "guess"})
        expect("internal API, with a valid token", 404, m, p, alice, {} if m == "POST" else None)

    print("# SEP UI PR #117 delegate-mode endpoints (not built in project 1) are denied", flush=True)
    for m, p in [("GET", "/session"), ("POST", "/oauth/authorize?client=sep"), ("POST", "/auth/logout"),
                 ("GET", "/projects/p1/participants/u1/status"), ("GET", "/projects/p1/participants/u1/tasks"),
                 ("GET", "/projects/p1/participants/u1/tasks/t1"), ("POST", "/projects/p1/participants/u1/tasks/t1"),
                 ("GET", "/projects/p1/participants/u1/consent"), ("POST", "/projects/p1/join"), ("POST", "/projects/p1/participants"),
                 ("DELETE", "/projects/p1/participants/u1"), ("GET", "/sources/projects/p1/participants/u1/devices/fitbit"),
                 ("POST", "/sources/projects/p1/participants/u1/devices/fitbit")]:
        body = {} if m == "POST" else None
        for base in (D, ""):
            expect("PR #117 endpoint", 404, m, base + p, None, body)
            expect("PR #117 endpoint, with a valid token", 404, m, base + p, alice, body)

    print("# unauthenticated status endpoint (spec §8.3)", flush=True)
    expect("open project", 200, "GET", f"{D}/projects/p1/status", contains='"acceptingEnrolment":true')
    t = expect("tags from the MP attribute", 200, "GET", f"{D}/projects/p1/status")
    check("status body is exactly the spec response", json.loads(t) == {"projectName": "p1", "acceptingEnrolment": True, "tags": ["sleep", "covid"]}, t)
    t = expect("project name with space and apostrophe", 200, "GET", f"{D}/projects/{SPACE_PATH}/status")
    check("space/apostrophe name answered as stored, null status accepts", json.loads(t) == {"projectName": SPACE_NAME, "acceptingEnrolment": True, "tags": []}, t)
    t = expect("closed project is 200, not 404", 200, "GET", f"{D}/projects/ended/status")
    check("closed project: acceptingEnrolment false", json.loads(t) == {"projectName": "ended", "acceptingEnrolment": False, "tags": []}, t)
    for name in ("nope", "1"):  # R71: unknown is the same answer as not accepting
        t = expect(f"unknown project {name!r}", 200, "GET", f"{D}/projects/{name}/status")
        check(f"unknown project {name!r}: not accepting, no tags", json.loads(t) == {"projectName": name, "acceptingEnrolment": False, "tags": []}, t)
    expect("a name MP cannot hold", 400, "GET", f"{D}/projects/50%2525/status")
    expect("a junk token does not matter", 200, "GET", f"{D}/projects/p1/status", "junk")
    expect("encoded slash in name (decoded before matching: two segments)", 404, "GET", f"{D}/projects/p1%2Fx/status")

    print("# authentication: Hydra token in, Oathkeeper id_token out; forged tokens rejected", flush=True)
    expect("no token", 401, "GET", f"{D}/participants?projectId=p1")
    expect("junk token", 401, "GET", f"{D}/participants?projectId=p1", "junk")
    expect("no token", 401, "GET", "/user-service/project/p1/users")
    kid = json.loads(call("GET", f"{OK_API}/.well-known/jwks.json")[1])["keys"][0]["kid"]
    hydra_kid = json.loads(call("GET", f"{HYDRA}/.well-known/jwks.json")[1])["keys"][0]["kid"]
    forged_hydra = forged({"iss": "http://hydra:4444", "sub": "kratos-root", "aud": ["platform-backend"], "user_name": "root",
                           "client_id": "web", "exp": now + 600, "iat": now}, hydra_kid)
    expect("forged Hydra token (attacker key, Hydra's kid)", 401, "GET", f"{D}/participants?projectId=p2", forged_hydra)
    forged_id = forged({"iss": "http://oathkeeper-api:4456/", "sub": "kratos-root", "aud": ["delegate-api"], "user_name": "root",
                        "exp": now + 600, "iat": now}, kid)
    expect("forged id_token through Oathkeeper", 401, "GET", f"{D}/participants?projectId=p2", forged_id)
    expect("forged id_token straight to delegate-api (attacker key, Oathkeeper's kid)", 401, "GET",
           f"{D}/participants?projectId=p2", forged_id, base=DELEGATE)
    none_id = b64url('{"alg":"none","typ":"JWT"}') + "." + b64url(json.dumps({"iss": "http://oathkeeper-api:4456/", "sub": "x",
                                                                                "aud": "delegate-api", "user_name": "root", "exp": now + 600})) + "."
    expect("unsigned id_token straight to delegate-api", 401, "GET", f"{D}/participants?projectId=p2", none_id, base=DELEGATE)
    expect("raw Hydra token straight to delegate-api", 401, "GET", f"{D}/participants?projectId=p1", alice, base=DELEGATE)

    print("# delegate-api: Keto per project (spec §8.2)", flush=True)
    n = len(seen_us)
    expect("own project", 200, "GET", f"{D}/participants?projectId=p1", alice, contains='"projectId":"p1"')
    got = seen_us[n:]
    check("delegate-api called user-service through Oathkeeper as alice",
          len(got) == 1 and got[0][1] == "/user-service/project/p1/participants" and (got[0][2] or {}).get("user_name") == "alice"
          and (got[0][2] or {}).get("aud") in ("user-service", ["user-service"]) and alice not in got[0][3], got)
    check("user token's client_id is not forwarded (client_id != sub)", got and "client_id" not in (got[0][2] or {}), got)
    check("user-service gets no forwarded-token header", got and got[0][5] is None, got)
    n = len(seen_us)
    expect("other project via query param", 403, "GET", f"{D}/participants?projectId=p2", alice)
    expect("other project via numeric id", 403, "GET", f"{D}/participants?projectId=2", alice)
    expect("other project via numeric path id", 403, "GET", f"{D}/projects/2/participants", alice)
    expect("other project, users", 403, "GET", f"{D}/users?projectId=p2", alice)
    expect("other project, create user", 403, "POST", f"{D}/users?projectId=p2", alice, {"email": "x@example.org"})
    expect("other project, update participant", 403, "PUT", f"{D}/participants/k-p2?projectId=p2", alice, {"personName": "x"})
    expect("other project, groups", 403, "GET", f"{D}/projects/p2/groups", alice)
    expect("other project, create group", 403, "POST", f"{D}/projects/p2/groups", alice, {"name": "g"})
    expect("other project, delete group", 403, "DELETE", f"{D}/projects/p2/groups/g", alice)
    expect("other project, study config", 403, "PUT", f"{D}/config/projects/p2", alice, {})
    expect("other project, participant sources", 403, "GET", f"{D}/sources/projects/p2/participants/x", alice)
    check("nothing reached user-service for p2", len(seen_us) == n, seen_us[n:])
    expect("own project, numeric path id", 200, "GET", f"{D}/projects/1/participants", alice)
    t1 = expect("unknown numeric id is 403 (R70)", 403, "GET", f"{D}/projects/99/participants", alice)
    t2 = expect("inaccessible numeric id", 403, "GET", f"{D}/projects/2/participants", alice)
    check("unknown and inaccessible numeric ids: same 403 body", t1 == t2, f"{t1!r} vs {t2!r}")
    expect("SYS_ADMIN, unknown numeric id", 404, "GET", f"{D}/projects/99/participants", T["root"])
    t = expect("project list shows only readable projects", 200, "GET", f"{D}/projects", alice)
    check("project list = [1]", [p["projectId"] for p in json.loads(t)] == ["1"], t)
    expect("SYS_ADMIN, any project (Platform first)", 200, "GET", f"{D}/participants?projectId=p2", T["root"])
    expect("SYS_ADMIN, group route", 200, "GET", f"{D}/projects/p2/groups", T["root"])
    expect("source catalog needs a token only", 200, "GET", f"{D}/sources", alice)

    print("# project name with space and apostrophe", flush=True)
    expect("its admin, groups", 200, "GET", f"{D}/projects/{SPACE_PATH}/groups", T["carol"])
    expect("not its admin, groups", 403, "GET", f"{D}/projects/{SPACE_PATH}/groups", alice)
    expect("not its admin, numeric id 3", 403, "GET", f"{D}/projects/3/participants", alice)
    n = len(seen_us)
    expect("its admin, participants by name", 200, "GET", f"{D}/participants?projectId={urllib.parse.quote(SPACE_NAME)}", T["carol"],
           contains=json.dumps(SPACE_NAME))
    got = seen_us[n:]
    check("user-service got the name as one path segment",
          len(got) == 1 and urllib.parse.unquote(got[0][1]) == f"/user-service/project/{SPACE_NAME}/participants", got)

    print("# what delegate-api forwards to user-service", flush=True)
    n = len(seen_us)
    expect("create user", 201, "POST", f"{D}/users?projectId=p1", alice,
           {"email": "n@example.org", "firstName": "N", "login": "evil", "authorities": ["ROLE_SYS_ADMIN"], "activated": True,
            "roles": ["ROLE_PROJECT_ADMIN"]})
    got = seen_us[n:]
    check("only allowed fields, bare role scoped to the project",
          len(got) == 1 and json.loads(got[0][4]) == {"email": "n@example.org", "firstName": "N",
                                                       "roles": [{"authorityName": "ROLE_PROJECT_ADMIN", "projectName": "p1"}]}
          and (got[0][2] or {}).get("user_name") == "alice", got)
    n = len(seen_us)
    expect("update participant", 200, "PUT", f"{D}/participants/k-p1?projectId=p1", alice,
           {"personName": "P", "metadataPublic": {"roles": ["ROLE_SYS_ADMIN"]}})
    got = seen_us[n:]
    check("metadataPublic never forwarded", len(got) == 1 and json.loads(got[0][4]) == {"personName": "P"}, got)

    print("# clients (client-credentials) are Keto subjects client:<id> (R22, R26)", flush=True)
    expect("client without a relation", 403, "GET", f"{D}/participants?projectId=p2", agent)
    n = len(seen_us)
    expect("client granted p1", 200, "GET", f"{D}/participants?projectId=p1", agent)
    got = seen_us[n:]
    check("its id_token to user-service carries client_id == sub, no user_name",
          len(got) == 1 and (got[0][2] or {}).get("client_id") == "agent" and (got[0][2] or {}).get("sub") == "agent"
          and "user_name" not in (got[0][2] or {}), got)

    print("# user-service rules", flush=True)
    n = len(seen_us)
    expect("researcher route", 200, "GET", "/user-service/project/p1/users", alice)
    expect("email route", 200, "GET", "/user-service/project/p1/user/email/a@example.org", alice)
    expect("recovery", 201, "POST", "/user-service/recovery", alice, {"email": "a@example.org"})
    expect("update user", 200, "PUT", "/user-service/project/p1/user/k1", alice, {"personName": "x"})
    got = seen_us[n:]
    check("user-service gets an id_token for itself, never the client's token",
          len(got) == 4 and all((g[2] or {}).get("aud") in ("user-service", ["user-service"]) and (g[2] or {}).get("iss") == "http://oathkeeper-api:4456/"
                                and alice not in g[3] for g in got), got)

    print("# project/config/data-sources services are called through Oathkeeper as delegate-api (R75)", flush=True)
    n = len(seen_svc)
    expect("project", 200, "GET", f"{D}/projects/1", alice)
    expect("study config", 200, "GET", f"{D}/config/projects/p1", alice)
    expect("source catalog", 200, "GET", f"{D}/sources", alice)
    got = seen_svc[n:]
    want = [("GET", "/project-service/projects/1", "project-service"), ("GET", "/config-service/projects/p1", "config-service"),
            ("GET", "/data-sources-service/sources", "data-sources-service")]
    check("each got an id_token for itself, as the delegate-api client (no user_name)",
          [(g[0], g[1], (g[2] or {}).get("aud") if isinstance((g[2] or {}).get("aud"), str) else ((g[2] or {}).get("aud") or [None])[0]) for g in got] == want
          and all((g[2] or {}).get("client_id") == "delegate-api" and (g[2] or {}).get("sub") == "delegate-api" and "user_name" not in (g[2] or {}) for g in got), got)

    print("# MP is read with delegate-api's own token", flush=True)
    check("MP got a Hydra JWT, never a caller's token", seen_mp and all(a.startswith("Bearer ey") and alice not in a for a in seen_mp), seen_mp[:3])
    check("no request through Oathkeeper got 500 (no overlapping rules)", not [s for s in statuses if s[0] == 500], [s for s in statuses if s[0] == 500])


def main():
    servers = [ThreadingHTTPServer(("127.0.0.1", p), Stub) for p in (MP_PORT, US_PORT, SVC_PORT)]
    for s in servers:
        threading.Thread(target=s.serve_forever, daemon=True).start()
    wait_for("hydra", lambda: call("GET", f"{HYDRA_ADM}/health/ready")[0] == 200)
    wait_for("keto", lambda: call("GET", f"{KETO_R}/health/ready")[0] == 200 and call("GET", f"{KETO_W}/health/ready")[0] == 200)
    wait_for("oathkeeper", lambda: call("GET", f"{OK_API}/health/ready")[0] == 200)
    namespaces = json.loads(call("GET", f"{KETO_R}/namespaces")[1])["namespaces"]
    assert any(n["name"] == "Project" for n in namespaces), namespaces  # bad OPL still starts Keto, with no namespaces (R8)
    hydra_clients()
    tuple_("Project", "p1", "admins", "alice")
    tuple_("Project", "p2", "admins", "bob")
    tuple_("Project", SPACE_NAME, "admins", "carol")
    tuple_("Platform", "radar", "sys_admins", "root")
    tuple_("Project", "p1", "admins", "client:agent")
    with open(f"{TMP}/delegate.yaml", "w") as f:
        f.write(f"""baseUri: "http://127.0.0.1:47230/"
gateway: {{jwksUrl: "{OK_API}/.well-known/jwks.json", issuer: "http://oathkeeper-api:4456/", audience: delegate-api}}
keto: {{readUrl: "{KETO_R}"}}
managementPortal: {{url: "{H}:{MP_PORT}", clientId: delegate-api, clientSecret: smoke-secret, tokenEndpoint: "{HYDRA}/oauth2/token"}}
userService: {{baseUrl: "{GW}/user-service"}}
participantService: {{baseUrl: "{GW}/user-service"}}
projectService: {{baseUrl: "{GW}/project-service"}}
configService: {{baseUrl: "{GW}/config-service"}}
dataSourcesService: {{baseUrl: "{GW}/data-sources-service"}}
""")
    log = open(f"{TMP}/delegate-api.log", "w")
    proc = subprocess.Popen(["java", "-jar", JAR, f"{TMP}/delegate.yaml"], stdout=log, stderr=subprocess.STDOUT)
    try:
        wait_for("delegate-api", lambda: call("GET", f"{DELEGATE}{D}/health")[0] == 200)
        run()
    finally:
        proc.terminate()
        try:
            proc.wait(10)
        except Exception:
            proc.kill()
        for s in servers:
            s.shutdown()
    print(f"\n{len(failures)} failed" if failures else "\nall ok")
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
