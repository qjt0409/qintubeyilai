#!/usr/bin/env python3
"""Minimal sabr-gateway client (stdlib only). Other apps copy this shape."""
import json
import os
import time
import urllib.request

BASE = os.environ.get("SABR_BASE", "http://127.0.0.1:18765")
KEY = os.environ.get("SABR_API_KEY", "")


def call(method, path, body=None):
    req = urllib.request.Request(
        BASE + path,
        method=method,
        data=json.dumps(body).encode() if body is not None else None,
        headers={"Content-Type": "application/json", "X-Api-Key": KEY},
    )
    try:
        with urllib.request.urlopen(req) as r:
            return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"{}")


if __name__ == "__main__":
    print(call("GET", "/api/v1/capabilities"))
    print(call("GET", "/api/v1/session"))
    # print(call("PUT", "/api/v1/session/cookies", {"cookieHeader": "LOGIN_INFO=...; SAPISID=..."}))
    print(call("POST", "/api/v1/resolve", {"url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ"}))
    status, job = call("POST", "/api/v1/downloads",
                       {"videoId": "dQw4w9WgXcQ", "quality": "1080p", "container": "mkv"})
    print(status, job)
    if status == 202:
        for _ in range(60):
            _, job = call("GET", f"/api/v1/downloads/{job['id']}")
            print(job["state"], job.get("progress"), job.get("errorCode"))
            if job["state"] in ("COMPLETED", "FAILED", "CANCELLED"):
                break
            time.sleep(2)
