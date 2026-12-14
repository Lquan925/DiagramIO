"""Thực nghiệm 1 (Mốc 4): Kịch bản Locust 10 / 50 / 100 users đo CQRS + Index Table V8 + Read Replica.

Chạy qua Nginx API Gateway (deploy/multi-instance):
  GET/HEAD -> backend-query (Read Replica + diagram_index)
  PUT/POST -> backend-command (Primary)

Ví dụ chạy 10 / 50 / 100 users:
  BENCH_TOKEN=<jwt> DIAGRAM_ID=<uuid> locust -f scripts/performance/cqrs/locustfile.py \
      --headless --host http://127.0.0.1:8088 -u 100 -r 20 -t 60s --only-summary
"""
import os
import threading
from locust import HttpUser, constant, task

TOKEN = os.environ.get("BENCH_TOKEN", "")
DIAGRAM_ID = os.environ.get("DIAGRAM_ID", "")
WRITE_WEIGHT = int(os.environ.get("WRITE_WEIGHT", "1"))
READ_LIST_WEIGHT = int(os.environ.get("READ_LIST_WEIGHT", "5"))
READ_PUBLIC_WEIGHT = int(os.environ.get("READ_PUBLIC_WEIGHT", "4"))

_version_lock = threading.Lock()
_current_version = int(os.environ.get("INITIAL_VERSION", "1"))


class CqrsMixedLoadUser(HttpUser):
    """Closed-loop load test (wait=0) tương thích phương pháp đo Phase 1."""

    wait_time = constant(0)

    def _auth_headers(self):
        headers = {"Accept": "application/json", "Accept-Encoding": "identity"}
        if TOKEN:
            headers["Authorization"] = f"Bearer {TOKEN}"
        return headers

    @task(READ_LIST_WEIGHT)
    def list_owner_diagrams_cursor(self):
        if not TOKEN:
            return
        with self.client.get(
            "/api/v1/diagrams",
            params={"pagination": "cursor", "size": 20},
            headers=self._auth_headers(),
            name="GET /api/v1/diagrams (cursor, index)",
            catch_response=True,
            timeout=30,
        ) as resp:
            if resp.status_code != 200:
                resp.failure(f"HTTP {resp.status_code}")

    @task(READ_PUBLIC_WEIGHT)
    def list_public_diagrams_cursor(self):
        with self.client.get(
            "/api/v1/diagrams/public",
            params={"pagination": "cursor", "size": 20},
            headers={"Accept": "application/json", "Accept-Encoding": "identity"},
            name="GET /api/v1/diagrams/public (cursor, index)",
            catch_response=True,
            timeout=30,
        ) as resp:
            if resp.status_code != 200:
                resp.failure(f"HTTP {resp.status_code}")

    @task(WRITE_WEIGHT)
    def update_diagram_on_command(self):
        global _current_version
        if not TOKEN or not DIAGRAM_ID:
            return
        with _version_lock:
            ver = _current_version
            payload = {
                "title": f"CQRS Locust Update v{ver + 1}",
                "diagramType": "UML",
                "version": ver,
                "isPublic": True,
                "data": {"nodes": [{"id": "n1", "label": f"v{ver + 1}"}], "edges": []},
            }
            with self.client.put(
                f"/api/v1/diagrams/{DIAGRAM_ID}",
                json=payload,
                headers=self._auth_headers(),
                name="PUT /api/v1/diagrams/{id} (command)",
                catch_response=True,
                timeout=30,
            ) as resp:
                if resp.status_code == 200:
                    _current_version = resp.json().get("version", ver + 1)
                elif resp.status_code == 409:
                    # Resync version nếu có ghi đồng thời ngoài kịch bản
                    detail = self.client.get(
                        f"/api/v1/diagrams/{DIAGRAM_ID}",
                        headers={**self._auth_headers(), "X-Read-Preference": "primary"},
                        name="GET /api/v1/diagrams/{id} (RYOW resync)",
                    )
                    if detail.status_code == 200:
                        _current_version = detail.json().get("version", ver)
                    resp.success()
                else:
                    resp.failure(f"HTTP {resp.status_code}")
