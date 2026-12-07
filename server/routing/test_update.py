import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from server.routing import update


class CatalogTest(unittest.TestCase):
    def test_refresh(self):
        source = {portal: [portal] for portal in update.PRIMARY.values()}
        source.update({f"fixture-{i}.ru": [f"fixture-{i}.ru"] for i in range(75)})
        source.update({"yandex@cdn": ["static.yandex.com:443", "yandex.com", "app.adjust.com"],
                       "new.portal": ["images.habrastorage.org", "habrastorage.org", "grs.dbankcloud.com"]})

        def refresh():
            with patch.object(update, "urlopen", return_value=io.BytesIO(json.dumps(source).encode())):
                update.update(output)

        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "catalog.json"
            refresh()
            original = output.read_bytes()
            catalog = json.loads(original)
            self.assertEqual(catalog["serviceDomains"]["YANDEX"], ["yandex.com"])
            self.assertEqual(catalog["domains"], ["habrastorage.org"])
            refresh()
            self.assertEqual(output.read_bytes(), original)
            source["new.portal"].append("habr.com")
            refresh()
            self.assertEqual(json.loads(output.read_bytes())["revision"], catalog["revision"] + 1)
            previous = output.read_bytes()
            state_path = output.with_suffix(".state.json")
            state_path.write_bytes(b"{")
            refresh()
            self.assertEqual(output.read_bytes(), previous)
            self.assertEqual(json.loads(state_path.read_bytes())["catalog"], json.loads(previous))
            output.unlink()
            refresh()
            self.assertEqual(output.read_bytes(), previous)
            output.write_bytes(b"{")
            refresh()
            self.assertEqual(output.read_bytes(), previous)
            source["new.portal"] = ["fixture.ru"] * len(source["new.portal"])
            with self.assertRaisesRegex(ValueError, "coverage shrank"):
                refresh()
            self.assertEqual(output.read_bytes(), previous)
            for portal in list(source):
                if portal.startswith("fixture-"):
                    del source[portal]
            with self.assertRaisesRegex(ValueError, "shrank"):
                refresh()
            self.assertEqual(output.read_bytes(), previous)
            del source["ozon.ru"]
            with self.assertRaises(ValueError):
                refresh()
            self.assertEqual(output.read_bytes(), previous)

    def test_reviewed_cidrs(self):
        self.assertEqual(update.reviewed_cidrs(["93.158.134.0/24", "93.158.134.0/24"]), ["93.158.134.0/24"])
        for invalid in ["0.0.0.0/0", "::/0", "10.0.0.0/8", "192.168.0.0/16",
                        "93.158.134.1/24", "224.0.0.0/16", "8.8.8.8/32", "8.8.0.0/16",
                        "77.88.8.0/24", "100.64.0.0/16", "2001:db8::/32", "fc00::/32",
                        "2606:4700:4700::/48", "64:ff9b::/96"]:
            with self.assertRaises(ValueError):
                update.reviewed_cidrs([invalid])

    def test_provider_routes(self):
        self.assertEqual(update.provider_routes({"directDomains": ["example.org", "example.org"]})["directDomains"],
                         ["example.org"])
        for bad in [{"directDomains": ["dns.google"]}, {"directDomains": ["example.org"], "proxyDomains": ["a.example.org"]},
                    {"directDomains": ["*.example.org"]}, {"blockDomains": ["https://example.org"]},
                    {"directDomains": ["example.org:443"]}, {"unknown": []}]:
            with self.assertRaises(ValueError):
                update.provider_routes(bad)

    def test_revision_floor(self):
        source = {portal: [portal] for portal in update.PRIMARY.values()}
        source.update({f"fixture-{i}.ru": [f"fixture-{i}.ru"] for i in range(75)})
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "catalog.json"
            with patch.object(update, "urlopen", return_value=io.BytesIO(json.dumps(source).encode())):
                update.update(output, revision_floor=90)
            self.assertEqual(json.loads(output.read_bytes())["revision"], 91)


if __name__ == "__main__":
    unittest.main()
