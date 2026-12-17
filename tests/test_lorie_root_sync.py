"""Regression checks for the Lorie root AHardwareBuffer per-frame sync.

POCO F1 (Adreno/Turnip): a per-frame AHardwareBuffer unlock/lock of the X root cost 30-50% of a
core in the X server and lost SurfaceFlinger presents. The cache-flush path keeps the lock and
cleans only the damage rectangles with dc civac + dsb sy, falling back to the relock where that
is unsupported.
"""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
LORIE_CPP = ROOT / 'lorie/src/main/cpp/lorie'


class RootBufferCacheFlushTests(unittest.TestCase):
    def test_only_validated_device_defaults_to_cache_flush_and_falls_back_to_relock(self):
        src = (LORIE_CPP / 'InitOutput.c').read_text()
        self.assertIn('__system_property_get("ro.product.device", device)', src)
        self.assertIn('relock && *relock ? atoi(relock) : (strcmp(device, "beryllium") == 0 ? 2 : 1)', src)
        self.assertIn('RegionPtr damaged = DamageRegion(pvfb->damage);', src)
        self.assertIn('LorieBuffer_flushCpuCacheRect(priv->buffer, rects[r].x1, rects[r].y1,', src)
        # Non-AHB, unsupported CPUs, mode 1 and the relock fallback still unlock/lock; mode 0 stays off.
        self.assertIn('if (frameRelock != 0 && priv->locked && !flushed) {', src)
        self.assertIn('LorieBuffer_unlock(priv->buffer);', src)
        self.assertIn('LorieBuffer_lock(priv->buffer, &priv->locked);', src)

    def test_buffer_flush_does_cache_maintenance_and_reports_unsupported(self):
        src = (LORIE_CPP / 'buffer.c').read_text()
        self.assertIn('bool LorieBuffer_flushCpuCacheRect(', src)
        self.assertIn('dc civac', src)
        self.assertIn('dsb sy', src)
        m = re.search(r'bool LorieBuffer_flushCpuCacheRect\(.*?\n(#if !defined\(__aarch64__\).*?return false;.*?#else)', src, re.S)
        self.assertIsNotNone(m)
        self.assertIn('if (x + w > bw) w = bw - x;', src)
        self.assertIn('if (y + h > bh) h = bh - y;', src)

    def test_header_declares_bool_return_with_stdbool(self):
        src = (LORIE_CPP / 'buffer.h').read_text()
        self.assertIn('#include <stdbool.h>', src)
        self.assertIn('bool LorieBuffer_flushCpuCacheRect(', src)


if __name__ == '__main__':
    unittest.main()
