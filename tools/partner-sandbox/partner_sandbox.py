"""Sandbox of the demo's outside partners: FastShip (a last-mile carrier) and two tax authorities' e-invoice
services (Vietnam, Cambodia), with a service of its own for the receipts of shops in Vietnam. Nothing it issues is an
invoice. Partners give integrators a sandbox like this one; it answers with realistic codes
after 20-80 ms. Standard library only. Run: python3 partner_sandbox.py [port]

Idempotent like the real services it stands for: a booking is keyed by its waybill and an invoice by its order, so a
retry (a pod died mid-call, or the plugin timed out after the partner answered) gets the first answer back instead of
a second booking or a duplicate tax invoice. A shop's invoice is keyed by its receipt, and one that was refused may be
sent again. An Idempotency-Key header, when sent, takes precedence over the body."""
import itertools
import json
import random
import re
import sys
import threading
import time
from datetime import datetime, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

counters = {"fastship": itertools.count(1), "vn": itertools.count(1), "kh": itertools.count(1),
            "vn-retail": itertools.count(1), "vn-retail-trial": itertools.count(1)}
lock = threading.Lock()
answers = {}  # (route, idempotency key) -> first answer
BUSINESS_KEY = {"/fastship/bookings": "waybill", "/tax/vn/invoices": "order", "/tax/kh/invoices": "order",
                "/tax/vn/retail-invoices": "receipt", "/tax/vn/retail-corrections": "receipt"}
FEES = {"Same city": 16000, "Domestic": 26000, "Remote": 38000}


def next_no(key):
    with lock:
        return next(counters[key])


def fastship(body):
    zone = body.get("zone", "Domestic")
    service = body.get("service", "STD")
    hours = 2 if service == "FAST-2H" else {"Same city": 8, "Domestic": 36, "Remote": 72}.get(zone, 48)
    fee = FEES.get(zone, 26000) + int(max(0, float(body.get("weight_kg", 1)) - 1) * 4000) + (6000 if service == "FAST-2H" else 0)
    return {"tracking": "FS%s%05d" % (datetime.now().strftime("%y%m%d"), next_no("fastship")), "fee": fee,
            "service": service, "eta": (datetime.now() + timedelta(hours=hours)).strftime("%Y-%m-%dT%H:%M")}


def tax_vn(body):
    n = next_no("vn")
    return {"number": "%s-%08d" % (body.get("symbol", "1C26TAS"), n), "lookup": "VN-%06X" % random.randrange(16 ** 6),
            "status": "issued", "authority": "Tổng cục Thuế (sandbox)"}


def tax_kh(body):
    n = next_no("kh")
    return {"number": "KH-INV-%s-%06d" % (datetime.now().year, n), "lookup": "KH-%06X" % random.randrange(16 ** 6),
            "status": "issued", "authority": "General Department of Taxation (sandbox)"}


class Refused(Exception):
    """The request can be understood and will never be accepted as it is."""


def retail_vn(body):
    """Checks what a receipt says about itself, and calculates nothing for it. A trial counts in a series of its own."""
    if not all((body.get("seller") or {}).get(k) for k in ("name", "tax_code", "address")):
        raise Refused("the seller needs a name, a tax code and an address")
    buyer = body.get("buyer") or {}
    code = buyer.get("tax_code")
    if code and not re.fullmatch(r"[0-9]{10}(-?[0-9]{3})?|[0-9]{12}", code):
        raise Refused("the tax code of the buyer must have 10, 12 or 13 digits")
    if code and len(code) != 12 and not (buyer.get("name") and buyer.get("address")):
        raise Refused("a business buyer needs a name and an address")
    lines = body.get("lines") or []
    if sum(line["amount"] for line in lines) != body["total"] or sum(line["vat"] for line in lines) != body["vat"]:
        raise Refused("the lines do not add up to the total")
    if body.get("tax_method") == "direct" and any(line["vat_rate"] is not None or line["vat"] for line in lines):
        raise Refused("a receipt under the direct method has no VAT")
    trial = body.get("trial") is True
    n = next_no("vn-retail-trial" if trial else "vn-retail")
    return {"status": "issued", "series": "TRIAL" if trial else body.get("series", "1C26MAA"), "number": "%08d" % n,
            "authority_code": "SANDBOX-%011d" % n, "lookup": "R%s%010X" % ("T" if trial else "", random.randrange(16 ** 10)),
            "issued_at": datetime.now().astimezone().isoformat(timespec="seconds")}


def retail_correction_vn(body):
    if not (body.get("original") or {}).get("number"):
        raise Refused("a correction needs the invoice that it corrects")
    if body["total"] > 0:
        raise Refused("what goes back is below zero")
    return retail_vn(body)


ROUTES = {"/fastship/bookings": fastship, "/tax/vn/invoices": tax_vn, "/tax/kh/invoices": tax_kh,
          "/tax/vn/retail-invoices": retail_vn, "/tax/vn/retail-corrections": retail_correction_vn}


class Handler(BaseHTTPRequestHandler):
    # Keep-alive like a real partner API: with HTTP/1.0 every call opened a new TCP connection.
    protocol_version = "HTTP/1.1"
    disable_nagle_algorithm = True   # headers and body go out in two writes; with Nagle, delayed ACKs add ~40 ms

    def do_POST(self):
        route = ROUTES.get(self.path.split("?")[0])
        if route is None:
            return self.reply(404, {"error": "no such endpoint: " + self.path})
        try:
            body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"{}")
        except ValueError:
            return self.reply(400, {"error": "body is not JSON"})
        time.sleep(random.uniform(0.02, 0.08))
        path = self.path.split("?")[0]
        key = self.headers.get("Idempotency-Key") or body.get(BUSINESS_KEY[path])
        try:
            if not key:
                return self.reply(200, route(body))
            with lock:
                first = answers.get((path, key))
            if first is None:
                answer = route(body)
                with lock:
                    first = answers.setdefault((path, key), answer)
        except Refused as e:
            return self.reply(422, {"error": str(e)})
        except (KeyError, TypeError) as e:
            return self.reply(400, {"error": "field missing or of the wrong type: %s" % e})
        self.reply(200, first)

    def do_GET(self):
        self.reply(200, {"status": "ok"}) if self.path == "/health" else self.reply(404, {"error": "not found"})

    def reply(self, status, payload):
        data = json.dumps(payload, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, fmt, *args):
        sys.stdout.write("%s %s %s\n" % (self.headers.get("X-Astra-Plugin", "-"), self.command, self.path))
        sys.stdout.flush()


class Server(ThreadingHTTPServer):
    # The default accept backlog is 5: under 16-32 concurrent bookings new connections were dropped, the client's
    # connect timed out at the plugin's 300 ms deadline and good carrier releases were rolled back (docs/benchmark.md).
    request_queue_size = 256
    daemon_threads = True


if __name__ == "__main__":
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8090
    print("partner sandbox on :%d" % port, flush=True)
    Server(("", port), Handler).serve_forever()
