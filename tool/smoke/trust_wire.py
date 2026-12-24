"""Private loopback contract driven by TrustWireTest, not a device runner.

Each input line is the port of one connection attempt, as a restarted bridge would make it."""
import http.client
import sys

from mcp_smoke import Client
from private_pair import pair
from usb_session import ApprovalFailure


class Memory:
    ready, item = True, None

    def load(self):
        return self.item

    def save(self, *item):
        self.item = item
        return True


def main():
    memory = Memory()
    for line in sys.stdin:
        port, numbers = int(line), []
        http.client.HTTPSConnection = lambda host, _, timeout, context: http.client.HTTPConnection(
            "127.0.0.1", port, timeout=timeout)
        client = Client(443, "https://coredoit-use.example.ts.net/mcp")
        try:
            pair(client, numbers.append, memory, "Wire Mac")
            print("OK", len(numbers), client.headers["Authorization"].removeprefix("Bearer "), flush=True)
        except ApprovalFailure as failure:
            print("NO", len(numbers), str(failure).partition("]")[0].strip("["), flush=True)


if __name__ == "__main__":
    main()
