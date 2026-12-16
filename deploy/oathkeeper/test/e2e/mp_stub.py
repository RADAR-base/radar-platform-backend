"""MP, Kratos and project/config/data-sources stub for the e2e stack (stdlib only). One process, several ports.
Control (any port 8080 path): POST /__ctl/hang {"on":true} makes every MP answer hang 60 s; POST /__ctl/projects replaces
the project list; GET /__ctl/seen returns what MP was asked (path, whether it had a bearer token)."""
import json, threading, time, urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

STATE = {"hang": False, "ver": 1, "seen": [], "projects": [
    {"id": 1, "projectName": "A", "projectStatus": "ONGOING", "attributes": {"tags": "sleep, covid"}},
    {"id": 2, "projectName": "B", "projectStatus": "ONGOING", "attributes": {}},
    {"id": 3, "projectName": "my study's @x-1_2.v", "projectStatus": None, "attributes": {}},
    {"id": 4, "projectName": "PLAN", "projectStatus": "PLANNING", "attributes": {}},
    {"id": 5, "projectName": "ENDED", "projectStatus": "ENDED", "attributes": {}},
]}


def listed(i):
    e = []
    return {"projectId": str(i), "name": f"n{i}", "description": "", "status": "", "startDate": "", "endDate": "", "location": "",
            "population": {"ageRange": {"min": 0, "max": 0}, "maxParticipants": 0}, "domain": {"area": "", "keywords": e},
            "eligibility": {"inclusion": e, "exclusion": e},
            "design": {"phases": e, "measurements": e, "intervention": {"description": "", "deliveryModes": e}, "outcomes": {"primary": e, "secondary": e}},
            "technology": {"devices": e, "dataTypes": e, "frequency": "", "notes": None}, "analysis": {"features": e, "visualizations": e},
            "contact": {"email": "", "resources": e}}


class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def send(self, code, obj):
        b = (obj if isinstance(obj, str) else json.dumps(obj)).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def go(self):
        n = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(n).decode() if n else ""
        port = self.server.server_address[1]
        raw = self.path
        path = urllib.parse.unquote(urllib.parse.urlparse(raw).path)
        if raw.startswith("/__ctl/"):
            if raw == "/__ctl/hang":
                STATE["hang"] = bool(json.loads(body)["on"])
            elif raw == "/__ctl/ver":
                STATE["ver"] = int(json.loads(body)["ver"])
            elif raw == "/__ctl/projects":
                STATE["projects"] = json.loads(body)
            elif raw == "/__ctl/seen":
                return self.send(200, STATE["seen"])
            return self.send(200, {})
        if path.startswith("/rest-sources/"):  # data-sources-service's REST sources
            return self.send(200, {"users": []})
        if port == 8080:
            if STATE["hang"]:
                time.sleep(60)
            STATE["seen"].append({"path": raw, "bearer": (self.headers.get("Authorization") or "").startswith("Bearer ey")})
            if path == "/managementportal/management/health":
                return self.send(200, {"status": "UP"})
            if not (self.headers.get("Authorization") or "").startswith("Bearer "):
                return self.send(401, {})
            if path == "/managementportal/api/projects":
                if "minimized" in raw:
                    return self.send(200, [{"id": p["id"], "projectName": p["projectName"]} for p in STATE["projects"]])
                return self.send(200, STATE["projects"])
            if path == "/managementportal/api/organizations":
                return self.send(200, [])
            if path.startswith("/managementportal/api/subjects/") and path.endswith("/sources"):  # data-sources-service
                return self.send(200, [])
            pp = path.split("/")  # project-service: /managementportal/api/projects/<id|name>[/participants|/groups]
            if len(pp) >= 5 and pp[2:4] == ["api", "projects"]:
                proj = next((p for p in STATE["projects"] if p["projectName"] == pp[4] or str(p["id"]) == pp[4]), None)
                if proj is None:
                    return self.send(404, {})
                if len(pp) == 5:
                    return self.send(200, proj)
                if pp[5:] in (["participants"], ["groups"]):
                    return self.send(200, [])
            parts = path.split("/")  # '', managementportal, api, projects, <p>, subjects|users
            if len(parts) == 6 and parts[2:4] == ["api", "projects"] and parts[5] in ("subjects", "users"):
                proj = next((p for p in STATE["projects"] if p["projectName"] == parts[4] or str(p["id"]) == parts[4]), None)
                if proj is None:
                    return self.send(404, {})
                if parts[5] == "users":
                    return self.send(200, [])
                return self.send(200, [{"id": 100 + proj["id"], "login": f"s-{proj['projectName']}-v{STATE['ver']}", "status": "ACTIVATED", "roles": [],
                                        "project": {"id": proj["id"], "projectName": proj["projectName"]}}])
            return self.send(404, {})
        if port == 4434:  # Kratos admin
            return self.send(200, [])
        if port == 8082:
            if path == "/project-service/projects":
                return self.send(200, [listed(1), listed(2)])
            return self.send(200, [] if path.endswith(("/groups", "/participants")) else listed(1))
        return self.send(200, [] if path.endswith(("/groups", "/participants")) else {"path": path})

    do_GET = do_POST = do_PUT = do_DELETE = go


for p in (8080, 4434, 8082, 8083, 8084):
    s = ThreadingHTTPServer(("0.0.0.0", p), H)
    s.daemon_threads = True
    threading.Thread(target=s.serve_forever, daemon=True).start()
print("stub up", flush=True)
threading.Event().wait()
