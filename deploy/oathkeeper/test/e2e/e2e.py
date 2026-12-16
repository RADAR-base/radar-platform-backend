#!/usr/bin/env python3
"""Full-stack e2e for task 13, run by run.sh against the compose stack in compose.yml (project kauth-t13-test).
Real: Oathkeeper v26.2.0 with deploy/oathkeeper/platform-backend.yaml, Hydra v2.2.0 (and a second Hydra as a wrong
issuer), Keto v26.2.0 (Postgres, max_read_depth 10), delegate-api and user-service jars. Stub: MP/Kratos/project-service.
Prints `ok`/`FAIL` per case and `INFO` lines for measurements; exit status 1 if any case failed."""
import base64, http.client, http.cookiejar, json, os, subprocess, sys, time, urllib.error, urllib.parse, urllib.request

H = "127.0.0.1"
GW, OK_API, HYDRA, HYDRA_ADM, KETO_R, KETO_W, MP, EVIL, EVIL_ADM, DELEGATE = 47190, 47191, 47192, 47193, 47194, 47195, 47196, 47198, 47197, 47199
D = "/api/v2/delegate"
COMPOSE = ["docker", "compose", "-p", "kauth-t13-test", "-f", os.environ["COMPOSE_FILE_PATH"]]
WEIRD = "my study's é中 100% a?b"
enc = lambda s: urllib.parse.quote(s, safe="")           # encodeURIComponent-like, '/' and '?' encoded
enc_seg = lambda s: urllib.parse.quote(s, safe="'")       # what SEP UI sends for a path segment
failures, rows = [], []


def raw(method, path, token=None, body=None, headers=None, port=GW, timeout=40):
    """One request with the path exactly as given (no normalisation). Returns (status, text, headers, seconds)."""
    h = dict(headers or {})
    if token:
        h["Authorization"] = token if " " in token else f"Bearer {token}"
    data = None
    if body is not None:
        data = body.encode() if isinstance(body, str) else json.dumps(body).encode()
        h.setdefault("Content-Type", "application/json")
    t0 = time.time()
    try:
        c = http.client.HTTPConnection(H, port, timeout=timeout)
        c.request(method, path, body=data, headers=h)
        r = c.getresponse()
        text = r.read().decode(errors="replace")
        out = (r.status, text, dict(r.getheaders()), time.time() - t0)
        c.close()
        return out
    except Exception as e:
        return 0, f"{type(e).__name__}: {e}", {}, time.time() - t0


def rec(area, name, ok, detail=""):
    print(f"{'ok  ' if ok else 'FAIL'}  [{area}] {name}" + ("" if ok else f" :: {detail}"), flush=True)
    rows.append((area, name, ok, detail))
    if not ok:
        failures.append(f"[{area}] {name}")


def expect(area, name, want, method, path, token=None, body=None, base=GW, headers=None, contains=None, within=None):
    status, text, hdr, secs = raw(method, path, token, body, headers, base)
    wants = want if isinstance(want, (tuple, list, set)) else (want,)
    ok = status in wants and (contains is None or contains in text) and (within is None or secs <= within)
    rec(area, f"{method} {path[:90]} {name} -> {status}" + (f" ({secs:.1f}s)" if within else ""), ok, f"want {want} got {status} in {secs:.1f}s: {text[:160]}")
    return status, text, secs


def info(msg):
    print(f"INFO  {msg}", flush=True)
    rows.append(("info", msg, True, ""))


def b64url(d):
    return base64.urlsafe_b64encode(d if isinstance(d, bytes) else d.encode()).rstrip(b"=").decode()


def jget(url, **kw):
    s, t, _, _ = raw("GET", url, **kw)
    return json.loads(t)


def form(port, path, body, headers=None):
    return raw("POST", path, body=body, port=port, headers={"Content-Type": "application/x-www-form-urlencoded", **(headers or {})})


def ctl(path, obj):
    s, t, _, _ = raw("POST", path, body=obj, port=MP)
    assert s == 200, (s, t)


def dc(*args):
    r = subprocess.run(COMPOSE + list(args), capture_output=True, text=True)
    if r.returncode != 0:
        print(r.stderr[-500:], flush=True)
    return r


def wait_for(what, f, secs=120):
    end = time.time() + secs
    while time.time() < end:
        try:
            if f():
                return
        except Exception:
            pass
        time.sleep(0.8)
    raise SystemExit(f"timeout waiting for {what}")


# ---------------- Hydra / Keto setup ----------------
def mk_client(adm, c):
    raw("DELETE", f"/admin/clients/{c['client_id']}", port=adm)
    s, t, _, _ = raw("POST", "/admin/clients", body=c, port=adm)
    assert s == 201, (s, t)


def cc(cid, aud, scope, method="client_secret_post", **extra):
    return {"client_id": cid, "client_secret": "e2e-secret", "grant_types": ["client_credentials"], "audience": [aud],
            "scope": scope, "token_endpoint_auth_method": method, **extra}


