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
        source.update({"yandex@cdn": ["sub.example.net:443", "example.net"],
                       "new.portal": ["test.example.org", "example.org"]})

        def refresh():
            with patch.object(update, "urlopen", return_value=io.BytesIO(json.dumps(source).encode())):
                update.update(output)

        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "catalog.json"
            refresh()
            original = output.read_bytes()
            catalog = json.loads(original)
            self.assertEqual(catalog["serviceDomains"]["YANDEX"], ["example.net"])
            self.assertEqual(catalog["domains"], ["example.org"])
            refresh()
            self.assertEqual(output.read_bytes(), original)
            source["new.portal"].append("other.example.org.uk")
            refresh()
            self.assertEqual(json.loads(output.read_bytes())["revision"], catalog["revision"] + 1)
            previous = output.read_bytes()
            del source["ozon.ru"]
            with self.assertRaises(ValueError):
                refresh()
            self.assertEqual(output.read_bytes(), previous)


if __name__ == "__main__":
    unittest.main()
