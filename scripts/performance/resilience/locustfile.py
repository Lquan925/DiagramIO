"""Experiment 4: Flood /api/v1/auth/login BCrypt path in parallel with diagram reads and Chaos Test."""
import os
import random

from locust import HttpUser, constant, task

FLOOD_WEIGHT = int(os.environ.get("FLOOD_WEIGHT", "3"))
READ_WEIGHT = int(os.environ.get("READ_WEIGHT", "7"))
SPOOF_FLOOD_IPS = os.environ.get("SPOOF_FLOOD_IPS", "true").lower() == "true"
FLOOD_EMAIL = os.environ.get("FLOOD_EMAIL", "uet@gmail.com")
FLOOD_PASSWORD = os.environ.get("FLOOD_PASSWORD", "wrong-password-for-bcrypt-load")
BENCH_TOKEN = os.environ.get("BENCH_TOKEN", "")
DIAGRAM_ID = os.environ.get("DIAGRAM_ID", "")
INCLUDE_HEALTH = os.environ.get("INCLUDE_HEALTH", "false").lower() == "true"


def _auth_headers():
    return {"Authorization": f"Bearer {BENCH_TOKEN}"} if BENCH_TOKEN else {}


def _read_public_diagrams(user):
    with user.client.get(
        "/api/v1/diagrams/public",
        params={"pagination": "cursor", "size": 20},
        headers=_auth_headers(),
        name="GET /api/v1/diagrams/public",
        catch_response=True,
        timeout=15,
    ) as response:
        if response.status_code == 200:
            response.success()
        else:
            response.failure(f"HTTP {response.status_code}")


def _read_single_diagram(user):
    with user.client.get(
        f"/api/v1/diagrams/{DIAGRAM_ID}",
        headers=_auth_headers(),
        name="GET /api/v1/diagrams/{id}",
        catch_response=True,
        timeout=15,
    ) as response:
        if response.status_code == 200:
            response.success()
        else:
            response.failure(f"HTTP {response.status_code}")


def _check_health(user):
    with user.client.get(
        "/api/v1/health",
        name="GET /api/v1/health",
        catch_response=True,
        timeout=5,
    ) as response:
        if response.status_code in (200, 503):
            response.success()
        else:
            response.failure(f"HTTP {response.status_code}")


class AuthLoginFloodUser(HttpUser):
    """Floods POST /api/v1/auth/login to exercise HTTP 429 rate limiting and HTTP 503 BCrypt Bulkhead."""

    weight = FLOOD_WEIGHT
    wait_time = constant(0)

    @task
    def flood_login(self):
        headers = {"Content-Type": "application/json"}
        if SPOOF_FLOOD_IPS:
            # Rotate client IP to bypass per-IP auth rate limit when hitting backend directly.
            headers["X-Forwarded-For"] = f"10.20.{random.randint(1, 250)}.{random.randint(1, 250)}"

        payload = {"email": FLOOD_EMAIL, "password": FLOOD_PASSWORD}
        with self.client.post(
            "/api/v1/auth/login",
            json=payload,
            headers=headers,
            name="POST /api/v1/auth/login",
            catch_response=True,
            timeout=15,
        ) as response:
            if response.status_code in (200, 401, 429, 503):
                response.success()
            else:
                response.failure(f"Unexpected HTTP {response.status_code}")


class DiagramReadUser(HttpUser):
    """Reads diagrams continuously to verify read latency stays healthy under flood or chaos."""

    weight = READ_WEIGHT
    wait_time = constant(0)
    tasks = {_read_public_diagrams: 5}
    if DIAGRAM_ID:
        tasks[_read_single_diagram] = 3
    if INCLUDE_HEALTH:
        tasks[_check_health] = 1
