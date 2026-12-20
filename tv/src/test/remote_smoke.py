#!/usr/bin/env python3
"""Smoke test for the phone-remote protocol (RemoteServer.kt). XpertBro must be open on the TV.

    python3 tv/src/test/remote_smoke.py <tv-address> [token]

Without a token it pairs (type the code the TV shows) and prints the token for next time.
Then it draws a square with the cursor and presses RIGHT, so a broken handshake or a dead command
channel fails here.
"""
import socket, sys, time

host = sys.argv[1]
token = sys.argv[2] if len(sys.argv) > 2 else "-"
s = socket.create_connection((host, 37654), timeout=5)
s.settimeout(90)
f = s.makefile("rw", newline="\n")

def send(line):
    f.write(line + "\n"); f.flush()

send("hello " + token)
reply = f.readline().strip()
while reply in ("pin", "no"):
    send("pin " + input("Code on the TV%s: " % (" (wrong, again)" if reply == "no" else "")).replace(" ", ""))
    reply = f.readline().strip()
assert reply.startswith("ok"), "handshake failed: %r" % reply
if " " in reply:
    print("paired, token:", reply.split(" ")[1])

for dx, dy in ((120, 0), (0, 120), (-120, 0), (0, -120)):
    for _ in range(12):
        send("m %d %d" % (dx / 12, dy / 12)); time.sleep(0.016)
send("kd right"); send("ku right")            # the phone's D-pad: one press snaps to the next link
send("m nan 1"); send("m 1"); send("bogus"); send("kd sideways")   # junk must be ignored, not kill the connection
send("m 1 0")
s.settimeout(0.5)
try:
    assert s.recv(1) != b"", "TV closed the connection"
except socket.timeout:
    pass  # still open and silent: good
print("remote ok")
