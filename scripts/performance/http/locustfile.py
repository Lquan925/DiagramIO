"""One read-only scenario per run, using the matching seed.sql dataset."""
import os
from datetime import datetime

from locust import HttpUser, constant, task

OWNER = "11111111-1111-1111-1111-111111111111"
# path, query, expected total
CASES = {
    "owner": ("/diagrams", {}, 20000),
    "owner_type": ("/diagrams", {"diagramType": "UML"}, 10000),
    "owner_title": ("/diagrams", {"title": "needle"}, 206),
    "owner_type_title": ("/diagrams", {"diagramType": "UML", "title": "needle"}, 103),
    "public": ("/diagrams/public", {}, 10000),
    "deep": ("/diagrams", {"page": 500}, 20000),
    "empty": ("/diagrams", {"page": 2000}, 20000),
}
CASE = os.environ.get("BENCH_CASE", "owner")
if CASE not in CASES:
    raise ValueError(f"BENCH_CASE must be one of {list(CASES)}")
TOKEN = os.environ.get("BENCH_TOKEN", "")
if CASE != "public" and not TOKEN:
    raise ValueError("Obtain BENCH_TOKEN before starting Locust")


class DiagramListingUser(HttpUser):
    # Maximum-load closed-loop test; each user has one request in flight.
    wait_time = constant(0)

    @task
    def read_page(self):
        path, extra, total = CASES[CASE]
        params = {"page": 0, "size": 20, **extra}
        headers = {"Accept-Encoding": "identity"}
        if CASE != "public":
            headers["Authorization"] = f"Bearer {TOKEN}"
        with self.client.get(
            "/api/v1" + path, params=params, headers=headers,
            name=CASE, catch_response=True, timeout=30,
        ) as response:
            if response.status_code != 200:
                response.failure(f"HTTP {response.status_code}")
                return
            try:
                body = response.json()
                rows = body["content"]
                expected_size = min(20, max(0, total - params["page"] * 20))
                valid = (
                    body["totalElements"] == total
                    and body["totalPages"] == (total + 19) // 20
                    and body["page"] == params["page"] and body["size"] == 20
                    and len(rows) == expected_size
                    and len({row["id"] for row in rows}) == len(rows)
                )
                for row in rows:
                    valid = valid and "data" not in row
                    valid = valid and (row["isPublic"] if CASE == "public" else row["ownerId"] == OWNER)
                    if "diagramType" in extra:
                        valid = valid and row["diagramType"] == extra["diagramType"]
                    if "title" in extra:
                        valid = valid and extra["title"] in row["title"].lower()
                order = [(datetime.fromisoformat(row["updatedAt"].replace("Z", "+00:00")), row["id"]) for row in rows]
                valid = valid and order == sorted(order, reverse=True)
                if not valid:
                    response.failure("Unexpected count/page/filter/order/metadata")
            except (ValueError, KeyError, TypeError, AttributeError):
                response.failure("Invalid page response")
