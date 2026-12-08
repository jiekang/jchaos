"""Tests of jchaos_proxy.py. Run: python3 -m unittest -v   (in jchaos/proxy; no network, no Podman, only loopback)."""

import asyncio
import socket
import unittest

import jchaos_proxy as proxy

ALLOWED = proxy.parse_allowed_hosts("""
# comment
*.us-east.bob.ibm.com
api.us-east.bob.ibm.com   # trailing comment
login.ibm.com
""")


def addr_info(*addresses):
    return [
        (socket.AF_INET6 if ":" in a else socket.AF_INET, socket.SOCK_STREAM, 6, "", (a, 443)) for a in addresses
    ]


class AllowlistTest(unittest.TestCase):
    def test_exact_and_wildcard(self):
        self.assertTrue(proxy.host_allowed(ALLOWED, "login.ibm.com"))
        self.assertTrue(proxy.host_allowed(ALLOWED, "LOGIN.IBM.COM"))
        self.assertTrue(proxy.host_allowed(ALLOWED, "x.us-east.bob.ibm.com"))
        self.assertTrue(proxy.host_allowed(ALLOWED, "a.b.us-east.bob.ibm.com"))
        self.assertTrue(proxy.host_allowed(ALLOWED, "api.us-east.bob.ibm.com"))

    def test_refused(self):
        for host in ("example.org", "ibm.com", "myibm.ibm.com", "us-east.bob.ibm.com", "evilus-east.bob.ibm.com",
                     "login.ibm.com.example.org", "xlogin.ibm.com", "login.ibm.com.", "127.0.0.1"):
            self.assertFalse(proxy.host_allowed(ALLOWED, host), host)

    def test_bad_entries(self):
        for text in ("*", "*.com", "*.*.example.com", "example", "a_b.example.com", "http://example.com", "-a.example.com",
                     "10.0.0.1", "*.10.0", "example.com:443", "# only a comment\n", ""):
            with self.assertRaises(ValueError, msg=text):
                proxy.parse_allowed_hosts(text)


class AddressTest(unittest.TestCase):
    def test_only_global_addresses_ipv4_first(self):
        found = proxy.global_addresses(addr_info("2606:4700::6812:1832", "104.18.24.50"))
        self.assertEqual([a[1][0] for a in found], ["104.18.24.50", "2606:4700::6812:1832"])

    def test_special_purpose_addresses_are_refused(self):
        for address in ("127.0.0.1", "10.89.2.1", "172.16.0.1", "192.168.1.1", "169.254.169.254", "100.64.0.1",
                        "0.0.0.0", "224.0.0.1", "::1", "fe80::1", "fc00::1", "::ffff:10.0.0.1"):
            self.assertEqual(proxy.global_addresses(addr_info(address)), [], address)

    def test_listen_must_be_a_specific_ipv4_address(self):
        self.assertEqual(proxy.parse_listen("10.89.77.2:3128"), ("10.89.77.2", 3128))
        for value in ("0.0.0.0:3128", "3128", "::1:3128", "[::]:3128", "10.89.77.2:0", "10.89.77.2:x", "224.0.0.1:3128",
                      "example.org:3128"):
            with self.assertRaises(ValueError, msg=value):
                proxy.parse_listen(value)


class ProxyTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        # An echo server stands in for the allowed host: the resolver maps every name to it.
        self.echo = await asyncio.start_server(self._echo, "127.0.0.1", 0)
        self.echo_port = self.echo.sockets[0].getsockname()[1]
        self.resolved = []

        async def resolver(host, port):
            self.resolved.append((host, port))
            return [(socket.AF_INET, ("127.0.0.1", self.echo_port))]

        self.proxy = proxy.Proxy(ALLOWED, [443], resolver)
        self.server = await asyncio.start_server(self.proxy.handle, "127.0.0.1", 0, limit=proxy.MAX_HEADER_BYTES)
        self.port = self.server.sockets[0].getsockname()[1]

    async def asyncTearDown(self):
        self.server.close()
        self.echo.close()
        await self.server.wait_closed()
        await self.echo.wait_closed()

    @staticmethod
    async def _echo(reader, writer):
        data = await reader.read(100)
        writer.write(b"echo:" + data)
        await writer.drain()
        writer.close()

    async def request(self, payload):
        reader, writer = await asyncio.open_connection("127.0.0.1", self.port)
        writer.write(payload)
        await writer.drain()
        status = await asyncio.wait_for(reader.readline(), 5)
        return status, reader, writer

    async def test_allowed_connect_tunnels_bytes(self):
        status, reader, writer = await self.request(b"CONNECT login.ibm.com:443 HTTP/1.1\r\nHost: login.ibm.com:443\r\n\r\n")
        self.assertEqual(status, b"HTTP/1.1 200 Connection established\r\n")
        self.assertEqual(await reader.readline(), b"\r\n")
        writer.write(b"hello")
        await writer.drain()
        self.assertEqual(await asyncio.wait_for(reader.read(100), 5), b"echo:hello")
        writer.close()
        self.assertEqual(self.resolved, [("login.ibm.com", 443)])

    async def test_wildcard_host_is_tunnelled(self):
        status, _reader, writer = await self.request(b"CONNECT a.us-east.bob.ibm.com:443 HTTP/1.1\r\n\r\n")
        self.assertTrue(status.startswith(b"HTTP/1.1 200"))
        writer.close()

    async def assertRefused(self, payload, code):
        status, _reader, writer = await self.request(payload)
        self.assertTrue(status.startswith(b"HTTP/1.1 %d " % code), (payload, status))
        writer.close()
        self.assertEqual(self.resolved, [], "a refused request must not resolve or connect")

    async def test_host_not_on_the_list(self):
        await self.assertRefused(b"CONNECT example.org:443 HTTP/1.1\r\n\r\n", 403)

    async def test_port_other_than_443(self):
        await self.assertRefused(b"CONNECT login.ibm.com:22 HTTP/1.1\r\n\r\n", 403)
        await self.assertRefused(b"CONNECT login.ibm.com:8443 HTTP/1.1\r\n\r\n", 403)

    async def test_other_methods(self):
        await self.assertRefused(b"GET http://login.ibm.com/ HTTP/1.1\r\nHost: login.ibm.com\r\n\r\n", 405)
        await self.assertRefused(b"POST http://login.ibm.com/ HTTP/1.1\r\n\r\n", 405)

    async def test_malformed_requests(self):
        for payload in (b"CONNECT login.ibm.com HTTP/1.1\r\n\r\n",
                        b"CONNECT login.ibm.com:443\r\n\r\n",
                        b"CONNECT login.ibm.com:443 HTTP/2\r\n\r\n",
                        b"CONNECT login.ibm.com:443 HTTP/1.1 x\r\n\r\n",
                        b"CONNECT http://login.ibm.com:443 HTTP/1.1\r\n\r\n",
                        b"CONNECT login.ibm.com:443@example.org:443 HTTP/1.1\r\n\r\n",
                        b"CONNECT [::1]:443 HTTP/1.1\r\n\r\n",
                        b"CONNECT login.ibm.com:443 HTTP/1.1\r\n" + b"X: " + b"a" * 9000 + b"\r\n\r\n"):
            status, _reader, writer = await self.request(payload)
            self.assertTrue(status.startswith(b"HTTP/1.1 400 "), (payload[:60], status))
            writer.close()
        self.assertEqual(self.resolved, [])

    async def test_name_that_resolves_to_no_global_address(self):
        async def private_only(_host, _port):
            return []

        self.proxy.resolver = private_only
        status, _reader, writer = await self.request(b"CONNECT login.ibm.com:443 HTTP/1.1\r\n\r\n")
        self.assertTrue(status.startswith(b"HTTP/1.1 403 "), status)
        writer.close()

    async def test_unreachable_upstream(self):
        async def closed_port(_host, _port):
            probe = socket.socket()
            probe.bind(("127.0.0.1", 0))
            port = probe.getsockname()[1]
            probe.close()
            return [(socket.AF_INET, ("127.0.0.1", port))]

        self.proxy.resolver = closed_port
        status, _reader, writer = await self.request(b"CONNECT login.ibm.com:443 HTTP/1.1\r\n\r\n")
        self.assertTrue(status.startswith(b"HTTP/1.1 502 "), status)
        writer.close()


if __name__ == "__main__":
    unittest.main()
