#!/usr/bin/python3 -I
"""Allowlist HTTPS forward proxy for the jchaos agent containers (architecture 7.2 "Network egress").

It does one thing: tunnel `CONNECT <host>:443` for the hosts of the allowlist, and refuse everything else. It never
looks inside the tunnel (no TLS interception), so certificate verification stays end to end. It speaks no other method
(no GET, no plain HTTP), runs no authentication (the only clients are containers on the internal Podman network) and
logs one line per request with the host name and the decision only.

Configuration (command line):
  --listen ADDRESS:PORT   one IPv4 address of this container that is on the INTERNAL network, and a port. The wildcard
                          addresses (0.0.0.0, ::) are refused, so that the proxy never listens on the interface that
                          faces the outside.
  --allowed-hosts FILE    one entry per line (`#` starts a comment): an exact host name (`login.ibm.com`) or a
                          wildcard `*.example.com`, which matches any host with one or more labels in front of
                          `example.com` (and not `example.com` itself). Same syntax as `jchaos.proxy.allowed-hosts`.
  --port 443              the only port allowed (a second --port may be given)

The proxy resolves the name itself and connects only to GLOBAL addresses: a name that resolves to a private, loopback,
link-local or other special-purpose address (for example the host or the bridge gateway behind a rootless Podman
network) is refused, so that an allowed name cannot be turned into a path to the host's services.
"""

import argparse
import asyncio
import ipaddress
import re
import signal
import socket
import sys

MAX_HEADER_BYTES = 8192
HEADER_TIMEOUT = 10.0
CONNECT_TIMEOUT = 10.0
IDLE_TIMEOUT = 300.0
MAX_CONNECTIONS = 64

REQUEST_LINE = re.compile(rb"^CONNECT ([A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?):([0-9]{1,5}) HTTP/1\.[01]$")
HOST_ENTRY = re.compile(r"^(?:\*\.)?[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)+$")


def parse_allowed_hosts(text):
    """Parse the allowlist file. Raises ValueError for an entry that is not a host name or a `*.` wildcard."""
    exact = set()
    suffixes = []
    for number, raw in enumerate(text.splitlines(), start=1):
        entry = raw.split("#", 1)[0].strip().lower()
        if not entry:
            continue
        if not HOST_ENTRY.match(entry) or entry.rsplit(".", 1)[1].isdigit():
            raise ValueError("line %d: not a host name" % number)
        if entry.startswith("*."):
            if entry.count(".") < 2:
                raise ValueError("line %d: a wildcard needs at least two labels after *." % number)
            suffixes.append(entry[1:])  # ".example.com"
        else:
            exact.add(entry)
    if not exact and not suffixes:
        raise ValueError("the allowlist is empty")
    return frozenset(exact), tuple(suffixes)


def host_allowed(allowlist, host):
    exact, suffixes = allowlist
    host = host.lower()
    return host in exact or any(host.endswith(suffix) and len(host) > len(suffix) for suffix in suffixes)


def global_addresses(infos):
    """The addresses of getaddrinfo results that are globally routable, IPv4 first."""
    found = []
    for family, _type, _proto, _canon, sockaddr in infos:
        address = ipaddress.ip_address(sockaddr[0].split("%", 1)[0])
        if address.is_global and not address.is_multicast:
            found.append((family, sockaddr))
    found.sort(key=lambda item: item[0] != socket.AF_INET)
    return found


async def resolve_global(host, port):
    loop = asyncio.get_running_loop()
    infos = await loop.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    return global_addresses(infos)


def log(decision, host=None, reason=None):
    parts = [decision]
    if host:
        parts.append(host)
    if reason:
        parts.append(reason)
    print(" ".join(parts), flush=True)


