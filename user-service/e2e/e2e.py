#!/usr/bin/env python3
"""Task 12 real-service e2e: user-service jar behind Oathkeeper v26.2.0 + Hydra + Kratos v1.3.0 + Keto v26.2.0.
Run through user-service/e2e/run.sh. MP is a recording stub (the only fake); everything else is real."""
import http.cookiejar, json, os, subprocess, sys, threading, time, urllib.error, urllib.parse, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

H = "http://127.0.0.1"
OATH, HYDRA_PUB, HYDRA_ADM = f"{H}:47121", f"{H}:47123", f"{H}:47124"
KETO_R, KETO_W, KRATOS, MP_PORT, US = f"{H}:47125", f"{H}:47126", f"{H}:47127", 47128, f"{H}:47120"
SCRATCH, COMPOSE = os.environ["SCRATCH"], os.environ["COMPOSE_FILE"]
JAR = os.environ["USER_SERVICE_JAR"]
results, writes = [], []  # writes: what MP stub received (method path body)
H_JSON = {"Content-Type": "application/json"}

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k): return None

def call(method, url, headers=None, body=None, jar=None, timeout=60, form=False):
    h = dict(headers or {})
    data = None
    if body is not None:
        data = body.encode() if isinstance(body, str) else json.dumps(body).encode()
        h.setdefault("Content-Type", "application/json")
    op = urllib.request.build_opener(NoRedirect, urllib.request.HTTPCookieProcessor(jar if jar is not None else http.cookiejar.CookieJar()))
    t = time.time()
    try:
        r = op.open(urllib.request.Request(url, data=data, headers=h, method=method), timeout=timeout)
    except urllib.error.HTTPError as e:
        r = e
    except Exception as e:  # connection error / timeout
        return 0, str(e), {}, time.time() - t
    txt = r.read().decode(errors="replace")
    return r.status if hasattr(r, "status") else r.code, txt, dict(r.headers), time.time() - t

def jl(s):
    try: return json.loads(s)
    except Exception: return None

def check(name, ok, detail="", gap=False):
    tag = ("GAP" if gap else "FAIL") if not ok else "PASS"
    if gap and ok: tag = "PASS"
    results.append((tag, name, detail)); print(f"{tag:5} {name} :: {detail}", flush=True)

def compose(*a): return subprocess.run(["docker", "compose", "-f", COMPOSE, *a], capture_output=True, text=True)

def wait_for(what, f, secs=90):
    end = time.time() + secs
    while time.time() < end:
        try:
            if f(): return
        except Exception: pass
        time.sleep(0.7)
    raise SystemExit(f"timeout waiting for {what}")

# ---------------- MP stub ----------------
MP = {"projects": [{"id": 1, "projectName": "p1"}, {"id": 2, "projectName": "p2"}], "users": {}, "subjects": {}}
def ru(login, pname, identity=None, i=1):
    return {"id": i, "externalLink": None, "externalId": None, "status": "ACTIVATED", "group": None, "dateOfBirth": None,
            "enrollmentDate": "2026-01-01T00:00:00Z", "personName": None, "roles": [], "sources": [], "attributes": {},
            "login": login, "identity": identity, "project": next((p for p in MP["projects"] if p["projectName"] == pname), None)}
