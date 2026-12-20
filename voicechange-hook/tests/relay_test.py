#!/usr/bin/env python3
"""Host smoke test for vc_rvc_relay --echo and normal (TCP<->AF_UNIX) modes."""
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import time

RELAY = sys.argv[1]


def recv_n(sock, n):
    data = b""
    while len(data) < n:
        chunk = sock.recv(n - len(data))
        if not chunk:
            raise AssertionError("unexpected EOF (got %d/%d)" % (len(data), n))
        data += chunk
    return data


def wait_path(path, timeout=3.0):
    end = time.time() + timeout
    while time.time() < end:
        if os.path.exists(path):
            return
        time.sleep(0.01)
    raise AssertionError("path did not appear: " + path)


def free_port():
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


def stop(p):
    p.terminate()
    try:
        p.wait(timeout=2)
    except subprocess.TimeoutExpired:
        p.kill()
        p.wait()


tmp = tempfile.mkdtemp(prefix="vc_relay_test_")
log = os.path.join(tmp, "relay.log")
try:
    # ---- echo mode ----
    sock_path = os.path.join(tmp, "echo.sock")
    p = subprocess.Popen([RELAY, "--echo", "--socket", sock_path, "--log", log])
    try:
        wait_path(sock_path)
        c = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        c.settimeout(2)
        c.connect(sock_path)
        payload = bytes(range(256)) * 4
        for part in (payload[:100], payload[100:513], payload[513:]):
            c.sendall(part)
            assert recv_n(c, len(part)) == part
        c.close()
    finally:
        stop(p)

    # ---- normal mode: TCP app + AF_UNIX stub ----
    port = free_port()
    sock_path = os.path.join(tmp, "normal.sock")
    p = subprocess.Popen([RELAY, "--port", str(port), "--socket", sock_path, "--log", log])
    try:
        time.sleep(0.25)
        # no app yet: unix listener must not exist, stub connect must fail
        assert not os.path.exists(sock_path), "unix socket should wait for app"
        s0 = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        try:
            s0.connect(sock_path)
            raise AssertionError("unix connect unexpectedly succeeded before app")
        except OSError:
            pass
        finally:
            s0.close()

        app = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        app.settimeout(2)
        app.connect(("127.0.0.1", port))
        wait_path(sock_path)
        stub = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        stub.settimeout(2)
        stub.connect(sock_path)

        m1 = b"from-stub-123"
        stub.sendall(m1)
        assert recv_n(app, len(m1)) == m1
        m2 = b"from-app-456"
        app.sendall(m2)
        assert recv_n(stub, len(m2)) == m2

        app.close()
        stub.settimeout(2)
        assert stub.recv(16) == b""
        stub.close()
        for _ in range(100):
            if not os.path.exists(sock_path):
                break
            time.sleep(0.02)
        assert not os.path.exists(sock_path), "unix socket should be removed after session"
    finally:
        stop(p)
finally:
    shutil.rmtree(tmp, ignore_errors=True)

print("RELAY HOST TEST PASS")
