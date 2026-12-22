"""docker-compose.yml lists variables one by one, so a new setting is easy to forget."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[2]
NOT_PASSED = {
    "MCP_SERVER_VERSION",  # belongs to the image
    "SERVER_PORT",  # changes the published port; the container keeps listening on 8080
    "MCP_BIND_HOST",  # the host side of the published port
    "MCP_APPROVAL_LINK_ON_STDERR",  # the loopback approval page is unreachable from outside the container
}


class ComposeEnvironmentTests(unittest.TestCase):
    def test_every_configuration_variable_reaches_both_services(self):
        config = (ROOT / "src/main/resources/application.yml").read_text(encoding="utf-8")
        known = set(re.findall(r"\$\{([A-Z][A-Z0-9_]+)", config)) - NOT_PASSED
        compose = (ROOT / "docker-compose.yml").read_text(encoding="utf-8")
        services = dict(re.findall(r"^  (telegram-mcp[\w-]*):\n(.*?)(?=^  \S|^\S|\Z)", compose, re.M | re.S))
        self.assertGreaterEqual(len(services), 2)
        for name, body in services.items():
            passed = set(re.findall(r"^      (?:- )?([A-Z][A-Z0-9_]+)\s*(?:[:=]|$)", body, re.M))
            self.assertEqual(set(), known - passed, name)


if __name__ == "__main__":
    unittest.main()