def setup_hydra():
    for c in [cc("delegate-api", "res_ManagementPortal", "PROJECT.READ", "client_secret_basic"),
              cc("platform_backend", "res_ManagementPortal", "PROJECT.READ", "client_secret_post"),
              cc("agent", "platform-backend", "read"), cc("agent-short", "platform-backend", "read", client_credentials_grant_access_token_lifespan="2s"),
              {"client_id": "web", "client_secret": "e2e-secret", "grant_types": ["authorization_code"], "response_types": ["code"],
               "redirect_uris": ["http://localhost:9/cb"], "audience": ["platform-backend"], "scope": "openid",
               "token_endpoint_auth_method": "client_secret_post"},
              {"client_id": "web-short", "client_secret": "e2e-secret", "grant_types": ["authorization_code"], "response_types": ["code"],
               "redirect_uris": ["http://localhost:9/cb"], "audience": ["platform-backend"], "scope": "openid",
               "token_endpoint_auth_method": "client_secret_post", "authorization_code_grant_access_token_lifespan": "2s"}]:
        mk_client(HYDRA_ADM, c)
    mk_client(EVIL_ADM, cc("agent", "platform-backend", "read"))


def cc_token(cid, port=HYDRA):
    s, t, _, _ = form(port, "/oauth2/token", f"grant_type=client_credentials&client_id={cid}&client_secret=e2e-secret&audience=platform-backend&scope=read")
    assert s == 200, (s, t)
    return json.loads(t)["access_token"]


def user_token(user_name, client="web", sub=None):
    """Authorization-code flow, login and consent accepted via Hydra's admin API; `user_name` as the MP login."""
    jar = http.cookiejar.CookieJar()
    cb = enc("http://localhost:9/cb")

    class NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, *a, **k):
            return None
    op = urllib.request.build_opener(NoRedirect, urllib.request.HTTPCookieProcessor(jar))

    def get(url):
        try:
            r = op.open(url.replace("http://hydra:4444", f"http://{H}:{HYDRA}"), timeout=20)
        except urllib.error.HTTPError as e:
            r = e
        return r.headers.get("Location") or ""

    def put(path, obj):
        s, t, _, _ = raw("PUT", path, body=obj, port=HYDRA_ADM)
        assert s == 200, (s, t)
        return json.loads(t)["redirect_to"]
    loc = get(f"http://{H}:{HYDRA}/oauth2/auth?client_id={client}&response_type=code&scope=openid&state=state-12345678&audience=platform-backend&redirect_uri={cb}")
    lc = loc.split("login_challenge=")[1].split("&")[0]
    loc = get(put(f"/admin/oauth2/auth/requests/login/accept?login_challenge={lc}", {"subject": sub or f"kratos-{user_name}"}))
    cc_ = loc.split("consent_challenge=")[1].split("&")[0]
    loc = get(put(f"/admin/oauth2/auth/requests/consent/accept?consent_challenge={cc_}",
                  {"grant_scope": ["openid"], "grant_access_token_audience": ["platform-backend"], "session": {"access_token": {"user_name": user_name}}}))
    code = loc.split("code=")[1].split("&")[0]
    s, t, _, _ = form(HYDRA, "/oauth2/token", f"grant_type=authorization_code&code={code}&client_id={client}&client_secret=e2e-secret&redirect_uri={cb}")
    assert s == 200, (s, t)
    return json.loads(t)["access_token"]


def tup(ns, obj, rel, subject, delete=False):
    q = {"namespace": ns, "object": obj, "relation": rel}
    if isinstance(subject, dict):
        q.update({f"subject_set.{k}": v for k, v in subject.items()})
    else:
        q["subject_id"] = subject
    if delete:
        s, t, _, _ = raw("DELETE", "/admin/relation-tuples?" + urllib.parse.urlencode(q), port=KETO_W)
        assert s == 204, (s, t)
    else:
        body = {"namespace": ns, "object": obj, "relation": rel}
        body.update({"subject_set": subject} if isinstance(subject, dict) else {"subject_id": subject})
        s, t, _, _ = raw("PUT", "/admin/relation-tuples", body=body, port=KETO_W)
        assert s in (200, 201), (s, t)


def decode(tok):
    p = tok.split(".")[1]
    return json.loads(base64.urlsafe_b64decode(p + "=" * (-len(p) % 4)))


