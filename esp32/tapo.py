# Tapo P100/P105 control over the local Wi-Fi (KLAP protocol) for MicroPython.
# Each call does a fresh handshake: a little slower, but never trips over an
# expired session.

import hashlib
import json
import os
import socket
import struct
import time

try:
    import cryptolib
except ImportError:  # lets the file be tested on a PC
    cryptolib = None


class TapoError(Exception):
    pass


def _sha256(b):
    return hashlib.sha256(b).digest()


def _sha1(b):
    return hashlib.sha1(b).digest()


def _pad(b):
    n = 16 - len(b) % 16
    return b + bytes([n]) * n


def _unpad(b):
    return b[: -b[-1]]


def _i32(v):
    return struct.pack(">i", v)


def _wrap(v):
    # keep the sequence number inside a signed 32-bit int
    v &= 0xFFFFFFFF
    return v - 0x100000000 if v & 0x80000000 else v


class Tapo:
    def __init__(self, ip, email, password, port=80, timeout=4):
        self.ip = ip
        self.port = port
        self.timeout = timeout
        self.auth = _sha256(_sha1(email.encode()) + _sha1(password.encode()))

    # ---------- public ----------

    def info(self):
        return self._call("get_device_info", {})

    def set_on(self, on):
        self._call("set_device_info", {"device_on": bool(on)})

    def set_auto_off(self, enabled, minutes):
        self._call("set_auto_off_config", {"enable": bool(enabled), "delay_min": int(minutes)})

    def power(self):
        """Current power in watts, or None if the plug can't measure it (P100/P105).
        Newer P110 firmware gives the live figure in get_emeter_data; get_energy_usage's
        current_power can read 0 there, so that one is only the last resort."""
        def try_call(method):
            try:
                return self._call(method, {})
            except TapoError as e:
                if "refused" in str(e):
                    return None
                raise
        r = try_call("get_emeter_data")
        if r and "power_mw" in r:
            return r["power_mw"] / 1000
        r = try_call("get_current_power")
        if r and "current_power" in r:
            return float(r["current_power"])
        r = try_call("get_energy_usage")
        if r and "current_power" in r:
            return r["current_power"] / 1000
        return None

    def brew(self, minutes):
        """Switch on, with the plug set to cut the power itself after `minutes`."""
        self.set_auto_off(True, minutes)
        self.set_on(True)

    # ---------- protocol ----------

    def _post(self, path, body, cookie=None):
        addr = socket.getaddrinfo(self.ip, self.port)[0][-1]
        s = socket.socket()
        try:
            s.settimeout(self.timeout)
            s.connect(addr)
            head = "POST %s HTTP/1.1\r\nHost: %s\r\nContent-Type: application/octet-stream\r\n" \
                   "Content-Length: %d\r\nConnection: close\r\n" % (path, self.ip, len(body))
            if cookie:
                head += "Cookie: %s\r\n" % cookie
            s.send(head.encode() + b"\r\n" + body)
            data = b""
            while True:
                chunk = s.recv(1024)
                if not chunk:
                    break
                data += chunk
        except OSError as e:
            raise TapoError("Can't reach plug at %s (%s)" % (self.ip, e))
        finally:
            s.close()

        sep = data.find(b"\r\n\r\n")
        if sep < 0:
            raise TapoError("Bad reply from plug")
        lines = data[:sep].decode().split("\r\n")
        code = int(lines[0].split()[1])
        cookie_out = None
        for ln in lines[1:]:
            if ln.lower().startswith("set-cookie:"):
                for part in ln.split(":", 1)[1].split(";"):
                    part = part.strip()
                    if part.startswith("TP_SESSIONID="):
                        cookie_out = part
        return code, data[sep + 4:], cookie_out

    def _handshake(self):
        local = os.urandom(16)
        code, r, cookie = self._post("/app/handshake1", local)
        if code != 200 or len(r) < 48:
            raise TapoError("Plug handshake failed (%d)" % code)
        remote, server_hash = r[:16], r[16:48]
        if _sha256(local + remote + self.auth) != server_hash:
            raise TapoError("Tapo email or password wrong")
        if not cookie:
            raise TapoError("Plug sent no session cookie")
        code, _, _ = self._post("/app/handshake2", _sha256(remote + local + self.auth), cookie)
        if code != 200:
            raise TapoError("Plug rejected login (%d)" % code)
        base = local + remote + self.auth
        key = _sha256(b"lsk" + base)[:16]
        fiv = _sha256(b"iv" + base)
        seq = struct.unpack(">i", fiv[28:32])[0]
        sig = _sha256(b"ldk" + base)[:28]
        return cookie, key, fiv[:12], seq, sig

    def _call(self, method, params):
        cookie, key, iv, seq, sig = self._handshake()
        seq = _wrap(seq + 1)
        req = json.dumps({
            "method": method,
            "params": params,
            "request_time_milli": int(time.time()) * 1000,
            "terminal_uuid": "esp32-coffee-maker",
        }).encode()
        ct = cryptolib.aes(key, 2, iv + _i32(seq)).encrypt(_pad(req))
        body = _sha256(sig + _i32(seq) + ct) + ct
        code, r, _ = self._post("/app/request?seq=%d" % seq, body, cookie)
        if code != 200 or len(r) < 48:
            raise TapoError("Plug replied %d to %s" % (code, method))
        if _sha256(sig + _i32(seq) + r[32:]) != r[:32]:
            raise TapoError("Bad signature from plug")
        plain = _unpad(cryptolib.aes(key, 2, iv + _i32(seq)).decrypt(r[32:]))
        resp = json.loads(plain)
        if resp.get("error_code", 0) != 0:
            raise TapoError("Plug refused %s (error %s)" % (method, resp.get("error_code")))
        return resp.get("result", {})
