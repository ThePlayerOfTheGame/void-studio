"""Exercise the model builder with a tiny fixture, without distributing Studio assets."""
import hashlib
import importlib.util
from pathlib import Path
import struct
import tempfile
import unittest
from unittest import mock

SCRIPTS = Path(__file__).resolve().parents[1] / 'studio/src/main/assets/scripts'
SPEC = importlib.util.spec_from_file_location('explorer_model', SCRIPTS / 'explorer_model.py')
builder = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(builder)


def chunk(name, data):
    return builder.HEADER.pack(name, 0, len(data), 0) + data


class ExplorerModelTests(unittest.TestCase):
    def setUp(self):
        self.prefix = b'<roblox!\x89\xff\r\n\x1a\n'.ljust(32, b'\0') + chunk(b'PROP', b'unrelated')
        self.suffix = chunk(b'END\0', b'</roblox>')
        entry = b'example scripts'
        self.stock = self.prefix + chunk(b'PROP', entry) + self.suffix
        match = mock.patch.object(builder, 'ENTRY_CHUNKS', {hashlib.sha256(entry).hexdigest()})
        match.start()
        self.addCleanup(match.stop)

    def test_only_known_scripts_are_replaced(self):
        result = builder.model(self.stock, b'new ui')
        self.assertTrue(result.startswith(self.prefix))
        self.assertTrue(result.endswith(self.suffix))
        data = result[len(self.prefix):-len(self.suffix)]
        self.assertEqual(builder.HEADER.unpack_from(data), (b'PROP', 0, len(data) - 16, 0))
        self.assertEqual(data[16:31], struct.pack('<II6sB', 4, 6, b'Source', 1))
        self.assertEqual(data[31:], struct.pack('<I', len(builder.GUEST)) + builder.GUEST + b'\x06\0\0\0new ui')

    def test_unknown_and_truncated_scripts_stay_stock(self):
        self.assertIsNone(builder.model(self.stock.replace(b'example', b'changed'), b'ui'))
        self.assertIsNone(builder.model(self.stock[:len(self.prefix)+17], b'ui'))

    def test_new_version_keeps_its_own_modules(self):
        with tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / 'Void'
            for name in ('first', 'second'):
                version = Path(tmp) / 'Versions' / name
                slot = version / 'BuiltInStandalonePlugins/Optimized_Embedded_Signature/ExplorerPlugin.rbxm'
                slot.parent.mkdir(parents=True)
                stock = self.stock.replace(b'unrelated', name.encode().ljust(9))
                slot.write_bytes(stock)
                builder.prepare(version)
                self.assertIn(name.encode().ljust(9), (dest / 'ExplorerPlugin.rbxm').read_bytes())
                self.assertEqual((dest / 'ExplorerPlugin.stock.rbxm').read_bytes(), stock)

    def test_repeat_launch_and_custom_models(self):
        with tempfile.TemporaryDirectory() as tmp:
            version = Path(tmp) / 'Versions/current'
            slot = version / 'BuiltInStandalonePlugins/Optimized_Embedded_Signature/ExplorerPlugin.rbxm'
            slot.parent.mkdir(parents=True)
            slot.write_bytes(self.stock)
            builder.prepare(version)
            source = Path(tmp) / 'Void/ExplorerPlugin.rbxm'
            self.assertIn(b'VoidMultiSelectButton', source.read_bytes())
            self.assertEqual(slot.read_bytes(), self.stock)
            self.assertEqual(source.with_suffix('.stock.rbxm').read_bytes(), self.stock)
            with mock.patch.object(builder, 'write') as write:
                builder.prepare(version)
                write.assert_not_called()
            source.write_bytes(b'user model')
            builder.prepare(version)
            self.assertEqual(source.read_bytes(), b'user model')