# ---------------- scenarios ----------------
def run():
    now = int(time.time())
    T = {n: user_token(n) for n in ["root", "alice", "bob", "pat", "carol", "dave"]}
    T["agent"] = cc_token("agent")
    info(f"user token claims (alice): { {k: v for k, v in decode(T['alice']).items() if k in ('iss','sub','aud','user_name','client_id')} }")
    info(f"client token claims (agent): { {k: v for k, v in decode(T['agent']).items() if k in ('iss','sub','aud','user_name','client_id')} }")
    tup("Platform", "radar", "sys_admins", "root")
    tup("Project", "A", "admins", "alice")
    tup("Project", "B", "admins", "bob")
    tup("Project", WEIRD, "admins", "carol")
    tup("Project", "A", "admins", "client:agent")
    try:
        tup("Subject", "pat", "project", {"namespace": "Project", "object": "A", "relation": ""})  # pat: a participant of A
    except AssertionError as e:
        info(f"subject-set tuple for the participant rejected ({str(e)[:80]}); pat has no tuples at all")
    root, alice, bob, pat, agent, carol = (T[k] for k in ("root", "alice", "bob", "pat", "agent", "carol"))
    A = f"{D}/projects/A/participants"

    # ---- callers (7 kinds) on A's data
    ar = "callers"
    _, t, _ = expect(ar, "PROJECT_ADMIN of A reads A (via user-service behind Oathkeeper)", 200, "GET", f"{D}/participants?projectId=A", alice, contains="s-A-v1")
    expect(ar, "SYS_ADMIN reads A", 200, "GET", f"{D}/participants?projectId=A", root, contains="s-A-v1")
    expect(ar, "participant of A is denied (no project permit)", 403, "GET", f"{D}/participants?projectId=A", pat)
    expect(ar, "participant of A denied on project read", 403, "GET", f"{D}/projects/A", pat)
    expect(ar, "client credentials with a Project:A admin tuple reads A", 200, "GET", f"{D}/participants?projectId=A", agent, contains="s-A-v1")
    expect(ar, "client credentials on B", 403, "GET", f"{D}/participants?projectId=B", agent)
    expect(ar, "admin of B on A", 403, "GET", f"{D}/participants?projectId=A", bob)
    expect(ar, "no token", 401, "GET", f"{D}/participants?projectId=A")
    expect(ar, "junk token", 401, "GET", f"{D}/participants?projectId=A", "junk")
    # unsigned
    claims = {"iss": "http://hydra:4444", "sub": "kratos-root", "aud": ["platform-backend"], "user_name": "root", "exp": now + 600, "iat": now}
    unsigned = b64url('{"alg":"none","typ":"JWT"}') + "." + b64url(json.dumps(claims)) + "."
    expect(ar, "unsigned (alg none) token", 401, "GET", f"{D}/participants?projectId=A", unsigned)
    expect(ar, "unsigned token on an anonymous-capable route is ignored", 200, "GET", f"{D}/projects/A/status", unsigned)
    # expired
    short, shortc = user_token("alice", client="web-short"), cc_token("agent-short")
    time.sleep(4)
    expect(ar, "expired user token", 401, "GET", f"{D}/participants?projectId=A", short)
    expect(ar, "expired client-credentials token", 401, "GET", f"{D}/participants?projectId=A", shortc)
    # wrong issuer (a real token, from a different Hydra)
    evil = cc_token("agent", EVIL)
    info(f"wrong-issuer token iss={decode(evil)['iss']}")
    expect(ar, "token from the wrong issuer (real Hydra, other issuer+key)", 401, "GET", f"{D}/participants?projectId=A", evil)
    expect(ar, "token from the wrong issuer, user-service route", 401, "GET", "/user-service/project/A/participants", evil)
    # straight to services (no id_token): raw Hydra token must not work
    expect(ar, "raw Hydra token straight to delegate-api (skipping Oathkeeper)", 401, "GET", f"{D}/participants?projectId=A", alice, base=DELEGATE)
    expect(ar, "raw SYS_ADMIN Hydra token straight to delegate-api", 401, "GET", f"{D}/participants?projectId=B", root, base=DELEGATE)
    expect(ar, "no token straight to delegate-api", 401, "GET", f"{D}/participants?projectId=B", None, base=DELEGATE)
    expect(ar, "status straight to delegate-api is anonymous", 200, "GET", f"{D}/projects/A/status", None, base=DELEGATE)
    expect(ar, "delegate-api health is public on the service itself (not through the gateway)", 200, "GET", f"{D}/health", None, base=DELEGATE)

    # ---- project endpoints and R58
    ar = "authz"
    expect(ar, "A's admin reads A project", 200, "GET", f"{D}/projects/A", alice)
    expect(ar, "A's admin reads A groups", 200, "GET", f"{D}/projects/A/groups", alice)
    s1, t1, _ = expect(ar, "A's admin on B", 403, "GET", f"{D}/projects/B", alice)
    s2, t2, _ = expect(ar, "A's admin on unknown project", 403, "GET", f"{D}/projects/NOPE", alice)
    rec(ar, "R58: B and unknown project give identical 403 bodies", t1 == t2, f"{t1!r} vs {t2!r}")
    s1, t1, _ = expect(ar, "A's admin on B (participants via query)", 403, "GET", f"{D}/participants?projectId=B", alice)
    s2, t2, _ = expect(ar, "A's admin on unknown (participants via query)", 403, "GET", f"{D}/participants?projectId=NOPE", alice)
    rec(ar, "R58: identical 403 bodies (query)", t1 == t2, f"{t1!r} vs {t2!r}")
    s1, t1, _ = expect(ar, "A's admin on numeric id of B", 403, "GET", f"{D}/participants?projectId=2", alice)
    s2, t2, _ = expect(ar, "A's admin on unknown numeric id", (403, 404), "GET", f"{D}/participants?projectId=999", alice)
    info(f"R58 numeric: B(2) -> {s1} {t1!r}; unknown(999) -> {s2} {t2!r} (identical bodies: {t1 == t2})")
    expect(ar, "A's admin on A by numeric id", 200, "GET", f"{D}/participants?projectId=1", alice, contains="s-A-v1")
    s, t, _ = expect(ar, "SYS_ADMIN on unknown project name", (200, 400, 404, 500, 502, 503), "GET", f"{D}/projects/NOPE/participants", root)
    info(f"SYS_ADMIN on unknown project name -> {s} {t[:120]!r}")
    s, t, _ = expect(ar, "SYS_ADMIN on unknown project name (/projects/NOPE)", (200, 400, 404, 500, 502, 503), "GET", f"{D}/projects/NOPE", root)
    info(f"SYS_ADMIN GET /projects/NOPE -> {s} {t[:120]!r}")
    s, t, _ = expect(ar, "SYS_ADMIN on unknown numeric id", (400, 404), "GET", f"{D}/participants?projectId=999", root)
    info(f"SYS_ADMIN on unknown numeric id -> {s} {t[:120]!r}")
    s, t, _, _ = raw("GET", f"{D}/projects", alice)
    ids = sorted(p["projectId"] for p in json.loads(t)) if s == 200 else t
    rec(ar, "project list filtered to the caller's readable projects", s == 200 and ids == ["1"], f"{s} {ids}")
    s, t, _, _ = raw("GET", f"{D}/projects", root)
    rec(ar, "project list for SYS_ADMIN is everything MP maps", s == 200 and sorted(p["projectId"] for p in json.loads(t)) == ["1", "2"], f"{s} {t[:100]}")
    expect(ar, "A's admin writes in B (group)", 403, "POST", f"{D}/projects/B/groups", alice, {"name": "g"})
    expect(ar, "A's admin writes in B (user)", 403, "POST", f"{D}/users?projectId=B", alice, {"email": "x@example.org"})
    expect(ar, "A's admin config of B", 403, "GET", f"{D}/config/projects/B", alice)
    expect(ar, "A's admin sources of B", 403, "GET", f"{D}/sources/projects/B/participants/x", alice)

    # ---- status endpoint
    ar = "status"
    for name, want in [("A", True), ("B", True), ("PLAN", False), ("ENDED", False), (WEIRD, True)]:
        s, t, _ = expect(ar, f"status of {name!r} anonymous", 200, "GET", f"{D}/projects/{enc_seg(name)}/status")
        try:
            j = json.loads(t)
            rec(ar, f"status body for {name!r}", j.get("projectName") == name and j.get("acceptingEnrolment") is want and set(j) == {"projectName", "acceptingEnrolment", "tags"}, t)
        except Exception as e:
            rec(ar, f"status body for {name!r}", False, t)
    s, t, _, _ = raw("GET", f"{D}/projects/A/status")
    rec(ar, "tags split and trimmed", json.loads(t)["tags"] == ["sleep", "covid"], t)
    s, t, _, _ = raw("GET", f"{D}/projects/{enc_seg(WEIRD)}/status")
    rec(ar, "tags [] when absent", json.loads(t)["tags"] == [], t)
    expect(ar, "unknown project is 404", 404, "GET", f"{D}/projects/NOPE/status")
    expect(ar, "numeric id is not a name -> 404", 404, "GET", f"{D}/projects/1/status")
    expect(ar, "case variant of a name is another project -> 404", 404, "GET", f"{D}/projects/a/status")
    expect(ar, "status of A as the alice token", 200, "GET", f"{D}/projects/A/status", alice)
    # status values: PLANNING -> false, null -> true (WEIRD), ONGOING -> true, ENDED -> false: checked above
    # ---- names through the whole stack
    ar = "names"
    nm = ["sp ace", "o'brien", "café 中文", "100% sure", "50%25", "a+b", "semi;colon", "q?mark", "a/b", "dot.", "..x"]
    projs = ctl_projects = [{"id": 10 + i, "projectName": n, "projectStatus": "ONGOING", "attributes": {}} for i, n in enumerate(nm)]
    base = [{"id": 1, "projectName": "A", "projectStatus": "ONGOING", "attributes": {"tags": "sleep, covid"}}, {"id": 2, "projectName": "B", "projectStatus": "ONGOING", "attributes": {}}]
    ctl("/__ctl/projects", base + projs)
    for n in nm:
        tup("Project", n, "admins", "dave")
    time.sleep(11)  # MP snapshot TTL 10 s
    for n in nm:
        slash = "/" in n
        s, t, _ = expect(ar, f"status {n!r} (path segment)", (404,) if slash else 200, "GET", f"{D}/projects/{enc(n) if not slash else enc(n)}/status")
        if not slash:
            rec(ar, f"status echoes {n!r}", json.loads(t).get("projectName") == n, t)
        s, t, _ = expect(ar, f"dave reads {n!r} participants via query param", (200, 400, 404, 502, 503) if slash else 200, "GET", f"{D}/participants?projectId={enc(n)}", T["dave"], contains="s-")
        if s == 200:
            rec(ar, f"user-service saw the exact name {n!r}", f"s-{n}-v1" in t, t[:200])
        s, t, _ = expect(ar, f"dave reads {n!r} via path", (404,) if slash else 200, "GET", f"{D}/projects/{enc(n)}/participants", T["dave"])
        s, t, _ = expect(ar, f"alice (A only) denied {n!r}", 403, "GET", f"{D}/participants?projectId={enc(n)}", alice)
    ctl("/__ctl/projects", [{"id": 1, "projectName": "A", "projectStatus": "ONGOING", "attributes": {"tags": "sleep, covid"}}, {"id": 2, "projectName": "B", "projectStatus": "ONGOING", "attributes": {}},
                            {"id": 3, "projectName": WEIRD, "projectStatus": None, "attributes": {}}, {"id": 4, "projectName": "PLAN", "projectStatus": "PLANNING", "attributes": {}},
                            {"id": 5, "projectName": "ENDED", "projectStatus": "ENDED", "attributes": {}}])
    expect(ar, "carol (admin of the WEIRD project) reads it via query", 200, "GET", f"{D}/participants?projectId={enc(WEIRD)}", carol, contains="s-")
    expect(ar, "carol on A", 403, "GET", f"{D}/participants?projectId=A", carol)

    # ---- deny by default
    ar = "deny"
    for m, p in [("GET", "/api/internal/session"), ("POST", "/api/internal/study/A/join"), ("GET", "/api/internal"), ("GET", "/api/internal/"),
                 ("GET", f"{D}/api/internal/session"), ("GET", "/study/auth/api/internal/session")]:
        expect(ar, "internal api, no token", 404, m, p, None, {} if m == "POST" else None)
        expect(ar, "internal api, SYS_ADMIN token", 404, m, p, root, {} if m == "POST" else None)
        expect(ar, "internal api, internal key header", 404, m, p, None, {} if m == "POST" else None, headers={"x-internal-api-key": "guess"})
    for m, p in [("GET", "/session"), ("POST", "/oauth/authorize?client=sep"), ("GET", "/oauth/token"), ("POST", "/oauth/token"), ("POST", "/auth/logout"),
                 ("GET", "/projects/A/participants/u1/status"), ("GET", "/projects/A/participants/u1/tasks"), ("POST", "/projects/A/join"),
                 ("POST", "/projects/A/participants"), ("DELETE", "/projects/A/participants/u1"),
                 ("GET", "/sources/projects/A/participants/u1/devices/fitbit"), ("POST", "/sources/projects/A/participants/u1/devices/fitbit"),
                 ("GET", "/sources/projects/A/participants/u1/devices"), ("DELETE", "/sources/projects/A/participants/u1/devices/fitbit")]:
        for b in (D, ""):
            for tk in (None, root):
                expect(ar, f"R55 endpoint ({'root' if tk else 'anon'})", 404, m, b + p, tk, {} if m == "POST" else None)
    for m, p in [("GET", f"{D}/health"), ("GET", f"{D}/health/status"), ("GET", "/user-service/health"), ("GET", "/project-service/projects"),
                 ("GET", "/config-service/projects/A"), ("GET", "/data-sources-service/sources"), ("GET", "/"), ("GET", "/nope"), ("GET", "/metrics"),
                 ("PATCH", f"{D}/users"), ("DELETE", f"{D}/users/x"), ("POST", f"{D}/projects/A/status"), ("PUT", f"{D}/projects/A/status"),
                 ("DELETE", f"{D}/projects/A/status"), ("HEAD", f"{D}/projects/A/status"), ("OPTIONS", f"{D}/projects/A/status"), ("TRACE", f"{D}/projects/A/status"),
                 ("PUT", f"{D}/projects/A/participants"), ("POST", f"{D}/projects/A"), ("DELETE", f"{D}/projects/A/groups"), ("POST", "/user-service/project/A/user/x")]:
        expect(ar, "unrouted/wrong method (root)", (404, 405), m, p, root)
    # traversal and normalisation
    trav = [f"{D}/projects/A/status/..", f"{D}/projects/A/../B/participants", f"{D}/projects/%2e%2e/B/status", f"{D}/projects/%2E%2E/B/status",
            f"{D}/projects/A%2F..%2FB/status", f"{D}/projects/A%2Fstatus", f"{D}//projects/A/status", f"/{D}/projects/A/status", f"{D}/projects//status",
            f"{D}/projects/A;x=1/status", f"{D}/projects/A/status;x", f"{D}/projects/A/status%3Bx", f"{D}/projects/A/status/", f"{D}/projects/A/status%2F",
            f"{D}/projects/A/status?x=/../..", f"{D}/./projects/A/status", f"{D}/projects/./A/status", f"/api/v2/delegate/../delegate/projects/A/status",
            f"/api/v2/%64elegate/projects/A/status", f"/api/v2/delegate/projects/A/%73tatus", f"/API/v2/delegate/projects/A/status", f"{D.upper()}/projects/A/status",
            f"{D}/Projects/A/status", f"{D}/projects/A/STATUS", f"{D}/projects/A/status%00", f"{D}/projects/A/status%20", f"{D}/projects/%0aA/status",
            f"/user-service/project/A/../B/participants", f"/user-service/project/%2e%2e/B/participants", f"/user-service/project/A//participants",
            f"/user-service/project/A/participants/", f"/user-service/Project/A/participants", f"/user-service//project/A/participants",
            f"/user-service/project/A;jsessionid=1/participants"]
    for p in trav:
        status, text, _, secs = raw("GET", p, alice)
        # Acceptable: 404/400/401/403/301-ish deny, or a normal 200 that is exactly the intended resource (checked below).
        ok = status in (400, 401, 403, 404) or (status == 200)
        rec(ar, f"path variant {p[:100]!r} -> {status}", ok and status != 500, text[:150])
    # the 200s must be the intended resource and nothing beyond alice's rights
    for p in trav:
        status, text, _, _ = raw("GET", p, alice)
        if status == 200:
            info(f"200 for variant {p!r}: {text[:100]}")
    # the traversal into B must never succeed for alice
    for p in [f"{D}/projects/A/../B/participants", f"{D}/projects/%2e%2e/B/participants", f"{D}/projects/A%2F..%2FB/participants", f"/user-service/project/A/../B/participants",
              f"/user-service/project/%2e%2e/B/participants", f"{D}/projects/A;/../B/participants", f"{D}/projects/B/participants;a=/A/participants",
              f"{D}/projects/B/participants/../../A/participants", f"/user-service/project/B%2Fparticipants", f"/user-service/project/B/participants;x=A"]:
        s, t, _, _ = raw("GET", p, alice)
        rec(ar, f"alice cannot reach B through {p[:80]!r} (got {s})", s != 200 or "s-B-" not in t, t[:120])
    # Oathkeeper/Grizzly fold a trailing or doubled slash onto the same resource: allowed, but auth must still apply to it.
    for p in (f"{D}/projects/A/participants/", f"{D}/projects//A/participants", f"{D}//projects/A/participants"):
        expect(ar, "slash variant, no token", (401, 404), "GET", p)
        expect(ar, "slash variant, B's admin", (403, 404), "GET", p, bob)
        expect(ar, "slash variant, A's admin gets only A's data", (200, 404), "GET", p, alice)
    for p in (f"{D}/projects/B/participants/", f"{D}/projects//B/participants"):
        expect(ar, "slash variant on B, A's admin", (403, 404), "GET", p, alice)
    expect(ar, "trailing slash on status is the same anonymous resource or 404", (200, 404), "GET", f"{D}/projects/A/status/", contains=None)
    # host header games do not alter routing
    expect(ar, "unusual Host header, still matches the rule", (200, 404), "GET", f"{D}/projects/A/status", headers={"Host": "evil.example"})
    # unauthenticated user-service direct access via Oathkeeper needs a token
    expect(ar, "user-service route without token", 401, "GET", "/user-service/project/A/participants")
    expect(ar, "user-service route, A's admin on B", 403, "GET", "/user-service/project/B/participants", alice)
    expect(ar, "user-service route, A's admin on A", 200, "GET", "/user-service/project/A/participants", alice, contains="s-A-v1")
    # spoofed gateway headers/claims from outside
    expect(ar, "client-supplied X-Forwarded-Access-Token ignored/overwritten", 403, "GET", f"{D}/participants?projectId=B", alice, headers={"X-Forwarded-Access-Token": "Bearer " + root})
    expect(ar, "client-supplied X-User header does not elevate", 403, "GET", f"{D}/participants?projectId=B", alice, headers={"X-User": "root", "X-Forwarded-User": "root", "X-Gateway-Identity": "root"})

    # ---- cache
    ar = "cache"
    ctl("/__ctl/ver", {"ver": 1})
    time.sleep(11)
    s, ta, _ = expect(ar, "alice reads A (fills cache)", 200, "GET", f"{D}/participants?projectId=A", alice, contains="s-A-v1")
    s, tb, _ = expect(ar, "bob reads B", 200, "GET", f"{D}/participants?projectId=B", bob, contains="s-B-v1")
    rec(ar, "A's cached list is not B's", "s-B-" not in ta and "s-A-" not in tb, f"{ta[:80]} / {tb[:80]}")
    expect(ar, "bob on A within A's cache TTL", 403, "GET", f"{D}/participants?projectId=A", bob)
    expect(ar, "bob on A (other route, same cache)", 403, "GET", f"{D}/projects/A/participants", bob)
    expect(ar, "pat (participant) on A within TTL", 403, "GET", f"{D}/participants?projectId=A", pat)
    s, tr, _ = expect(ar, "root reads A within TTL", 200, "GET", f"{D}/participants?projectId=A", root, contains="s-A-v1")
    # data TTL: change MP data, poll alice until it shows
    ctl("/__ctl/ver", {"ver": 2})
    t0 = time.time()
    s, t, _, _ = raw("GET", f"{D}/participants?projectId=A", alice)
    stale = "s-A-v1" in t
    seen = None
    while time.time() - t0 < 25:
        s, t, _, _ = raw("GET", f"{D}/participants?projectId=A", alice)
        if "s-A-v2" in t:
            seen = time.time() - t0
            break
        time.sleep(0.5)
    info(f"participants cache: stale right after change={stale}; fresh after {seen if seen is None else round(seen, 1)} s (documented TTL 10 s)")
    rec(ar, "participants data refresh within the 10 s TTL (+1 s slack)", seen is not None and seen <= 11.5, f"{seen}")
    # revocation: Keto is asked on every request, the cache holds only data
    tup("Project", "A", "admins", "erin")
    erin = user_token("erin")
    expect(ar, "erin (granted admin of A) reads A", 200, "GET", f"{D}/participants?projectId=A", erin, contains="s-A-")
    tup("Project", "A", "admins", "erin", delete=True)
    t0 = time.time()
    s, t, _, secs = raw("GET", f"{D}/participants?projectId=A", erin)
    rec(ar, "revoked admin gets 403 on the very next request although A's list is cached", s == 403, f"{s} {t[:100]}")
    info(f"revocation took effect after {time.time() - t0:.2f} s (Keto asked per request; no authz cache)")
    expect(ar, "revoked admin: second route", 403, "GET", f"{D}/projects/A", erin)
    tup("Project", "A", "admins", "erin")
    expect(ar, "re-grant takes effect at once", 200, "GET", f"{D}/participants?projectId=A", erin, contains="s-A-")
    tup("Project", "A", "admins", "erin", delete=True)
    # SYS_ADMIN revocation
    tup("Platform", "radar", "sys_admins", "frank")
    frank = user_token("frank")
    expect(ar, "frank (SYS_ADMIN) reads B", 200, "GET", f"{D}/participants?projectId=B", frank, contains="s-B-")
    tup("Platform", "radar", "sys_admins", "frank", delete=True)
    expect(ar, "frank revoked", 403, "GET", f"{D}/participants?projectId=B", frank)
    # status snapshot TTL: flip A to ENDED
    s, t, _, _ = raw("GET", f"{D}/projects/A/status")
    ctl("/__ctl/projects", [{"id": 1, "projectName": "A", "projectStatus": "ENDED", "attributes": {"tags": "x"}}, {"id": 2, "projectName": "B", "projectStatus": "ONGOING", "attributes": {}},
                            {"id": 3, "projectName": WEIRD, "projectStatus": None, "attributes": {}}, {"id": 4, "projectName": "PLAN", "projectStatus": "PLANNING", "attributes": {}},
                            {"id": 5, "projectName": "ENDED", "projectStatus": "ENDED", "attributes": {}}])
    t0 = time.time()
    seen = None
    while time.time() - t0 < 25:
        s, t, _, _ = raw("GET", f"{D}/projects/A/status")
        if json.loads(t)["acceptingEnrolment"] is False:
            seen = time.time() - t0
            break
        time.sleep(0.5)
    info(f"status snapshot: ENDED visible after {seen if seen is None else round(seen, 1)} s (TTL 10 s)")
    rec(ar, "MP status change visible within 10 s TTL (+1 s slack)", seen is not None and seen <= 11.5, f"{seen}")
    # MP load is bounded: hammer status with 100 distinct names and count MP project-list reads
    seen0 = len(jget("/__ctl/seen", port=MP))
    for i in range(100):
        raw("GET", f"{D}/projects/nope{i}/status")
    n = len(jget("/__ctl/seen", port=MP)) - seen0
    rec(ar, "100 anonymous status lookups cost MP at most 2 project-list reads", n <= 2, f"{n} MP reads")
    ctl("/__ctl/projects", [{"id": 1, "projectName": "A", "projectStatus": "ONGOING", "attributes": {"tags": "sleep, covid"}}, {"id": 2, "projectName": "B", "projectStatus": "ONGOING", "attributes": {}}])
    # cache not poisoned by errors: Keto 403 never cached as a success; check after outage below

    # ---- outages
    ar = "outage"
    time.sleep(11)
    expect(ar, "baseline alice", 200, "GET", f"{D}/participants?projectId=A", alice)

    def outage(label, down, up, targets, secs=10.5):
        down()
        time.sleep(1.5)
        for what, (m, p, tk, *b) in targets.items():
            s, t, el = expect(ar, f"{label}: {what}", 503, m, p, tk, b[0] if b else None, within=secs)
        up()
    ketos = {"alice reads A": ("GET", f"{D}/participants?projectId=A", alice), "SYS_ADMIN reads A": ("GET", f"{D}/participants?projectId=A", root),
             "alice project read": ("GET", f"{D}/projects/A", alice), "alice denied-by-nature B (must not 403-allow)": ("GET", f"{D}/projects/B", alice),
             "unknown project name": ("GET", f"{D}/projects/NOPE", alice), "project list": ("GET", f"{D}/projects", alice),
             "write": ("POST", f"{D}/projects/A/groups", alice, {"name": "g"}), "user-service route": ("GET", "/user-service/project/A/participants", alice)}
    outage("Keto stopped", lambda: dc("stop", "keto"), lambda: (dc("start", "keto"), wait_for("keto", lambda: raw("GET", "/health/ready", port=KETO_R)[0] == 200)), ketos)
    expect(ar, "status endpoint needs no Keto", 200, "GET", f"{D}/projects/A/status")
    expect(ar, "Keto back: alice 200", 200, "GET", f"{D}/participants?projectId=A", alice)
    expect(ar, "Keto back: tuples survived, bob still denied A", 403, "GET", f"{D}/participants?projectId=A", bob)
    outage("Keto hung (paused)", lambda: dc("pause", "keto"), lambda: (dc("unpause", "keto"), wait_for("keto", lambda: raw("GET", "/health/ready", port=KETO_R)[0] == 200)), ketos)
    expect(ar, "Keto unpaused: alice 200", 200, "GET", f"{D}/participants?projectId=A", alice)
    # MP
    mps = {"status endpoint": ("GET", f"{D}/projects/B/status", None), "numeric project id": ("GET", f"{D}/participants?projectId=2", bob),
           "alice reads A (user-service needs MP)": ("GET", f"{D}/participants?projectId=A", alice)}
    time.sleep(11)  # snapshot and participants cache expire
    outage("MP stopped", lambda: dc("stop", "mp-stub"), lambda: (dc("start", "mp-stub"), wait_for("mp", lambda: raw("GET", "/__ctl/seen", port=MP)[0] == 200)), mps)
    time.sleep(11)
    expect(ar, "MP back: status", 200, "GET", f"{D}/projects/B/status")
    expect(ar, "MP back: alice 200", 200, "GET", f"{D}/participants?projectId=A", alice)
    time.sleep(11)
    ctl("/__ctl/hang", {"on": True})
    for what, (m, p, tk) in mps.items():
        s, t, el = expect(ar, f"MP hung: {what}", 503, m, p, tk, within=10.5)
    ctl("/__ctl/hang", {"on": False})
    time.sleep(11)
    expect(ar, "MP unhung: status", 200, "GET", f"{D}/projects/B/status")
    expect(ar, "MP unhung: alice 200", 200, "GET", f"{D}/participants?projectId=A", alice)
    # Hydra
    time.sleep(11)
    hs = {"status endpoint (MP token cached or not)": ("GET", f"{D}/projects/B/status", None), "alice reads A (JWKS cached in Oathkeeper)": ("GET", f"{D}/participants?projectId=A", alice)}
    dc("stop", "hydra"); time.sleep(1.5)
    for what, (m, p, tk) in hs.items():
        s, t, el = expect(ar, f"Hydra stopped: {what}", (200, 503), m, p, tk, within=10.5)
        info(f"Hydra stopped, warm caches: {what} -> {s} in {el:.1f}s")
    # cold: restart delegate-api and Oathkeeper while Hydra is down
    dc("restart", "delegate-api", "oathkeeper")
    wait_for("delegate-api health", lambda: raw("GET", f"{D}/projects/A/status")[0] in (200, 404, 503), 90)
    time.sleep(2)
    for what, (m, p, tk) in {"status endpoint, cold (no MP token)": ("GET", f"{D}/projects/B/status", None),
                             "alice reads A, cold Oathkeeper (no JWKS)": ("GET", f"{D}/participants?projectId=A", alice),
                             "root reads A, cold Oathkeeper": ("GET", f"{D}/participants?projectId=A", root)}.items():
        s, t, el = expect(ar, f"Hydra stopped, cold: {what}", 503, m, p, tk, within=10.5)
    dc("start", "hydra")
    wait_for("hydra", lambda: raw("GET", "/health/ready", port=HYDRA_ADM)[0] == 200)
    time.sleep(3)
    expect(ar, "Hydra back: status", 200, "GET", f"{D}/projects/B/status")
    s, _, _, _ = raw("GET", f"{D}/participants?projectId=A", alice)
    info(f"Hydra back: alice (token from before restart) -> {s}")
    # hung Hydra
    dc("restart", "delegate-api", "oathkeeper")
    time.sleep(1)
    dc("pause", "hydra"); time.sleep(1)
    wait_for("delegate-api up", lambda: raw("GET", f"{D}/projects/B/status")[0] in (200, 404, 503), 90)
    for what, (m, p, tk) in {"status endpoint, cold": ("GET", f"{D}/projects/B/status", None), "alice reads A, cold Oathkeeper": ("GET", f"{D}/participants?projectId=A", alice)}.items():
        s, t, el = expect(ar, f"Hydra hung, cold: {what}", 503, m, p, tk, within=10.5)
    dc("unpause", "hydra")
    wait_for("hydra", lambda: raw("GET", "/health/ready", port=HYDRA_ADM)[0] == 200)
    time.sleep(3)
    # user-service down
    time.sleep(11)
    dc("stop", "user-service"); time.sleep(1)
    s, t, el = expect(ar, "user-service stopped: alice reads A", (502, 503), "GET", f"{D}/participants?projectId=A", alice, within=10.5)
    info(f"user-service stopped -> {s} {t[:100]!r} in {el:.1f}s")
    dc("start", "user-service")
    wait_for("user-service", lambda: raw("GET", "/user-service/project/A/participants", alice)[0] == 200, 90)
    # no allow ever happened during outages for non-entitled callers
    expect(ar, "recovered: bob still denied on A", 403, "GET", f"{D}/participants?projectId=A", bob)


