"""Sandbox of the demo's outside partners: FastShip (a last-mile carrier) and two tax authorities' e-invoice
services (Vietnam, Cambodia), and SePay eInvoice for the receipts of shops (paths under /v1, class Sepay). Nothing it
issues is an invoice. Partners give integrators a sandbox like this one; it answers with realistic codes
after 20-80 ms. Standard library only. Run: python3 partner_sandbox.py [port]

Idempotent like the real services it stands for: a booking is keyed by its waybill and an invoice by its order, so a
retry (a pod died mid-call, or the plugin timed out after the partner answered) gets the first answer back instead of
a second booking or a duplicate tax invoice. An Idempotency-Key header, when sent, takes precedence over the body."""
import base64
import itertools
import json
import os
import random
import sys
import threading
import time
import uuid
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

counters = {"fastship": itertools.count(1), "vn": itertools.count(1), "kh": itertools.count(1)}
lock = threading.Lock()
answers = {}  # (route, idempotency key) -> first answer
BUSINESS_KEY = {"/fastship/bookings": "waybill", "/tax/vn/invoices": "order", "/tax/kh/invoices": "order"}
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


class SepayError(Exception):
    def __init__(self, status, code, message):
        super().__init__(message)
        self.status, self.code = status, code


class Sepay:
    """Stands in for SePay eInvoice as its public documentation describes it (developer.sepay.vn, read in December 2026).
    It was written from those pages and never compared with the real service.

    Any client_id is a shop of its own; its client_secret is "sandbox-" followed by the ID. The tax code of the buyer, who needs a name as well, asks
    for trouble: 0000000001 the quota is used up, 0000000002 the result is not confirmed, 0000000003 the invoice fails,
    0000000004 the invoice is issued but the tax authority does not accept it, 0000000005 the answer never comes,
    0000000006 the request is taken and fails for want of quota the first time, and there is none for ten seconds."""

    TOKEN_SECONDS = int(os.environ.get("SEPAY_TOKEN_SECONDS", "86400"))
    WORK_SECONDS = float(os.environ.get("SEPAY_WORK_SECONDS", "1"))
    ACCOUNT = "0aea3134-da40-11f0-aef4-52c7e9b4f41b"
    UNCONFIRMED = "Hệ thống chưa xác nhận được kết quả phát hành với nhà cung cấp hóa đơn"

    def __init__(self):
        self.tokens = {}    # token -> (shop, valid until)
        self.requests = {}  # (shop, tracking code) -> request
        self.invoices = {}  # (shop, reference) -> invoice
        self.empty = {}     # shop -> until when it has no quota
        self.starved = set()  # (shop, reference) that has failed for want of quota
        self.numbers = itertools.count(1)

    def handle(self, method, path, headers, raw):
        """Status and body of the answer; None stands for no answer."""
        try:
            if path == "/v1/token":
                return self.token(headers.get("Authorization", ""))
            shop = self.shop(headers.get("Authorization", ""))
            with lock:
                self.work(shop)
                if method == "POST" and path in ("/v1/invoices/create", "/v1/invoices/adjust"):
                    return self.accept(shop, path.rsplit("/", 1)[1], raw)
                if method == "GET":
                    return self.read(shop, path)
            raise SepayError(405, "METHOD_NOT_ALLOWED", "Sai HTTP method")
        except SepayError as e:
            return e.status, {"success": False, "error": {"code": e.code, "message": str(e)}}

    def token(self, authorization):
        try:
            shop, secret = base64.b64decode(authorization.removeprefix("Basic "), validate=True).decode().split(":", 1)
        except ValueError:
            shop, secret = "", ""
        if not shop or secret != "sandbox-" + shop:
            raise SepayError(401, "BAD_REQUEST", "Sai client_id hoặc client_secret")
        token = uuid.uuid4().hex
        with lock:
            self.tokens[token] = (shop, time.time() + self.TOKEN_SECONDS)
        return 200, {"success": True, "data": {"access_token": token, "token_type": "Bearer", "expires_in": self.TOKEN_SECONDS}}

    def shop(self, authorization):
        shop, until = self.tokens.get(authorization.removeprefix("Bearer "), (None, 0))
        if shop is None:
            raise SepayError(401, "UNAUTHORIZED", "Thiếu hoặc sai Bearer token")
        if time.time() >= until:
            raise SepayError(401, "TOKEN_EXPIRED", "Token đã hết hạn")
        return shop

    def read(self, shop, path):
        if path == "/v1/provider-accounts":
            return 200, {"data": {"paging": {"total": 1, "has_more": False}, "items": [{"id": self.ACCOUNT, "provider": "matbao", "active": True}]}}
        if path == "/v1/provider-accounts/" + self.ACCOUNT:
            series = "C%sTSE" % vietnam_now().strftime("%y")
            return 200, {"success": True, "data": {"id": self.ACCOUNT, "provider": "matbao", "active": True, "templates": [
                {"template_code": code, "invoice_series": series} for code in ("1", "2")]}}
        if path == "/v1/business-locations":
            return 200, {"success": True, "data": []}
        if path == "/v1/usage":
            return 200, {"data": {"quota_remaining": "0" if time.time() < self.empty.get(shop, 0) else "500"}}
        if path.startswith("/v1/invoices/create/check/"):
            request = self.requests.get((shop, path.rsplit("/", 1)[1]))
            if request is None:
                raise SepayError(404, "NOT_FOUND", "Không tìm thấy yêu cầu")
            return 200, {"success": True, "data": {k: request[k] for k in ("reference_code", "status", "message")}}
        invoice = self.invoices.get((shop, path.removeprefix("/v1/invoices/")))
        if invoice is None:
            raise SepayError(404, "NOT_FOUND", "Không tìm thấy hóa đơn")
        return 200, {"success": True, "data": invoice}

    def accept(self, shop, kind, raw):
        try:
            body = json.loads(raw)
            items = [i for i in body["items"] if i["line_type"] in (1, 2, 3)]
        except (ValueError, KeyError, TypeError):
            raise SepayError(400, "VALIDATION_ERROR", "Thiếu hoặc sai định dạng trường bắt buộc") from None
        if not isinstance(body.get("is_draft"), bool):
            raise SepayError(400, "INVALID_IS_DRAFT_TYPE", "is_draft phải là boolean")
        if body.get("provider_account_id") != self.ACCOUNT:
            raise SepayError(500, "EINVOICE_ACCOUNT_NOT_FOUND", "Không tìm thấy tài khoản")
        today = vietnam_now()
        if not str(body.get("issued_date", today.strftime("%Y-%m-%d"))).startswith(today.strftime("%Y-%m-%d")):
            raise SepayError(400, "ISSUED_DATE_INVALID", "issued_date phải là ngày hiện tại")
        for number in [body.get("total_amount", 0)] + [i.get("tax_amount", 0) for i in items]:
            if not isinstance(number, int):
                raise SepayError(400, "VALIDATION_ERROR", "Số tiền phải là số nguyên")
        if any(round(i.get("quantity", 0), 2) != i.get("quantity", 0) for i in items):
            raise SepayError(400, "VALIDATION_ERROR", "quantity có tối đa 2 chữ số thập phân")
        reference = body.get("reference_code") or str(uuid.uuid4())
        if (shop, reference) in self.invoices:
            raise SepayError(409, "EINVOICE_DOCUMENT_EXISTED", "Hệ thống đã ghi nhận hoá đơn cho mã tham chiếu này.")
        if kind == "adjust":
            original = self.invoices.get((shop, body.get("original_invoice_reference_code")))
            if original is None or original["status"] != "issued" or original["provider_status"] != "4":
                raise SepayError(422, "INVALID_ORIGIN_INVOICE", "Hóa đơn gốc không hợp lệ")
        elif body.get("invoice_series") != "C%sTSE" % today.strftime("%y") or body.get("template_code") not in ("1", "2"):
            raise SepayError(400, "VALIDATION_ERROR", "invoice_series sai năm")
        wish = (body.get("buyer") or {}).get("tax_code")
        if wish == "0000000001":
            raise SepayError(500, "QUOTA_HAS_BEEN_USERD_UP", "Đã dùng hết hạn ngạch hóa đơn")
        tracking = str(uuid.uuid4())
        self.requests[(shop, tracking)] = {"reference_code": reference, "status": "Pending", "message": "Đang xử lý", "body": body, "items": items,
                                           "wish": wish, "due": time.time() + self.WORK_SECONDS}
        if wish == "0000000005":
            return None
        return (202 if kind == "adjust" else 200), {"success": True, "data": {"tracking_code": tracking, "message": "Đã tạo yêu cầu"}}

    def work(self, shop):
        """What the real service does in the background."""
        for (owner, _), request in self.requests.items():
            if owner != shop or request["status"] != "Pending" or time.time() < request["due"]:
                continue
            if request["wish"] in ("0000000002", "0000000003"):
                request.update(status="Failed", message=self.UNCONFIRMED if request["wish"] == "0000000002" else "Mã số thuế người mua không hợp lệ")
                continue
            key = (shop, request["reference_code"])
            if request["wish"] == "0000000006" and key not in self.starved:
                self.starved.add(key)
                self.empty[shop] = time.time() + 10
                request.update(status="Failed", message="Đã dùng hết hạn mức hóa đơn của gói dịch vụ")
                continue
            body, items = request["body"], request["items"]
            net = sum(round(i.get("quantity", 1) * i.get("unit_price", 0) - i.get("discount_amount", 0)) for i in items)
            original = self.invoices.get((shop, body.get("original_invoice_reference_code")))
            direct = (original or {}).get("direct", body.get("template_code") == "2")
            tax = 0 if direct else sum(i.get("tax_amount", 0) for i in items)
            number = next(self.numbers)
            accepted = request["wish"] != "0000000004"
            self.invoices[(shop, request["reference_code"])] = {
                "reference_code": request["reference_code"], "invoice_number": str(number), "invoice_series": "C%sTSE" % vietnam_now().strftime("%y"),
                "issued_date": vietnam_now().strftime("%Y-%m-%d"), "pdf_url": "https://example.com/sandbox/%d.pdf" % number, "xml_url": None, "status": "issued",
                "tax_authority_code": "SANDBOX-%011d" % number if accepted else None, "provider_status": "4" if accepted else "6",
                "document_type": 7 if original else 2, "buyer": body.get("buyer") or (original or {}).get("buyer"), "total_before_tax": net, "tax_amount": tax,
                "total_amount": body.get("total_amount", net + tax), "direct": direct}
            if original:
                original["document_type"] = 10
            request.update(status="Success", message="Xuất hóa đơn điện tử thành công")


def vietnam_now():
    return datetime.now(timezone(timedelta(hours=7)))


sepay = Sepay()

ROUTES = {"/fastship/bookings": fastship, "/tax/vn/invoices": tax_vn, "/tax/kh/invoices": tax_kh}


class Handler(BaseHTTPRequestHandler):
    # Keep-alive like a real partner API: with HTTP/1.0 every call opened a new TCP connection.
    protocol_version = "HTTP/1.1"
    disable_nagle_algorithm = True   # headers and body go out in two writes; with Nagle, delayed ACKs add ~40 ms

    def sepay(self, method):
        raw = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        time.sleep(random.uniform(0.02, 0.08))
        answer = sepay.handle(method, self.path.split("?")[0], self.headers, raw)
        if answer is None:
            self.close_connection = True   # the request was taken, and nobody hears of it
            return
        self.reply(*answer)

    def do_POST(self):
        if self.path.startswith("/v1/"):
            return self.sepay("POST")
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
        except (KeyError, TypeError) as e:
            return self.reply(400, {"error": "field missing or of the wrong type: %s" % e})
        self.reply(200, first)

    def do_GET(self):
        if self.path.startswith("/v1/"):
            return self.sepay("GET")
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
