"""Standard-library load test. Creates a unique dataset on the selected API instance."""
import argparse
import concurrent.futures
import json
import statistics
import time
import urllib.error
import urllib.request
import uuid
from collections import Counter


def post(base, path, body):
    request = urllib.request.Request(
        base + path,
        data=json.dumps(body).encode(),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    started = time.perf_counter()
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            return response.status, json.loads(response.read() or b"{}"), time.perf_counter() - started
    except urllib.error.HTTPError as error:
        error.read()
        return error.code, {}, time.perf_counter() - started


def create(base, path, body):
    status, payload, _ = post(base, path, body)
    if status not in (200, 201):
        raise RuntimeError(f"fixture creation failed: {path} returned HTTP {status}")
    return payload["id"]


def percentile(values, percent):
    ordered = sorted(values)
    return ordered[min(len(ordered) - 1, int((len(ordered) - 1) * percent))]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--base-url", default="http://localhost:18080")
    parser.add_argument("--mode", choices=("cap", "cooldown", "activity"), default="cap")
    parser.add_argument("--requests", type=int, default=120)
    parser.add_argument("--workers", type=int, default=16)
    args = parser.parse_args()
    base = args.base_url.rstrip("/")
    run = uuid.uuid4().hex[:12]
    if args.requests < 1 or args.workers < 1:
        parser.error("requests and workers must be positive")

    def user_and_post(index):
        user_id = create(base, "/api/users", {"username": f"load_{run}_{index}", "isPremium": False})
        post_id = create(base, "/api/posts", {"authorId": user_id, "content": f"load test {run} {index}"})
        return post_id

    if args.mode == "cap":
        target = user_and_post(0)
        targets = [target] * args.requests
        with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as fixtures:
            bots = list(fixtures.map(
                lambda i: create(base, "/api/bots", {"name": f"load_bot_{run}_{i}"}),
                range(args.requests),
            ))
    elif args.mode == "cooldown":
        target = user_and_post(0)
        targets = [target] * args.requests
        bot = create(base, "/api/bots", {"name": f"load_bot_{run}"})
        bots = [bot] * args.requests
    else:
        with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as fixtures:
            targets = list(fixtures.map(user_and_post, range(args.requests)))
        bot = create(base, "/api/bots", {"name": f"load_bot_{run}"})
        bots = [bot] * args.requests

    def comment(index):
        status, _, latency = post(base, f"/api/posts/{targets[index]}/comments",
                                  {"authorId": bots[index], "content": f"load comment {run} {index}"})
        return status, latency

    started = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as pool:
        results = list(pool.map(comment, range(args.requests)))
    elapsed = time.perf_counter() - started
    codes = Counter(status for status, _ in results)
    latencies = [latency for _, latency in results]
    report = {
        "mode": args.mode, "run": run, "requests": args.requests, "workers": args.workers,
        "status_counts": dict(sorted(codes.items())), "duration_s": round(elapsed, 3),
        "throughput_rps": round(args.requests / elapsed, 2),
        "latency_ms": {
            "mean": round(statistics.mean(latencies) * 1000, 1),
            "p50": round(percentile(latencies, 0.50) * 1000, 1),
            "p95": round(percentile(latencies, 0.95) * 1000, 1),
            "p99": round(percentile(latencies, 0.99) * 1000, 1),
        },
    }
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