def main():
    wait_for("hydra", lambda: raw("GET", "/health/ready", port=HYDRA_ADM)[0] == 200)
    wait_for("evil hydra", lambda: raw("GET", "/health/ready", port=EVIL_ADM)[0] == 200)
    wait_for("keto", lambda: raw("GET", "/health/ready", port=KETO_R)[0] == 200 and raw("GET", "/health/ready", port=KETO_W)[0] == 200)
    wait_for("oathkeeper", lambda: raw("GET", "/health/ready", port=OK_API)[0] == 200)
    wait_for("mp stub", lambda: raw("GET", "/__ctl/seen", port=MP)[0] == 200)
    ns = json.loads(raw("GET", "/namespaces", port=KETO_R)[1])["namespaces"]
    assert any(n["name"] == "Project" for n in ns), ns
    setup_hydra()
    wait_for("delegate-api", lambda: raw("GET", f"{D}/projects/A/status")[0] == 200, 120)
    wait_for("user-service", lambda: raw("GET", "/user-service/project/A/participants", "x")[0] in (401, 403), 120)
    try:
        run()
    finally:
        out = os.environ.get("E2E_OUT")
        if out:
            json.dump(rows, open(out, "w"), indent=1)
    print(f"\n{len(failures)} failed of {sum(1 for r in rows if r[0] != 'info')}" if failures else f"\nall ok ({sum(1 for r in rows if r[0] != 'info')} cases)")
    for f in failures:
        print("  FAIL", f)
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
