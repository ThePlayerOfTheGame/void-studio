"""Exercise the DLL's actual portable C parser/contact diff, without Studio/Wine."""
import ctypes as C
import math
import os
from pathlib import Path
import random
import shlex
import shutil
import struct
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'tools/studiomultitouch'
NONCE = b'0123456789abcdef' * 4
OTHER_NONCE = b'f' * 64


class Point(C.Structure):
    _fields_ = [('x', C.c_float), ('y', C.c_float)]


class Snapshot(C.Structure):
    _fields_ = [('sequence', C.c_uint32), ('epoch', C.c_uint32), ('mask', C.c_uint32),
                ('width', C.c_float), ('height', C.c_float), ('points', Point * 32)]


class Config(C.Structure):
    _fields_ = [('nonce', C.c_char * 65), ('valid', C.c_int), ('enabled', C.c_int)]


class Layout(C.Structure):
    _fields_ = [('ring', C.c_uint32), ('provider', C.c_uint32), ('weak', C.c_uint32)]


# The send routine's provider block in RobloxStudioBeta.exe version-67c8b1dedbb74fed (0x146b05cbe):
# cmp [rbx+0xb0],0 ... mov rdx,[rbx+0x1120]; test rdx,rdx ... mov eax,[rdx+8] ... mov rax,[rbx+0x1118].
SEND_67C8 = bytes.fromhex(
    '4883bbb000000000740e4883bba0000000000f85270100000f57c0f30f7f442430488b93201100004885d2742f'
    '8b420885c074288d4801f00fb14a08740685c075f2eb18488b83181100004889442430488b83201100004889442438')

# Studio 0.749.0.7491426 (version-7f4fdf0456f844a4): the send routine's prologue (xmm6-xmm9 and a stack cookie saved
# first, x kept at [rsp+38h], this in rbx, add rcx,12b0h; call) and its provider read (no ring; 0x1368/0x1370).
SEND_749_HEAD = bytes.fromhex(
    '488bc45553565741564157488d6c24984881ec680100000f2970b80f2978a8440f294098440f294888488b05c8062e064833c4'
    '48894518418bf04c63fa488bd9f30f115c2438f30f1085c0000000f30f114424404881c1b012000040887424304c897d88488d'
    '44244048894424204c8d4c24384c8d442430488d5588e8ffd7feff')
SEND_749_PROVIDER = bytes.fromhex(
    '0f57c0f30f7f442450488b93701300004885d274318b420885c0742a66908d4801f00fb14a08740685c075f2eb18488b8368'
    '1300004889442450488b83701300004889442458')
# Another object's weak reference read before it (a call's result in rax): mov rdx,[rax+8]; test rdx,rdx;
# mov eax,[rdx+8]; mov rcx,[rax+0]. Taken for the context's, it gave provider 0, weak 8.
OTHER_WEAK = bytes.fromhex('488b90080000004885d28b4208488b8800000000')


class Tracker(C.Structure):
    _fields_ = [('mask', C.c_uint32), ('sequence', C.c_uint32), ('epoch', C.c_uint32),
                ('width', C.c_float), ('height', C.c_float), ('have_frame', C.c_int),
                ('points', Point * 32)]


Emit = C.CFUNCTYPE(C.c_int, C.c_void_p, C.c_int, C.c_int, C.c_float, C.c_float)


def packet(sequence=1, epoch=1, points=None, width=640, height=480, unused=(0, 0)):
    points = points or {}
    mask = sum(1 << i for i in points)
    coordinates = [coordinate for i in range(32) for coordinate in points.get(i, unused)]
    return struct.pack('<4sIIIff64f', b'SDT1', sequence, epoch, mask,
                       width, height, *coordinates)


class NativeTouchProtocolTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        compiler = shlex.split(os.environ.get('HOST_CC', 'cc'))
        if not compiler or not shutil.which(compiler[0]):
            raise unittest.SkipTest('a host C compiler is required for native protocol tests')
        temporary = '/tmp/opencode' if Path('/tmp/opencode').is_dir() else None
        cls.work = tempfile.TemporaryDirectory(prefix='native-touch-test-', dir=temporary)
        cls.addClassCleanup(cls.work.cleanup)
        library = Path(cls.work.name) / 'protocol.so'
        subprocess.run([*compiler, '-std=c11', '-O2', '-Wall', '-Wextra', '-Werror',
                        '-fPIC', '-shared', *shlex.split(os.environ.get('HOST_CFLAGS', '')),
                        str(SOURCE / 'protocol.c'), '-o', str(library)], check=True,
                       capture_output=True, text=True)
        cls.lib = C.CDLL(str(library))
        signatures = {
            'mt_parse_config': ([C.c_char_p, C.c_size_t, C.POINTER(Config)], C.c_int),
            'mt_nonce_equal': ([C.c_char_p, C.c_char_p], C.c_int),
            'mt_check_handshake': ([C.c_char_p, C.c_size_t, C.POINTER(Config)], C.c_int),
            'mt_make_reply': ([C.POINTER(C.c_ubyte), C.c_uint32], None),
            'mt_decode_snapshot': ([C.c_char_p, C.c_size_t, C.POINTER(Snapshot)], C.c_int),
            'mt_sequence_newer': ([C.c_uint32, C.c_uint32], C.c_int),
            'mt_timed_out': ([C.c_uint64, C.c_uint64, C.c_uint32], C.c_int),
            'mt_active_count': ([C.POINTER(Tracker)], C.c_uint),
            'mt_forget': ([C.POINTER(Tracker)], None),
            'mt_release': ([C.POINTER(Tracker), Emit, C.c_void_p], C.c_int),
            'mt_apply_snapshot': ([C.POINTER(Tracker), C.POINTER(Snapshot), Emit, C.c_void_p],
                                  C.c_int),
            'mt_find_context_layout': ([C.c_char_p, C.c_size_t, C.POINTER(Layout)], C.c_int),
            'mt_find_send': ([C.c_char_p, C.c_size_t, C.c_size_t, C.POINTER(Layout)], C.c_size_t),
        }
        for name, (arguments, result) in signatures.items():
            function = getattr(cls.lib, name)
            function.argtypes, function.restype = arguments, result

    def setUp(self):
        self.tracker = Tracker()
        self.events = []

        def emit(_opaque, contact, state, x, y):
            self.events.append((contact, state, x, y))
            return 1

        self.emit = Emit(emit)

    def decode(self, data):
        frame = Snapshot()
        return self.lib.mt_decode_snapshot(data, len(data), C.byref(frame)), frame

    def apply(self, data, emitter=None):
        valid, frame = self.decode(data)
        self.assertEqual(valid, 1)
        return self.lib.mt_apply_snapshot(C.byref(self.tracker), C.byref(frame),
                                          emitter or self.emit, None)

    def release(self, emitter=None):
        return self.lib.mt_release(C.byref(self.tracker), emitter or self.emit, None)

    def config(self, enabled=True):
        config = Config()
        data = b'SDT1 ' + NONCE + (b' 1\n' if enabled else b' 0\n')
        self.assertEqual(self.lib.mt_parse_config(data, len(data), C.byref(config)), 1)
        return config

    def test_golden_wire_layout_and_little_endian(self):
        data = packet(sequence=0x12345678, epoch=0x90abcdef, points={0: (1, 2), 31: (640, 480)})
        self.assertEqual(len(data), 280)
        self.assertEqual(data[:16], b'SDT1\x78\x56\x34\x12\xef\xcd\xab\x90\x01\0\0\x80')
        valid, frame = self.decode(data)
        self.assertEqual(valid, 1)
        self.assertEqual((frame.sequence, frame.epoch, frame.mask),
                         (0x12345678, 0x90abcdef, 0x80000001))
        self.assertEqual((frame.width, frame.height), (640, 480))
        self.assertEqual((frame.points[31].x, frame.points[31].y), (640, 480))

    def test_replies_are_exactly_eight_bytes(self):
        for value in (0, 1, 2, 3, 0x12345678, 0xffffffff):
            with self.subTest(value=value):
                reply = (C.c_ubyte * 8)()
                self.lib.mt_make_reply(reply, value)
                self.assertEqual(bytes(reply), struct.pack('<4sI', b'SDT1', value))

    def test_config_is_exact_single_line_and_missing_is_disabled(self):
        config = self.config()
        self.assertEqual((config.nonce, config.valid, config.enabled), (NONCE, 1, 1))
        good = b'SDT1 ' + NONCE + b' 1\n'
        bad = (b'', good[:-1], good + b'\n', good + b'\0', good.replace(b'1\n', b'2\n'),
               good.replace(b'\n', b'\r\n'), b'SDT1 ' + b'A' * 64 + b' 1\n',
               b'SDT1 ' + b'g' * 64 + b' 1\n', b'SDT2' + good[4:])
        for data in bad:
            with self.subTest(data=data):
                self.assertEqual(self.lib.mt_parse_config(data, len(data), C.byref(config)), 0)
                self.assertEqual((config.nonce, config.valid, config.enabled), (b'', 0, 0))
        self.assertEqual(self.config(False).enabled, 0)

    def test_handshake_status_codes_and_nonce(self):
        enabled, disabled, missing = self.config(), self.config(False), Config()
        for nonce, config, status in ((NONCE, enabled, 0), (OTHER_NONCE, enabled, 1),
                                      (NONCE, disabled, 2), (OTHER_NONCE, disabled, 2),
                                      (NONCE, missing, 2)):
            data = b'SDT1' + nonce
            self.assertEqual(self.lib.mt_check_handshake(data, len(data), C.byref(config)), status)
        self.assertEqual(self.lib.mt_nonce_equal(NONCE, NONCE), 1)
        self.assertEqual(self.lib.mt_nonce_equal(NONCE, OTHER_NONCE), 0)

    def test_malformed_and_partial_handshakes_are_protocol_errors(self):
        config = self.config()
        good = b'SDT1' + NONCE
        bad = [good[:length] for length in range(68)]
        bad += [good + b'\0', b'BAD!' + NONCE, b'SDT1' + b'A' * 64, b'SDT1' + b'g' * 64]
        for data in bad:
            self.assertEqual(self.lib.mt_check_handshake(data, len(data), C.byref(config)), 3)

    def test_partial_extra_and_bad_magic_frames_rejected_without_output(self):
        data = packet()
        for length in range(280):
            self.assertEqual(self.decode(data[:length])[0], 0)
        for data in (data + b'\0', b'BAD!' + data[4:]):
            self.assertEqual(self.decode(data)[0], 0)
        self.assertEqual(self.events, [])

    def test_finite_bounded_dimensions(self):
        for value in (math.nan, math.inf, -math.inf, -1, 0, 0.99, 16385):
            for dimension in ('width', 'height'):
                with self.subTest(value=value, dimension=dimension):
                    self.assertEqual(self.decode(packet(**{dimension: value}))[0], 0)
        for width, height in ((1, 1), (16384, 16384), (640, 480)):
            self.assertEqual(self.decode(packet(width=width, height=height,
                                                points={31: (width, height)}))[0], 1)

    def test_held_coordinates_must_be_finite_in_bounds(self):
        for point in ((-1, 0), (0, -1), (641, 0), (0, 481),
                      (math.nan, 0), (0, math.nan), (math.inf, 0), (0, -math.inf)):
            for contact in (0, 17, 31):
                with self.subTest(point=point, contact=contact):
                    self.assertEqual(self.decode(packet(points={contact: point}))[0], 0)
        self.assertEqual(self.decode(packet(points={0: (0, 0), 31: (640, 480)}))[0], 1)

    def test_unheld_coordinates_never_create_or_move_touches(self):
        self.assertEqual(self.apply(packet(unused=(math.nan, math.inf))), 0)
        self.assertEqual(self.events, [])
        self.assertEqual(self.apply(packet(sequence=2, points={31: (3, 4)},
                                          unused=(-99999, math.nan))), 0)
        self.assertEqual(self.events, [(31, 0, 3, 4)])

    def test_modular_sequence_order(self):
        cases = ((1, 0, True), (0, 0xffffffff, True), (0x7fffffff, 0, True),
                 (0, 0, False), (0xffffffff, 0, False), (0x80000000, 0, False),
                 (0, 0x80000000, False), (0x7ffffffe, 0xffffffff, True))
        for next_, previous, newer in cases:
            self.assertEqual(bool(self.lib.mt_sequence_newer(next_, previous)), newer)

    def test_first_sequence_any_and_wrap_is_accepted(self):
        for sequence in (0xfffffffe, 0xffffffff, 0, 1):
            self.assertEqual(self.apply(packet(sequence=sequence, points={0: (5, 6)})), 0)
        self.assertEqual(self.events, [(0, 0, 5, 6)])
        self.assertEqual(self.apply(packet(sequence=1, points={})), 1)
        self.assertEqual(self.tracker.mask, 1)

    def test_three_contacts_move_only_changed_and_incremental_releases(self):
        self.assertEqual(self.apply(packet(points={0: (10, 20), 17: (30, 40), 31: (50, 60)})), 0)
        self.assertEqual(self.events, [(0, 0, 10, 20), (17, 0, 30, 40), (31, 0, 50, 60)])
        self.events.clear()
        self.assertEqual(self.apply(packet(sequence=2, points={0: (10, 20), 17: (35, 45), 31: (50, 60)})), 0)
        self.assertEqual(self.events, [(17, 1, 35, 45)])
        self.events.clear()
        self.assertEqual(self.apply(packet(sequence=3, points={0: (10, 20), 17: (35, 45)})), 0)
        self.assertEqual(self.events, [(31, 2, 50, 60)])
        self.assertEqual(self.lib.mt_active_count(C.byref(self.tracker)), 2)
        self.events.clear()
        self.assertEqual(self.apply(packet(sequence=4, points={0: (10, 20)})), 0)
        self.assertEqual(self.events, [(17, 2, 35, 45)])
        self.events.clear()
        self.assertEqual(self.apply(packet(sequence=5)), 0)
        self.assertEqual(self.events, [(0, 2, 10, 20)])
        self.assertEqual(self.lib.mt_active_count(C.byref(self.tracker)), 0)

    def test_full_mask_preserves_all_32_fixed_ids(self):
        points = {i: (i, i * 2) for i in range(32)}
        self.assertEqual(self.apply(packet(points=points)), 0)
        self.assertEqual(self.tracker.mask, 0xffffffff)
        self.assertEqual(self.lib.mt_active_count(C.byref(self.tracker)), 32)
        self.assertEqual([event[0] for event in self.events], list(range(32)))
        self.events.clear()
        self.assertEqual(self.release(), 1)
        self.assertEqual(self.events, [(i, 2, *points[i]) for i in range(32)])

    def test_epoch_change_ends_old_positions_before_new_downs(self):
        self.apply(packet(points={0: (10, 20), 31: (30, 40)}))
        self.events.clear()
        self.assertEqual(self.apply(packet(sequence=2, epoch=2, points={0: (50, 60), 17: (70, 80)})), 0)
        self.assertEqual(self.events, [(0, 2, 10, 20), (31, 2, 30, 40),
                                       (0, 0, 50, 60), (17, 0, 70, 80)])

    def test_width_or_height_change_restarts_contacts(self):
        for dimension, value in (('width', 800), ('height', 600)):
            self.tracker = Tracker()
            self.apply(packet(points={31: (30, 40)}))
            self.events.clear()
            self.assertEqual(self.apply(packet(sequence=2, points={31: (30, 40)},
                                              **{dimension: value})), 0)
            self.assertEqual(self.events, [(31, 2, 30, 40), (31, 0, 30, 40)])

    def test_missing_contacts_end_before_new_ids_begin(self):
        self.apply(packet(points={31: (30, 40)}))
        self.events.clear()
        self.apply(packet(sequence=2, points={0: (3, 4)}))
        self.assertEqual(self.events, [(31, 2, 30, 40), (0, 0, 3, 4)])

    def test_duplicate_stale_or_half_range_frames_cannot_mutate_contacts(self):
        self.apply(packet(sequence=100, points={0: (10, 20)}))
        self.events.clear()
        for sequence in (100, 99, 0xffffffff, (100 + 0x80000000) & 0xffffffff):
            self.assertEqual(self.apply(packet(sequence=sequence, epoch=9,
                                              points={0: (50, 60), 31: (70, 80)})), 1)
            self.assertEqual(self.events, [])
            self.assertEqual(self.tracker.mask, 1)
        self.assertEqual(self.release(), 1)  # Worker's disconnect path.
        self.assertEqual(self.events, [(0, 2, 10, 20)])

    def test_release_is_idempotent_uses_last_position_and_resets_sequence(self):
        self.apply(packet(sequence=123, points={0: (10, 20)}))
        self.apply(packet(sequence=124, points={0: (11, 22)}))
        self.events.clear()
        self.assertEqual(self.release(), 1)
        self.assertEqual(self.release(), 1)
        self.assertEqual(self.events, [(0, 2, 11, 22)])
        self.assertEqual((self.tracker.mask, self.tracker.have_frame), (0, 0))
        self.assertEqual(self.apply(packet(sequence=0, points={0: (1, 2)})), 0)

    def test_provider_failure_forgets_without_sending_into_replacement(self):
        self.apply(packet(points={0: (10, 20), 31: (30, 40)}))
        self.events.clear()
        attempts = []

        def changed(_opaque, contact, state, x, y):
            attempts.append((contact, state, x, y))
            return 0

        self.assertEqual(self.apply(packet(sequence=2, points={0: (11, 22), 31: (33, 44)}),
                                    Emit(changed)), 2)
        self.assertEqual(attempts, [(0, 1, 11, 22)])
        self.assertEqual((self.tracker.mask, self.tracker.have_frame), (0, 0))
        self.assertEqual(self.release(), 1)
        self.assertEqual(self.events, [])

    def test_provider_failure_during_reset_stops_before_any_new_down(self):
        self.apply(packet(points={0: (10, 20), 31: (30, 40)}))
        attempts = []

        def changed(_opaque, contact, state, x, y):
            attempts.append((contact, state, x, y))
            return len(attempts) < 2

        self.assertEqual(self.apply(packet(sequence=2, epoch=2, points={0: (11, 22)}),
                                    Emit(changed)), 2)
        self.assertEqual(attempts, [(0, 2, 10, 20), (31, 2, 30, 40)])
        self.assertEqual(self.tracker.mask, 0)

    def test_forget_never_emits_releases(self):
        self.apply(packet(points={0: (10, 20)}))
        self.events.clear()
        self.lib.mt_forget(C.byref(self.tracker))
        self.release()
        self.assertEqual(self.events, [])

    def test_empty_snapshots_heartbeat_without_creating_touches(self):
        for sequence in range(500):
            self.assertEqual(self.apply(packet(sequence=sequence, epoch=sequence // 100)), 0)
        self.assertEqual(self.events, [])
        self.assertEqual(self.tracker.sequence, 499)

    def test_handshake_and_full_packet_deadlines_are_500ms(self):
        for elapsed in (0, 100, 200, 499, 500, 501, 10000):
            self.assertEqual(bool(self.lib.mt_timed_out(1000 + elapsed, 1000, 500)),
                             elapsed >= 500)
        self.assertEqual(self.lib.mt_timed_out(2**40 + 500, 2**40, 500), 1)

    def test_random_snapshots_match_independent_reference_diff(self):
        random_ = random.Random(8792)
        previous = {}
        epoch, old_epoch, width, height, old_size = 1, None, 640, 480, None
        for index in range(400):
            if random_.randrange(17) == 0:
                epoch = (epoch + 1) & 0xffffffff
            if random_.randrange(23) == 0:
                width, height = random_.choice(((640, 480), (800, 600), (1, 1), (16384, 16384)))
            current = {i: (random_.randrange(width + 1), random_.randrange(height + 1))
                       for i in range(32) if random_.randrange(4) == 0}
            expected = []
            if old_epoch is not None and (epoch != old_epoch or old_size != (width, height)):
                expected += [(i, 2, *previous[i]) for i in sorted(previous)]
                previous = {}
            expected += [(i, 2, *previous[i]) for i in sorted(previous.keys() - current.keys())]
            for i, point in sorted(current.items()):
                if i not in previous:
                    expected.append((i, 0, *point))
                elif previous[i] != point:
                    expected.append((i, 1, *point))
            self.events.clear()
            self.assertEqual(self.apply(packet(sequence=(0xffffff00 + index) & 0xffffffff,
                                              epoch=epoch, width=width, height=height,
                                              points=current)), 0)
            self.assertEqual(self.events, expected)
            self.assertEqual(self.tracker.mask, sum(1 << i for i in current))
            previous, old_epoch, old_size = current, epoch, (width, height)


    def layout(self, code):
        out = Layout()
        found = self.lib.mt_find_context_layout(code, len(code), C.byref(out))
        return (out.ring, out.provider, out.weak) if found else None

    def test_context_layout_of_studio_67c8(self):
        self.assertEqual(self.layout(b'\x90' * 40 + SEND_67C8), (0xb0, 0x1118, 0x1120))

    def test_context_layout_of_the_first_validated_build(self):
        old = SEND_67C8.replace(b'\x20\x11\x00\x00', b'\x10\x11\x00\x00') \
            .replace(b'\x18\x11\x00\x00', b'\x08\x11\x00\x00')
        self.assertEqual(self.layout(old), (0xb0, 0x1108, 0x1110))

    def test_context_layout_without_a_ring(self):
        # Studio 0.748: no early cmp qword [this+ring],0; the provider is then the identity.
        self.assertEqual(self.layout(b'\x90' * 40 + SEND_67C8[25:]), (0, 0x1118, 0x1120))

    def test_context_layout_with_other_registers(self):
        # this in rdi, the weak reference in rcx: mov rcx,[rdi+w]; test rcx,rcx; mov eax,[rcx+8]; mov rax,[rdi+p]
        code = SEND_67C8.replace(b'\x48\x83\xbb', b'\x48\x83\xbf').replace(b'\x48\x8b\x93', b'\x48\x8b\x8f') \
            .replace(b'\x48\x85\xd2', b'\x48\x85\xc9').replace(b'\x8b\x42\x08', b'\x8b\x41\x08') \
            .replace(b'\x0f\xb1\x4a\x08', b'\x0f\xb1\x49\x08').replace(b'\x48\x8b\x83', b'\x48\x8b\x87')
        self.assertEqual(self.layout(code), (0xb0, 0x1118, 0x1120))

    @staticmethod
    def routine(add, body, save_rbx=False):
        # mov rax,rsp; [mov [rax+18h],rbx]; movss [rax+20h],xmm3; push rbx; sub rsp,..; mov rbx,rcx; add rcx,ADD;
        # call; then BODY, padded out to the scanned length, and int3 padding.
        head = b'\x48\x8b\xc4' + (b'\x48\x89\x58\x18' if save_rbx else b'') + b'\xf3\x0f\x11\x58\x20' \
            + b'\x53\x48\x81\xec\x10\x01\x00\x00\x48\x8b\xd9' + b'\x48\x81\xc1' + struct.pack('<I', add) \
            + b'\xe8\x00\x00\x00\x00'
        code = head + body
        return code + b'\x90' * (0x640 - len(code)) + b'\xcc' * 16

    def test_send_found_by_role_not_bytes(self):
        # Two routines of the same kind next to the getter (as in every Studio build checked): only the touch one
        # locks the provider. Its prologue may change (0.748 saved rbx first) without the search noticing.
        sibling = self.routine(0x1228, b'\x48\x83\xbb\xb0\x00\x00\x00\x00')
        touch = self.routine(0x1298, SEND_67C8, save_rbx=True)
        text = b'\xcc' * 64 + sibling + touch
        out = Layout()
        found = self.lib.mt_find_send(text, len(text), 64, C.byref(out))
        self.assertEqual(found, 64 + len(sibling))
        self.assertEqual((out.ring, out.provider, out.weak), (0xb0, 0x1118, 0x1120))

    def test_send_search_fails_closed_on_two_touch_routines(self):
        touch = self.routine(0x1298, SEND_67C8)
        text = b'\xcc' * 64 + touch + touch
        self.assertEqual(self.lib.mt_find_send(text, len(text), 64, C.byref(Layout())), 0)

    def test_send_of_studio_749(self):
        # 0.749: x stored past the old 0x30-byte window, and another object's weak reference read before the
        # context's. Found next to a sibling routine of the same kind, with the context's own fields.
        sibling = self.routine(0x1228, b'\x48\x83\xbb\xb0\x00\x00\x00\x00')
        body = SEND_749_HEAD + b'\x90' * 32 + OTHER_WEAK + b'\x90' * 16 + SEND_749_PROVIDER
        touch = body + b'\x90' * (0x640 - len(body)) + b'\xcc' * 16
        text = b'\xcc' * 64 + sibling + touch
        out = Layout()
        found = self.lib.mt_find_send(text, len(text), 64, C.byref(out))
        self.assertEqual(found, 64 + len(sibling))
        self.assertEqual((out.ring, out.provider, out.weak), (0, 0x1368, 0x1370))

    def test_send_ignores_a_provider_read_on_another_register(self):
        # The same routine reading the weak reference only from rax (not this, rbx): not the send routine.
        body = SEND_749_HEAD + b'\x90' * 32 + OTHER_WEAK
        touch = body + b'\x90' * (0x640 - len(body)) + b'\xcc' * 16
        text = b'\xcc' * 64 + touch
        self.assertEqual(self.lib.mt_find_send(text, len(text), 64, C.byref(Layout())), 0)

    def test_no_layout_without_the_provider_read(self):
        self.assertIsNone(self.layout(SEND_67C8[:60]))   # cut before mov rax,[rbx+provider]
        self.assertIsNone(self.layout(b'\x90' * 200))


if __name__ == '__main__':
    unittest.main()
