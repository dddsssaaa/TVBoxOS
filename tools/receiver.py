"""Temporary, write-only TVBox diagnostic endpoint. Run from the project root."""
import datetime, hmac, json, os, re, time
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

os.umask(0o077)
import argparse, ipaddress, secrets
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("host", type=ipaddress.IPv4Address)
parser.add_argument("tv", type=ipaddress.IPv4Address)
parser.add_argument("--port", type=int, default=8791)
args = parser.parse_args()
if not args.host.is_private or not args.tv.is_private:
    parser.error("Private network addresses only")
now = int(time.time())
config = dict(host=str(args.host), tv=str(args.tv), port=args.port,
              begin=now, end=now+3600, token=secrets.token_hex(32))
session = Path("app/src/legacyDebug/assets/haier-session.json")
log = Path("tools/events.log")

class Receiver(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass
    def reply(self, status):
        self.send_response(status)
        self.send_header('Content-Length','0')
        self.end_headers()
    def do_POST(self):
        if self.path != '/tv' or not hmac.compare_digest(self.headers.get('X-Session','').encode(), config['token'].encode()):
            return self.reply(403)
        try:
            n = int(self.headers.get('Content-Length','0'))
        except ValueError:
            return self.reply(400)
        if not 0 < n <= 4096 or 'Transfer-Encoding' in self.headers:
            return self.reply(413)
        body = self.rfile.read(n)
        if len(body) != n or not re.fullmatch(rb'[a-zA-Z0-9_. $:#=()\[\],@/-]+',body):
            return self.reply(400)
        if log.exists() and log.stat().st_size >= 2**22:
            return self.reply(507)
        origin = 'TV' if self.client_address[0] == config['tv'] else 'Mac'
        with log.open('a') as f:
            print(datetime.datetime.now().isoformat(timespec='milliseconds'),origin,body.decode('ascii'),file=f)
        self.reply(204)
class Server(HTTPServer):
    def verify_request(self, sock, address):
        sock.settimeout(2)
        return address[0] in (config['host'], config['tv'])
    def handle_error(self, *args):
        pass
with Server((config['host'],config['port']),Receiver) as server:
    session.parent.mkdir(parents=True, exist_ok=True)
    session.write_text(json.dumps(config))
    print('Listening',server.server_address,'until',datetime.datetime.fromtimestamp(config['end']),flush=True)
    server.timeout = 3
    while time.time() < config['end']:
        server.handle_request()