def in_p(u, p): return p in (u["_p"] if isinstance(u["_p"], list) else [u["_p"]])
class MPH(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def _send(self, code, obj):
        b = json.dumps(obj).encode(); self.send_response(code); self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def _body(self):
        n = int(self.headers.get("Content-Length") or 0); return self.rfile.read(n).decode() if n else ""
    def do_GET(self):
        p = urllib.parse.urlparse(self.path).path
        if p == "/management/health": return self._send(200, {"status": "UP"})
        if p == "/api/projects": return self._send(200, MP["projects"])
        parts = p.strip("/").split("/")
        if p == "/api/organizations": return self._send(200, [{"id": 5, "name": "org1"}])
        if parts[:2] == ["api", "projects"] and len(parts) == 4 and parts[3] == "users": return self._send(200, [{k: v for k, v in u.items() if k != "_p"} for u in MP["users"].values() if in_p(u, parts[2])])
        if parts[:2] == ["api", "projects"] and len(parts) == 5 and parts[3] == "users":
            u = MP["users"].get(parts[4]); return self._send(200, {k: v for k, v in u.items() if k != "_p"}) if u and in_p(u, parts[2]) else self._send(404, {})
        if parts[:2] == ["api", "projects"] and len(parts) == 4 and parts[3] == "subjects": return self._send(200, [{k: v for k, v in u.items() if k != "_p"} for u in MP["subjects"].values() if u["_p"] == parts[2]])
        if parts[:2] == ["api", "subjects"] and len(parts) == 3:
            u = MP["subjects"].get(parts[2]); return self._send(200, {k: v for k, v in u.items() if k != "_p"}) if u else self._send(404, {})
        self._send(404, {})
    def _w(self, code):
        b = self._body(); writes.append((self.command, self.path, b)); self._send(code, jl(b) or {})
    def do_PUT(self): self._w(200)
    def do_POST(self):
        if self.path == "/api/users":  # upstream MP answers with its User entity, resetKey included (N-2)
            b = self._body(); writes.append((self.command, self.path, b))
            return self._send(201, {**(jl(b) or {}), "id": 99, "activated": False, "resetKey": "rk-secret", "resetDate": "2026-12-16T00:00:00Z"})
        self._w(201 if "/users" in self.path else 200)

# ---------------- setup ----------------
def tup(ns, obj, rel, subj):
    body = {"namespace": ns, "object": obj, "relation": rel}
    body.update({"subject_set": {"namespace": subj[0], "object": subj[1], "relation": ""}} if isinstance(subj, tuple) else {"subject_id": subj})
    s, t, _, _ = call("PUT", f"{KETO_W}/admin/relation-tuples", body=body)
    assert s == 201, (s, t, body)

def seed():
    tup("Project", "p1", "admins", "alice"); tup("Project", "p2", "admins", "bob"); tup("Project", "p1", "analysts", "ana")
    tup("Platform", "radar", "sys_admins", "root")
    tup("Platform", "radar", "sys_admins", "sa")
    tup("User", "norole", "projects", ("Project", "p1"))
    tup("Subject", "multi-sub", "project", ("Project", "p1")); tup("Subject", "multi-sub", "self", "multi-sub")
    for u, p in [("carol", "p1"), ("alice", "p1"), ("ana", "p1"), ("dave", "p2"), ("bob", "p2"), ("multi", "p1"), ("multi", "p2"), ("sa", "p1")]:
        tup("User", u, "projects", ("Project", p))
    for s, p in [("p1-sub1", "p1"), ("p1-sub2", "p1"), ("p2-sub1", "p2")]:
        tup("Subject", s, "project", ("Project", p)); tup("Subject", s, "self", s)

def mk_identity(schema, email, projects=None, login=None, admin_meta=True, roles=None):
    body = {"schema_id": schema, "traits": {"email": email, "projects": projects or [], "extra": {"kept": [1, "two"]}}, "state": "active"}
    if admin_meta: body["metadata_admin"] = {"seed": True}  # real Kratos omits an empty metadata_admin; see finding F-KRATOS-DECODE
    # As MP writes it; sources and aud are not in user-service's model and must survive its writes (R36).
    if login: body["metadata_public"] = {"mp_login": login, "roles": roles or [], "scope": [], "authorities": [], "sources": ["src-1"], "aud": ["res_x"]}
    s, t, _, _ = call("POST", f"{KRATOS}/admin/identities", body=body); assert s == 201, (s, t)
    return jl(t)["id"]

ID = {}
def seed_kratos():
    for login, p, roles in [("carol", "p1", ["p1:ROLE_PROJECT_ANALYST"]), ("alice", "p1", ["p1:ROLE_PROJECT_ADMIN"]), ("ana", "p1", ["p1:ROLE_PROJECT_ANALYST"]),
                            ("dave", "p2", ["p2:ROLE_PROJECT_ANALYST"]), ("bob", "p2", ["p2:ROLE_PROJECT_ADMIN"]),
                            ("multi", ["p1", "p2"], ["p1:ROLE_PROJECT_ANALYST", "p2:ROLE_PROJECT_ANALYST"]), ("sa", "p1", ["ROLE_SYS_ADMIN", "p1:ROLE_PROJECT_ADMIN"])]:
        ID[login] = mk_identity("researcher", f"{login}@example.org", login=login, roles=roles)
        MP["users"][login] = {**ru(login, None, ID[login], len(MP["users"]) + 1), "_p": p}
    # Role data incomplete: neither Kratos nor MP lists norole's roles (M-2).
    ID["norole"] = mk_identity("researcher", "norole@example.org", login="norole")
    MP["users"]["norole"] = {**ru("norole", None, ID["norole"], 40), "_p": "p1"}
    # A participant enrolled in p1 and p2, as MP's metadata says (R49).
    ID["multi-sub"] = mk_identity("subject", "multi-sub@example.org", [{"id": "p1", "name": None, "userId": "multi-sub"}], login="multi-sub",
                                  roles=["p1:ROLE_PARTICIPANT", "p2:ROLE_PARTICIPANT"])
    MP["subjects"]["multi-sub"] = {**ru("multi-sub", "p1", ID["multi-sub"], 41), "_p": "p1"}
    # MP joins nothing by email: an MP user whose login is dave's address is not dave (R39).
    MP["users"]["dave@example.org"] = {**ru("dave@example.org", None, None, 50), "_p": "p1"}
    for s, p in [("p1-sub1", "p1"), ("p1-sub2", "p1"), ("p2-sub1", "p2")]:
        # MP links the identity (metadata_public.mp_login) when it creates the subject; version is the SEP UI's.
        ID[s] = mk_identity("subject", f"{s}@example.org", [{"id": p, "name": None, "userId": s, "version": "3"}], login=s)
        MP["subjects"][s] = {**ru(s, p, ID[s], len(MP["subjects"]) + 1), "_p": p}

def hydra_clients():
    for cid in ["platform_backend", "app-client", "delegate-api", "rogue-client"]: call("DELETE", f"{HYDRA_ADM}/admin/clients/{cid}")
    cc = lambda cid, aud: {"client_id": cid, "client_secret": "s3cret-s3cret", "grant_types": ["client_credentials"], "audience": [aud], "scope": "read", "token_endpoint_auth_method": "client_secret_post"}
    for c in [cc("platform_backend", "res_ManagementPortal"), cc("delegate-api", "platform-backend"), cc("rogue-client", "platform-backend"),
              {"client_id": "app-client", "client_secret": "s3cret-s3cret", "grant_types": ["authorization_code"], "response_types": ["code"],
               "redirect_uris": ["http://localhost:9/cb"], "audience": ["platform-backend"], "scope": "openid", "token_endpoint_auth_method": "client_secret_post"}]:
        s, t, _, _ = call("POST", f"{HYDRA_ADM}/admin/clients", body=c); assert s == 201, (s, t)

def client_token(cid):
    s, t, _, _ = call("POST", f"{HYDRA_PUB}/oauth2/token", {"Content-Type": "application/x-www-form-urlencoded"},
                      f"grant_type=client_credentials&client_id={cid}&client_secret=s3cret-s3cret&audience=platform-backend&scope=read")
    assert s == 200, (s, t); return jl(t)["access_token"]

def user_token(user_name):
    jar = http.cookiejar.CookieJar(); enc = urllib.parse.quote
    fix = lambda u: u.replace("http://hydra:4444", HYDRA_PUB)
    q = "client_id=app-client&response_type=code&scope=openid&state=state-12345678&audience=platform-backend&redirect_uri=" + enc("http://localhost:9/cb", safe="")
    loc = lambda h: h.get("Location") or h.get("location") or ""
    _, _, h, _ = call("GET", f"{HYDRA_PUB}/oauth2/auth?{q}", jar=jar)
    lc = loc(h).split("login_challenge=")[1].split("&")[0]
    s, t, _, _ = call("PUT", f"{HYDRA_ADM}/admin/oauth2/auth/requests/login/accept?login_challenge={lc}", body={"subject": user_name}, jar=jar)
    _, _, h, _ = call("GET", fix(jl(t)["redirect_to"]), jar=jar)
    cc = loc(h).split("consent_challenge=")[1].split("&")[0]
    s, t, _, _ = call("PUT", f"{HYDRA_ADM}/admin/oauth2/auth/requests/consent/accept?consent_challenge={cc}",
                      body={"grant_scope": ["openid"], "grant_access_token_audience": ["platform-backend"], "session": {"access_token": {"user_name": user_name}}}, jar=jar)
    _, _, h, _ = call("GET", fix(jl(t)["redirect_to"]), jar=jar)
    code = loc(h).split("code=")[1].split("&")[0]
    s, t, _, _ = call("POST", f"{HYDRA_PUB}/oauth2/token", {"Content-Type": "application/x-www-form-urlencoded"},
                      f"grant_type=authorization_code&code={code}&client_id=app-client&client_secret=s3cret-s3cret&redirect_uri=" + enc("http://localhost:9/cb", safe=""))
    assert s == 200, (s, t); return jl(t)["access_token"]

def api(tok, method, path, body=None, base=OATH, timeout=60):
    return call(method, f"{base}/user-service{path}", {"Authorization": f"Bearer {tok}"}, body, timeout=timeout)

def kratos_get(i): return jl(call("GET", f"{KRATOS}/admin/identities/{i}")[1])
# A JSON Patch: a PUT of schema_id/traits/state would erase metadata_public (mp_login), as user-service once did.
def reactivate(i): call("PATCH", f"{KRATOS}/admin/identities/{i}", body=[{"op": "replace", "path": "/state", "value": "active"}])
def nwrites(): return len(writes)

# ---------------- scenarios ----------------
def main():
    srv = ThreadingHTTPServer(("127.0.0.1", MP_PORT), MPH); threading.Thread(target=srv.serve_forever, daemon=True).start()
    wait_for("hydra", lambda: call("GET", f"{HYDRA_ADM}/health/ready")[0] == 200)
    wait_for("keto", lambda: call("GET", f"{KETO_R}/health/ready")[0] == 200)
    wait_for("kratos", lambda: call("GET", f"{KRATOS}/admin/health/ready")[0] == 200)
    hydra_clients(); seed(); seed_kratos()
    cfg = open(f"{SCRATCH}/user-service.yaml", "w")
    cfg.write(f"""server: {{baseUri: "http://0.0.0.0:47120/", isJmxEnabled: false}}
serviceAuth: {{clientId: platform_backend, clientSecret: s3cret-s3cret, tokenEndpoint: "{HYDRA_PUB}/oauth2/token"}}
gateway: {{jwksUrl: "{H}:47122/.well-known/jwks.json", issuer: "http://oathkeeper.test/", audience: "user-service"}}
keto: {{readUrl: "{KETO_R}"}}
kratos: {{baseUrl: "{KRATOS}", timeoutSeconds: 5, maxRetries: 3, endpoints: {{identities: "/admin/identities", identity: "/admin/identities/{{id}}", health: "/admin/health/ready"}}}}
managementPortal: {{baseUrl: "{H}:{MP_PORT}", timeoutSeconds: 5, maxRetries: 3}}
serviceClients: [delegate-api]
logging: {{level: INFO, file: "{SCRATCH}/user-service.log"}}
"""); cfg.close()
    proc = subprocess.Popen(["java", "-jar", JAR, f"{SCRATCH}/user-service.yaml"], stdout=open(f"{SCRATCH}/user-service.out", "w"), stderr=subprocess.STDOUT)
    try:
        wait_for("user-service", lambda: call("GET", f"{US}/health")[0] in (200, 503), 90)
        wait_for("oathkeeper rules", lambda: call("GET", f"{OATH}/user-service/health")[0] in (200, 503), 60)
        run(); 
    finally:
        proc.terminate()
        try: proc.wait(10)
        except Exception: proc.kill()
        srv.shutdown()

def run():
    T = {n: user_token(n) for n in ["alice", "bob", "ana", "carol", "root", "p1-sub1", "p1-sub2", "p2-sub1", "multi-sub"]}

    # I9: the health metric is built by HK2 (it failed at boot before)
    s, t, _, _ = call("GET", f"{US}/health"); check("I9 GET /health computes the user-service metric", s in (200, 503) and "kratos" in t, f"status={s} {t[:120]}")
    svc, rogue = client_token("delegate-api"), client_token("rogue-client")

    # S1 exploit closed
    for name, tok, base in [("bearer-anything direct", "anything", US), ("raw hydra user token direct", T["alice"], US), ("raw hydra service token direct", rogue, US),
                            ("bearer-anything via oathkeeper", "anything", OATH)]:
        w0 = nwrites(); s, t, _, _ = api(tok, "PUT", f"/project/p1/user/{ID['carol']}", {"personName": "x"}, base=base)
        check(f"S1 {name} -> 401", s == 401 and nwrites() == w0, f"status={s}")
    s, *_ = call("GET", f"{US}/user-service/project/p1/users"); check("S1 no Authorization header direct -> 401", s == 401, f"status={s}")
    s, *_ = call("GET", f"{US}/health"); check("S1 GET /health public", s in (200, 503), f"status={s}")
    s, *_ = call("PUT", f"{US}/health", {"Authorization": "Bearer x"}, {}); check("S1 non-GET /health not public (401/404/405)", s in (401, 404, 405), f"status={s}")

    # S2 forbidden body changes, Kratos unchanged
    before = {k: kratos_get(ID[k]) for k in ["carol", "p1-sub1"]}; w0 = nwrites()
    mp = {"roles": ["SYS_ADMIN"], "scope": ["SUBJECT.UPDATE"], "mp_login": "carol", "authorities": ["ROLE_SYS_ADMIN"]}
    cases = [("PUT user metadataPublic (alice, p1)", "alice", f"/project/p1/user/{ID['carol']}", {"metadataPublic": mp}),
             ("PUT user traits.projects changed", "alice", f"/project/p1/user/{ID['carol']}", {"traits": {"email": "carol@example.org", "projects": [{"id": "p2", "name": None, "userId": "x"}]}}),
             ("PUT participant traits without projects (would wipe)", "alice", f"/project/p1/participants/{ID['p1-sub1']}", {"traits": {"email": "p1-sub1@example.org"}}),
             ("PUT participant metadataPublic (alice)", "alice", f"/project/p1/participants/{ID['p1-sub1']}", {"metadataPublic": {**mp, "mp_login": "p1-sub1"}}),
             ("PUT participant traits.projects changed", "alice", f"/project/p1/participants/{ID['p1-sub1']}", {"traits": {"email": "p1-sub1@example.org", "projects": [{"id": "p2", "name": None, "userId": "p2-sub1"}]}}),
             ("participant PUT self metadataPublic", "p1-sub1", f"/project/p1/participants/{ID['p1-sub1']}", {"metadataPublic": {**mp, "mp_login": "p1-sub1"}}),
             ("participant PUT self traits.projects changed", "p1-sub1", f"/project/p1/participants/{ID['p1-sub1']}", {"traits": {"email": "p1-sub1@example.org", "projects": [{"id": "p2", "name": None, "userId": "p2-sub1"}]}})]
    for n, who, path, body in cases:
        s, t, _, _ = api(T[who], "PUT", path, body); check(f"S2 {n} -> 400", s == 400, f"status={s}")
    s, t, _, _ = api(svc, "PUT", f"/project/p1/user/{ID['carol']}", {"metadataPublic": mp}); check("S2 service client metadataPublic -> 400", s == 400, f"status={s}")
    after = {k: kratos_get(ID[k]) for k in before}
    check("S2 Kratos identities unchanged (full JSON incl. updated_at)", before == after and nwrites() == w0, f"mp_writes={nwrites() - w0}")

    # S3 per-project user routes
    w0 = nwrites(); s, t, _, _ = api(T["alice"], "PUT", f"/project/p1/user/{ID['carol']}", {"personName": "Carol C"}); check("S3 alice (p1 admin) PUT p1 user -> 200", s == 200, f"status={s} {t[:160]}")
    check("S3 ... MP write happened", nwrites() > w0, "")
    w0 = nwrites(); s, *_ = api(T["alice"], "PUT", f"/project/p2/user/{ID['dave']}", {"personName": "x"}); check("S3 alice PUT p2 user -> 403", s == 403 and nwrites() == w0, f"status={s}")
    s, *_ = api(T["alice"], "PUT", f"/project/p1/user/{ID['dave']}", {"personName": "x"}); check("S3 alice PUT p2 identity via p1 path -> 404 (IDOR)", s == 404 and nwrites() == w0, f"status={s}")
    s, *_ = api(T["bob"], "PUT", f"/project/p1/user/{ID['carol']}", {"personName": "x"}); check("S3 bob (p2 admin) PUT p1 user -> 403", s == 403 and nwrites() == w0, f"status={s}")
    s, *_ = api(T["alice"], "PUT", f"/project/1/user/{ID['carol']}", {"personName": "Carol D"}); check("S3 numeric project id 1 resolves to p1 -> 200", s == 200, f"status={s}")
    s, *_ = api(T["alice"], "PUT", f"/project/2/user/{ID['dave']}", {"personName": "x"}); check("S3 numeric project id 2 (p2) -> 403", s == 403, f"status={s}")
    s, *_ = api(T["alice"], "GET", "/project/p2/users"); check("S3 alice GET p2 users -> 403", s == 403, f"status={s}")
    s, *_ = api(T["alice"], "GET", "/project/p1/users"); check("S3 alice GET p1 users -> 200", s == 200, f"status={s}")
    s, *_ = api(T["alice"], "GET", f"/project/p1/user/email/carol@example.org"); check("S3 alice GET p1 user by email -> 200", s == 200, f"status={s}")
    s, *_ = api(T["alice"], "GET", f"/project/p1/user/email/dave@example.org"); check("S3 alice GET p2 user by email via p1 -> 404", s == 404, f"status={s}")
    s, *_ = api(T["bob"], "POST", "/recovery", {"email": "carol@example.org"}); check("S3 bob recovery for p1 researcher -> 403", s == 403, f"status={s}")
    s, *_ = api(T["alice"], "POST", "/recovery", {"email": "nobody@example.org"}); check("S3 recovery unknown email -> 403 (no probing)", s == 403, f"status={s}")

    # S4 participants
    w0 = nwrites(); s, t, _, _ = api(T["p1-sub1"], "PUT", f"/project/p1/participants/{ID['p1-sub1']}", {"personName": "Me"})
    check("S4 R41 participant changes own MP fields -> 403", s == 403 and nwrites() == w0, f"status={s} {t[:160]}")
    s, t, _, _ = api(T["p1-sub1"], "PUT", f"/project/p1/participants/{ID['p1-sub1']}", {"studyGroup": "g", "status": "DEACTIVATED"})
    check("S4 R41 participant changes own group/status -> 403", s == 403 and nwrites() == w0, f"status={s}")
    s, t, _, _ = api(T["p1-sub1"], "PUT", f"/project/p1/participants/{ID['p1-sub1']}", {"email": "p1-sub1-new@example.org"}); em = kratos_get(ID["p1-sub1"])["traits"]["email"]
    check("S4 R41 participant changes own email -> 200 (Kratos only)", s == 200 and em == "p1-sub1-new@example.org" and nwrites() == w0, f"status={s} email_changed={em != 'p1-sub1@example.org'}")
    api(T["alice"], "PUT", f"/project/p1/participants/{ID['p1-sub1']}", {"email": "p1-sub1@example.org"})
    w0 = nwrites(); s, *_ = api(T["p1-sub1"], "PUT", f"/project/p1/participants/{ID['p1-sub2']}", {"personName": "x"}); check("S4 participant updates other participant (same project) -> 403", s == 403 and nwrites() == w0, f"status={s}")
    s, *_ = api(T["p1-sub1"], "PUT", f"/project/p2/participants/{ID['p2-sub1']}", {"personName": "x"}); check("S4 participant updates participant of p2 -> 403", s == 403 and nwrites() == w0, f"status={s}")
    s, *_ = api(T["p1-sub1"], "PUT", f"/project/p2/participants/{ID['p1-sub1']}", {"personName": "x"}); check("S4 participant own id under wrong project -> 404", s == 404 and nwrites() == w0, f"status={s}")
    s, *_ = api(T["p1-sub1"], "PUT", f"/project/p1/user/{ID['carol']}", {"personName": "x"}); check("S4 participant PUT researcher user -> 403", s == 403 and nwrites() == w0, f"status={s}")
    for n, m, p, b in [("GET users list", "GET", "/project/p1/users", None), ("GET participants list", "GET", "/project/p1/participants", None),
                       ("POST participant", "POST", "/project/p1/participants", {"email": "n@example.org", "projectUserId": "new1"}),
                       ("POST user", "POST", "/project/p1/users", {"login": "n", "email": "n@example.org"})]:
        s, *_ = api(T["p1-sub1"], m, p, b); check(f"S4 participant {n} -> 403", s == 403, f"status={s}")
    s, *_ = api(T["p1-sub1"], "GET", f"/project/p1/participants/{ID['p1-sub1']}"); check("S4 participant GET self -> 200", s == 200, f"status={s}")
    s, *_ = api(T["p1-sub1"], "GET", f"/project/p1/participants/{ID['p1-sub2']}"); check("S4 participant GET other participant -> 403", s == 403, f"status={s}")
    s, *_ = api(T["alice"], "PUT", f"/project/p1/participants/{ID['p1-sub1']}", {"personName": "By staff"}); check("S4 researcher alice PUT p1 participant -> 200", s == 200, f"status={s}")
    s, *_ = api(T["alice"], "PUT", f"/project/p2/participants/{ID['p2-sub1']}", {"personName": "x"}); check("S4 researcher alice PUT p2 participant -> 403", s == 403, f"status={s}")
    s, *_ = api(T["alice"], "GET", "/project/p2/participants"); check("S4 researcher alice GET p2 participants -> 403", s == 403, f"status={s}")

    # S5 state changes need *_UPDATE. ana = analyst: SUBJECT_* yes, USER_* no (per OPL, radar-auth parity)
    s, *_ = api(T["ana"], "GET", "/project/p1/users"); check("S5 analyst GET users (no USER_READ) -> 403", s == 403, f"status={s}")
    w0 = nwrites(); s, *_ = api(T["ana"], "PUT", f"/project/p1/user/{ID['carol']}", {"state": "inactive"}); st = kratos_get(ID["carol"])["state"]
    check("S5 analyst deactivates user (no USER_UPDATE) -> 403, Kratos still active", s == 403 and st == "active" and nwrites() == w0, f"status={s} state={st}")
    s, *_ = api(T["p1-sub2"], "PUT", f"/project/p1/participants/{ID['p1-sub1']}", {"state": "inactive"}); st = kratos_get(ID["p1-sub1"])["state"]
    check("S5 other participant deactivates participant -> 403, Kratos still active", s == 403 and st == "active", f"status={s} state={st}")
    s, *_ = api(T["bob"], "PUT", f"/project/p1/participants/{ID['p1-sub1']}", {"state": "inactive"}); st = kratos_get(ID["p1-sub1"])["state"]
    check("S5 p2 admin deactivates p1 participant -> 403, Kratos still active", s == 403 and st == "active", f"status={s} state={st}")
    s, t, _, _ = api(T["ana"], "PUT", f"/project/p1/participants/{ID['p1-sub1']}", {"state": "inactive"}); st = kratos_get(ID["p1-sub1"])["state"]
    check("S5 analyst (has SUBJECT_UPDATE) deactivates participant -> 200, Kratos inactive", s == 200 and st == "inactive", f"status={s} state={st}")
    s, t, _, _ = api(T["alice"], "PUT", f"/project/p1/participants/{ID['p1-sub1']}", {"state": "active"}); st = kratos_get(ID["p1-sub1"])["state"]
    check("S5 admin reactivates participant -> 200, Kratos active", s == 200 and st == "active", f"status={s} state={st}")
    s, t, _, _ = api(T["alice"], "PUT", f"/project/p1/user/{ID['carol']}", {"state": "inactive"}); st = kratos_get(ID["carol"])["state"]
    check("S5 admin deactivates user -> 200, Kratos inactive", s == 200 and st == "inactive", f"status={s} state={st}")
    s, *_ = api(T["alice"], "PUT", f"/project/p1/user/{ID['carol']}", {"state": "active"}); st = kratos_get(ID["carol"])["state"]
    check("S5 admin reactivates user -> 200, Kratos active", s == 200 and st == "active", f"status={s} state={st}")
    s, *_ = api(T["alice"], "PUT", f"/project/p2/participants/{ID['p2-sub1']}", {"state": "inactive"}); st = kratos_get(ID["p2-sub1"])["state"]
    check("S5 p1 admin deactivates p2 participant -> 403, unchanged", s == 403 and st == "active", f"status={s} state={st}")
    s, t, _, _ = api(T["p1-sub1"], "PUT", f"/project/p1/participants/{ID['p1-sub1']}", {"state": "inactive"}); st = kratos_get(ID["p1-sub1"])["state"]
    check("S5 R41 participant deactivates ITSELF -> 403, Kratos still active", s == 403 and st == "active", f"status={s} state={st}")
    reactivate(ID['p1-sub1'])

    # S8 real-Kratos decode: identity without metadata_admin (what Kratos returns for most identities)
    nm = mk_identity("subject", "nometa@example.org", [{"id": "p1", "name": None, "userId": "p1-nometa"}], admin_meta=False)
    tup("Subject", "p1-nometa", "project", ("Project", "p1")); tup("Subject", "p1-nometa", "self", "p1-nometa")
    MP["subjects"]["p1-nometa"] = {**ru("p1-nometa", "p1", nm, 99), "_p": "p1"}
    call("PATCH", f"{KRATOS}/admin/identities/{nm}", body=[{"op": "add", "path": "/metadata_public", "value": {"mp_login": "p1-nometa"}}])
    raw = kratos_get(nm); s, t, _, _ = api(T["alice"], "PUT", f"/project/p1/participants/{nm}", {"personName": "x"})
    check("S8 real Kratos identity created without metadata_admin is readable (PUT participant -> 200)", s == 200, f"status={s} metadata_admin_key_in_GET={'metadata_admin' in raw}")

    # S7 findings (pre-ruling gaps)
    w0 = nwrites()
    s, t, _, _ = api(rogue, "GET", "/project/p1/users"); check("S7a R32 arbitrary client-credentials client GET p1 users -> 403", s == 403, f"status={s}")
    s, t, _, _ = api(rogue, "PUT", f"/project/p2/user/{ID['dave']}", {"personName": "Rogue wrote this"}); check("S7a R32 arbitrary client PUT p2 user -> 403", s == 403, f"status={s}")
    s, t, _, _ = api(rogue, "PUT", f"/project/p2/participants/{ID['p2-sub1']}", {"state": "inactive"}); st = kratos_get(ID["p2-sub1"])["state"]
    check("S7a R32 arbitrary client deactivates p2 participant -> 403", s == 403, f"status={s} kratos_state={st}")
    reactivate(ID['p2-sub1'])
    s, *_ = api(rogue, "GET", f"/project/p1/user/{ID['carol']}"); check("S7a arbitrary client on non-internal route -> 403", s == 403, f"status={s}")
    s, *_ = api(svc, "GET", "/project/p1/users"); check("S7a delegate-api client on internal route (control) -> 200", s == 200, f"status={s}")
    for m, p in [("GET", "/project/p1/users"), ("PUT", f"/project/p1/user/{ID['carol']}")]:
        s, t, _, _ = api(T["root"], m, p, {"personName": "sa"} if m == "PUT" else None); check(f"S7b R31 SYS_ADMIN {m} {p.split('/')[3]} on p1 -> 200", s == 200, f"status={s}")
    s, *_ = api(T["root"], "GET", "/project/p2/participants"); check("S7b R31 SYS_ADMIN GET p2 participants -> 200", s == 200, f"status={s}")
    w0 = nwrites()
    role_body = {"login": "newuser", "email": "newuser@example.org", "authorities": ["ROLE_SYS_ADMIN"], "roles": [{"name": "ROLE_PROJECT_ADMIN:p2"}, {"name": "ROLE_SYS_ADMIN"}]}
    s, t, _, _ = api(T["alice"], "POST", "/project/p1/users", role_body); fwd = writes[-1][2] if nwrites() > w0 else ""
    check("S7c R35 POST user with login/authorities/bare roles -> 400, nothing sent to MP", s == 400 and nwrites() == w0, f"status={s}")
    for n, role in [("p2 project role", {"projectName": "p2", "authorityName": "ROLE_PROJECT_ADMIN"}), ("SYS_ADMIN", {"authorityName": "ROLE_SYS_ADMIN"}),
                    ("org role", {"organizationName": "org1", "authorityName": "ROLE_ORGANIZATION_ADMIN"})]:
        s, *_ = api(T["alice"], "POST", "/project/p1/users", {"email": "newuser@example.org", "roles": [role]})
        check(f"S7c R35 p1 admin grants {n} -> 403, nothing sent to MP", s == 403 and nwrites() == w0, f"status={s}")
    s, t, _, _ = api(T["alice"], "POST", "/project/p1/users", {"email": "newuser@example.org", "firstName": "N", "roles": [{"projectName": "p1", "authorityName": "ROLE_PROJECT_ANALYST"}]})
    fwd = jl(writes[-1][2]) if nwrites() > w0 else {}
    check("S7c R35 p1 admin creates p1 analyst -> 201, MP gets a generated login and checked fields only",
          s == 201 and set(fwd) == {"login", "firstName", "lastName", "email", "langKey", "roles"} and fwd["login"] != "newuser" and fwd["roles"][0].get("projectId") == 1,
          f"status={s} fields={sorted(fwd)}")
    created = jl(t) or {}
    check("N-2 created user comes back without MP's resetKey", s == 201 and "resetKey" not in t and "rk-secret" not in t and created.get("id") == 99, f"keys={sorted(created)}")
    check("R48 create user goes to upstream MP POST /api/users", nwrites() > w0 and writes[-1][:2] == ("POST", "/api/users"), f"{writes[-1][:2] if nwrites() > w0 else None}")
    s, *_ = api(T["root"], "POST", "/project/p1/users", {"email": "newadmin@example.org", "roles": [{"authorityName": "ROLE_SYS_ADMIN"}]})
    check("S7c R35 SYS_ADMIN grants SYS_ADMIN -> 201", s == 201, f"status={s}")

    # I1/R34: email or state of a researcher with roles beyond the caller's
    before = kratos_get(ID["multi"]); w0 = nwrites()
    s, *_ = api(T["alice"], "PUT", f"/project/p1/user/{ID['multi']}", {"email": "taken-over@example.org"}); check("I1 p1 admin changes email of p1+p2 researcher -> 403", s == 403, f"status={s}")
    s, *_ = api(T["alice"], "PUT", f"/project/p1/user/{ID['multi']}", {"state": "inactive"}); check("I1 p1 admin deactivates p1+p2 researcher -> 403", s == 403, f"status={s}")
    s, *_ = api(T["alice"], "POST", "/recovery", {"email": "multi@example.org"}); check("I1 p1 admin recovery for p1+p2 researcher -> 403", s == 403, f"status={s}")
    s, *_ = api(T["alice"], "PUT", f"/project/p1/user/{ID['sa']}", {"email": "taken-over@example.org"}); check("I1 p1 admin changes email of a SYS_ADMIN in p1 -> 403", s == 403, f"status={s}")
    check("I1 ... Kratos unchanged, no MP write", kratos_get(ID["multi"]) == before and nwrites() == w0, "")
    s, *_ = api(T["root"], "PUT", f"/project/p1/user/{ID['multi']}", {"state": "inactive"}); st = kratos_get(ID["multi"])["state"]
    check("I1 SYS_ADMIN deactivates p1+p2 researcher -> 200", s == 200 and st == "inactive", f"status={s} state={st}")
    api(T["root"], "PUT", f"/project/p1/user/{ID['multi']}", {"state": "active"})

    # M-1: services never move accounts; M-2: incomplete role data is a deny; R49: multi-project participants
    w0 = nwrites(); before = {k: kratos_get(ID[k]) for k in ["carol", "p1-sub1", "norole", "multi-sub"]}
    s, *_ = api(svc, "PUT", f"/project/p1/user/{ID['carol']}", {"email": "svc@example.org"}); check("M-1 delegate-api service changes a user's email -> 403", s == 403, f"status={s}")
    s, *_ = api(svc, "PUT", f"/project/p1/participants/{ID['p1-sub1']}", {"state": "inactive"}); check("M-1 delegate-api service deactivates a participant -> 403", s == 403, f"status={s}")
    s, *_ = api(T["alice"], "PUT", f"/project/p1/user/{ID['norole']}", {"email": "x@example.org"}); check("M-2 email change of a researcher with no known roles -> 403", s == 403, f"status={s}")
    s, *_ = api(T["root"], "PUT", f"/project/p1/user/{ID['norole']}", {"state": "inactive"}); check("M-2 ... even for a SYS_ADMIN", s == 403, f"status={s}")
    s, *_ = api(T["alice"], "PUT", f"/project/p1/participants/{ID['multi-sub']}", {"email": "x@example.org"}); check("R49 p1 staff changes email of a p1+p2 participant -> 403", s == 403, f"status={s}")
    s, *_ = api(T["alice"], "POST", "/recovery", {"email": "multi-sub@example.org"}); check("R49 p1 staff recovery for a p1+p2 participant -> 403", s == 403, f"status={s}")
    check("M-1/M-2/R49 ... Kratos unchanged, no MP write", {k: kratos_get(ID[k]) for k in before} == before and nwrites() == w0, "")
    s, *_ = api(T["multi-sub"], "PUT", f"/project/p1/participants/{ID['multi-sub']}", {"email": "multi-sub2@example.org"}); em = kratos_get(ID["multi-sub"])["traits"]["email"]
    check("R49 the participant changes its own email -> 200", s == 200 and em == "multi-sub2@example.org", f"status={s}")
    s, *_ = api(T["root"], "PUT", f"/project/p1/participants/{ID['multi-sub']}", {"state": "inactive"}); st = kratos_get(ID["multi-sub"])["state"]
    check("R49 SYS_ADMIN deactivates a p1+p2 participant -> 200", s == 200 and st == "inactive", f"status={s} state={st}")

    # I3/R36: JSON Patch of email/state only; everything else on the identity survives byte-for-byte
    def kept(i):
        k = kratos_get(i)
        return json.dumps({"metadata_public": k.get("metadata_public"), "metadata_admin": k.get("metadata_admin"), "schema_id": k["schema_id"],
                           "traits": {a: b for a, b in k["traits"].items() if a != "email"}}, sort_keys=True)
    for who, path, body in [("carol", f"/project/p1/user/{ID['carol']}", {"email": "carol2@example.org", "personName": "C"}),
                            ("carol", f"/project/p1/user/{ID['carol']}", {"state": "inactive"}),
                            ("p1-sub2", f"/project/p1/participants/{ID['p1-sub2']}", {"email": "p1-sub2-new@example.org", "studyGroup": "g"}),
                            ("p1-sub2", f"/project/p1/participants/{ID['p1-sub2']}", {"state": "inactive"})]:
        k0 = kept(ID[who]); s, *_ = api(T["alice"], "PUT", path, body); k1 = kept(ID[who])
        check(f"I3 {who} {sorted(body)} -> 200, metadata_public (sources, aud), metadata_admin, traits.projects[].version and unknown traits unchanged",
              s == 200 and k0 == k1, f"status={s} same={k0 == k1}")
    for who, path, body in [("carol", f"/project/p1/user/{ID['carol']}", {"email": "carol@example.org", "state": "active"}),
                            ("p1-sub2", f"/project/p1/participants/{ID['p1-sub2']}", {"email": "p1-sub2@example.org", "state": "active"})]:
        api(T["alice"], "PUT", path, body)

    # I5/R39, R41: lists join by identity id or mp_login; no other project's traits, no metadata_admin
    s, t, _, _ = api(T["alice"], "GET", "/project/p1/users"); rows = jl(t) or []
    fake = [r for r in rows if (r.get("radarInfo") or {}).get("login") == "dave@example.org"]
    check("I5 MP user whose login is dave's address does not get dave's identity", s == 200 and fake and not fake[0].get("kratosInfo"), f"status={s} leaked={bool(fake and fake[0].get('kratosInfo'))}")
    check("R41 user list has no p2 roles, no metadata_admin", "p2:ROLE" not in t and '"seed"' not in t, "")
    s, t, _, _ = api(T["alice"], "GET", f"/project/p1/participants/{ID['p1-sub1']}"); check("R41 participant GET has no metadata_admin", s == 200 and '"seed"' not in t, f"status={s}")

    # I7/R37: the participant's login is MP's metadata_public.mp_login; traits are the participant's to edit
    imp = mk_identity("subject", "imposter@example.org", [{"id": "p1", "name": None, "userId": "p1-sub1"}], login="nobody-sub")
    s, *_ = api(T["alice"], "GET", f"/project/p1/participants/{imp}"); check("I7 identity whose traits claim p1-sub1 is not p1-sub1 (-> 403)", s == 403, f"status={s}")
    s, *_ = api(T["p1-sub1"], "GET", f"/project/p1/participants/{imp}"); check("I7 ... and p1-sub1 cannot read it as itself (-> 403)", s == 403, f"status={s}")

    # S6 outages
    def timed(label, fn, expect, gapflag=False, within=None):
        s, t, _, d = fn(); check(label, s == expect and (within is None or d < within), f"status={s} in {d:.1f}s {t[:100] if s != expect else ''}", gap=gapflag)
    put_user = lambda: api(T["alice"], "PUT", f"/project/p1/user/{ID['carol']}", {"personName": "outage"})
    w0 = nwrites(); compose("pause", "keto"); timed("S6 Keto hang (paused) PUT -> 503", put_user, 503); compose("unpause", "keto")
    check("S6 ... no write during Keto hang", nwrites() == w0, "")
    compose("stop", "keto"); timed("S6 Keto down (stopped) PUT -> 503", put_user, 503); timed("S6 Keto down GET users -> 503", lambda: api(T["alice"], "GET", "/project/p1/users"), 503)
    timed("S6 Keto down, participant self PUT -> 503", lambda: api(T["p1-sub1"], "PUT", f"/project/p1/participants/{ID['p1-sub1']}", {"personName": "x"}), 503)
    s, *_ = api(svc, "GET", "/project/p1/users"); check("S6 Keto down: service client skips Keto (by design) -> 200", s == 200, f"status={s}")
    check("S6 ... no write while Keto down", nwrites() == w0, "")
    compose("start", "keto"); wait_for("keto", lambda: call("GET", f"{KETO_R}/health/ready")[0] == 200); seed()
    timed("S6 Keto back -> 200", put_user, 200)
    w0 = nwrites(); compose("pause", "kratos")
    timed("S6 Kratos hang (paused) PUT user -> 503 in < 13 s (R47)", put_user, 503, within=13); check("S6 ... no MP write during Kratos hang", nwrites() == w0, f"mp_writes={nwrites() - w0}")
    timed("S6 Kratos hang GET users -> 503 in < 13 s (R47)", lambda: api(T["alice"], "GET", "/project/p1/users"), 503, within=13)
    timed("S6 Kratos hang participant PUT -> 503 in < 13 s (R47)", lambda: api(T["alice"], "PUT", f"/project/p1/participants/{ID['p1-sub1']}", {"personName": "x"}), 503, within=13)
    compose("unpause", "kratos")
    w0 = nwrites(); compose("stop", "kratos")
    timed("S6 Kratos down PUT user -> 503", put_user, 503); check("S6 ... no MP write while Kratos down", nwrites() == w0, f"mp_writes={nwrites() - w0}")
    timed("S6 Kratos down participant PUT -> 503", lambda: api(T["alice"], "PUT", f"/project/p1/participants/{ID['p1-sub1']}", {"personName": "x"}), 503)
    timed("S6 Kratos down GET users -> 503", lambda: api(T["alice"], "GET", "/project/p1/users"), 503)
    timed("S6 Kratos down recovery -> 503", lambda: api(T["alice"], "POST", "/recovery", {"email": "carol@example.org"}), 503)
    compose("start", "kratos")

    # I6/R40: the email route, errors and outages above wrote no address to the service's logs
    for f in ["user-service.log", "user-service.out"]:
        try: txt = open(f"{SCRATCH}/{f}", errors="replace").read()
        except FileNotFoundError: txt = ""
        hits = [l for l in txt.splitlines() if "@example.org" in l]
        check(f"I6 {f} has no email addresses", bool(txt.strip()) and not hits, f"lines={len(txt.splitlines())} hits={len(hits)} {hits[:1]}")
    log = open(f"{SCRATCH}/user-service.log", errors="replace").read() if os.path.exists(f"{SCRATCH}/user-service.log") else ""
    check("I6 the log holds the email route, by template", "project/{projectId}/user/email/{email}" in log, f"lines={len(log.splitlines())}")

if __name__ == "__main__":
    try: main()
    finally:
        json.dump(results, open(f"{SCRATCH}/results.json", "w"), indent=1)
        print(f"\nPASS={sum(r[0]=='PASS' for r in results)} FAIL={sum(r[0]=='FAIL' for r in results)} GAP={sum(r[0]=='GAP' for r in results)}")
    sys.exit(1 if any(r[0] == "FAIL" for r in results) else 0)
