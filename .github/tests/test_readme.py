"""Check that the bridge frame table covers the wire protocol."""
import re
import unittest
from pathlib import Path


class ProtocolTableTest(unittest.TestCase):
    def test_frame_numbers(self):
        root = Path(__file__).resolve().parents[2]
        protocol = root / "app/src/main/kotlin/eu/nosini/unifiedshim/transport/protocol/Protocol.kt"
        frames = re.findall(r"const val (\w+): Byte = (0x\w+)", protocol.read_text())
        table = re.findall(r"`(\w+)` (0x\w+)", (root / "README.md").read_text())
        self.assertTrue(frames)
        self.assertCountEqual(frames, table)


if __name__ == "__main__":
    unittest.main()