class Proxy:
    def __init__(self, allowlist, ports, resolver=resolve_global):
        self.allowlist = allowlist
        self.ports = frozenset(ports)
        self.resolver = resolver
        self.slots = asyncio.Semaphore(MAX_CONNECTIONS)

    async def handle(self, reader, writer):
        try:
            if self.slots.locked():
                await self.refuse(writer, 503, "Service Unavailable", "busy")
                return
            async with self.slots:
                await self.serve(reader, writer)
        except (ConnectionError, OSError, asyncio.TimeoutError):
            pass
        finally:
            writer.close()

    async def serve(self, reader, writer):
        try:
            head = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), HEADER_TIMEOUT)
        except (asyncio.IncompleteReadError, asyncio.LimitOverrunError, asyncio.TimeoutError):
            await self.refuse(writer, 400, "Bad Request", "malformed")
            return
        request_line = head.split(b"\r\n", 1)[0]
        if not request_line.startswith(b"CONNECT "):
            await self.refuse(writer, 405, "Method Not Allowed", "method")
            return
        match = REQUEST_LINE.match(request_line)
        if not match:
            await self.refuse(writer, 400, "Bad Request", "malformed")
            return
        host = match.group(1).decode("ascii").lower()
        port = int(match.group(2))
        if port not in self.ports:
            await self.refuse(writer, 403, "Forbidden", "port", host)
            return
        if not host_allowed(self.allowlist, host):
            await self.refuse(writer, 403, "Forbidden", "host", host)
            return
        try:
            addresses = await asyncio.wait_for(self.resolver(host, port), CONNECT_TIMEOUT)
        except (OSError, asyncio.TimeoutError):
            await self.refuse(writer, 502, "Bad Gateway", "resolve", host)
            return
        if not addresses:
            await self.refuse(writer, 403, "Forbidden", "not-global-address", host)
            return
        upstream = await self.connect(addresses)
        if upstream is None:
            await self.refuse(writer, 502, "Bad Gateway", "connect", host)
            return
        up_reader, up_writer = upstream
        log("ALLOW", host)
        writer.write(b"HTTP/1.1 200 Connection established\r\n\r\n")
        await writer.drain()
        try:
            await asyncio.gather(self.pipe(reader, up_writer), self.pipe(up_reader, writer))
        finally:
            up_writer.close()

    async def connect(self, addresses):
        for _family, sockaddr in addresses:
            try:
                return await asyncio.wait_for(asyncio.open_connection(sockaddr[0], sockaddr[1]), CONNECT_TIMEOUT)
            except (OSError, asyncio.TimeoutError):
                continue
        return None

    async def pipe(self, source, sink):
        try:
            while True:
                data = await asyncio.wait_for(source.read(65536), IDLE_TIMEOUT)
                if not data:
                    break
                sink.write(data)
                await sink.drain()
        except (ConnectionError, OSError, asyncio.TimeoutError):
            pass
        finally:
            # Half-close towards the peer so that the other direction can finish; the caller closes both ends.
            try:
                if sink.can_write_eof():
                    sink.write_eof()
            except (OSError, RuntimeError):
                pass

    async def refuse(self, writer, status, reason, why, host=None):
        log("DENY", host, why)
        try:
            writer.write(("HTTP/1.1 %d %s\r\nContent-Length: 0\r\nConnection: close\r\n\r\n" % (status, reason)).encode())
            await writer.drain()
        except (ConnectionError, OSError):
            pass


def parse_listen(value):
    host, _, port = value.rpartition(":")
    try:
        address = ipaddress.IPv4Address(host)
        number = int(port)
    except ValueError:
        raise ValueError("--listen must be <IPv4 address>:<port>")
    if address.is_unspecified or address.is_multicast or not 1 <= number <= 65535:
        raise ValueError("--listen must be a specific address of the internal network, not a wildcard address")
    return str(address), number


async def serve_forever(proxy, host, port):
    loop = asyncio.get_running_loop()
    stop = asyncio.Event()
    for signum in (signal.SIGTERM, signal.SIGINT):
        loop.add_signal_handler(signum, stop.set)  # PID 1 of a container ignores SIGTERM unless it handles it
    server = await asyncio.start_server(proxy.handle, host, port, limit=MAX_HEADER_BYTES)
    log("LISTEN", "%s:%d" % (host, port))
    async with server:
        await stop.wait()
    log("STOP")


def main(argv):
    parser = argparse.ArgumentParser(description="jchaos allowlist HTTPS (CONNECT) proxy")
    parser.add_argument("--listen", required=True)
    parser.add_argument("--allowed-hosts", required=True, metavar="FILE")
    parser.add_argument("--port", type=int, action="append", default=None)
    args = parser.parse_args(argv)
    try:
        host, port = parse_listen(args.listen)
        with open(args.allowed_hosts, encoding="ascii") as handle:
            allowlist = parse_allowed_hosts(handle.read())
    except (ValueError, OSError) as error:
        print("jchaos_proxy: %s" % error, file=sys.stderr)
        return 2
    proxy_ports = args.port or [443]
    asyncio.run(serve_forever(Proxy(allowlist, proxy_ports), host, port))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
