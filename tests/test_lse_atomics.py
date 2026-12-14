import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent
RUNTIME = ROOT / "studio/src/main/java/player/studiodroid/runtime/Runtime.java"


def lse_helper_source():
    text = RUNTIME.read_text(encoding="utf-8")
    start = text.index("static Boolean auxvHasLseAtomics(")
    end = text.index("/**\n     * ARMv8.1 LSE atomics")
    return "\n".join([
        "import java.nio.*;",
        "import java.nio.charset.StandardCharsets;",
        "public class LseCheck {",
        text[start:end],
        "private static byte[] auxv(long... pairs) {",
        "    ByteBuffer b = ByteBuffer.allocate(pairs.length * 8).order(ByteOrder.LITTLE_ENDIAN);",
        "    for (long v : pairs) b.putLong(v);",
        "    return b.array();",
        "}",
        "public static void main(String[] args) {",
        "    if (!Boolean.TRUE.equals(auxvHasLseAtomics(auxv(16, 1L << 8, 0, 0)))) throw new AssertionError(\"auxv true\");",
        "    if (!Boolean.FALSE.equals(auxvHasLseAtomics(auxv(16, 0xFFL, 0, 0)))) throw new AssertionError(\"auxv false\");",
        "    if (auxvHasLseAtomics(auxv(6, 4096, 0, 0)) != null) throw new AssertionError(\"auxv missing\");",
        "    if (auxvHasLseAtomics(new byte[0]) != null) throw new AssertionError(\"auxv empty\");",
        "    String pad6 = \"processor\\t: 0\\nFeatures\\t: fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics fphp asimdhp cpuid asimdrdm lrcpc dcpop asimddp\\n\";",
        "    if (!cpuinfoHasLseAtomics(pad6)) throw new AssertionError(\"pad6\");",
        "    String a20 = \"processor\\t: 0\\nFeatures\\t: fp asimd evtstrm aes pmull sha1 sha2 crc32\\n\";",
        "    if (cpuinfoHasLseAtomics(a20)) throw new AssertionError(\"a20\");",
        "    String mixed = \"Features\\t: fp atomics\\nFeatures\\t: fp asimd\\n\";",
        "    if (cpuinfoHasLseAtomics(mixed)) throw new AssertionError(\"mixed\");",
        "    String fake = \"Features\\t: fp notatomics atomics2\\n\";",
        "    if (cpuinfoHasLseAtomics(fake)) throw new AssertionError(\"fake\");",
        "    if (cpuinfoHasLseAtomics(\"\")) throw new AssertionError(\"empty\");",
        "    if (cpuinfoHasLseAtomics(\"Hardware\\t: SM8250\\n\")) throw new AssertionError(\"no features\");",
        "    System.out.println(\"OK\");",
        "}",
        "}",
    ])


class LseAtomicsTests(unittest.TestCase):
    def test_lse_atomics_falls_back_to_cpuinfo_in_release_builds(self):
        text = RUNTIME.read_text(encoding="utf-8")
        self.assertIn('readVirtualFile("/proc/self/auxv")', text)
        self.assertIn('readVirtualFile("/proc/cpuinfo")', text)
        self.assertIn("cpuinfoHasLseAtomics(", text)

    def test_auxv_and_cpuinfo_parsing(self):
        home = os.environ.get("JAVA_HOME")
        javac = str(pathlib.Path(home) / "bin/javac") if home else shutil.which("javac")
        java = str(pathlib.Path(home) / "bin/java") if home else shutil.which("java")
        if not javac or not java:
            self.skipTest("needs a JDK")
        with tempfile.TemporaryDirectory() as directory:
            source = pathlib.Path(directory) / "LseCheck.java"
            source.write_text(lse_helper_source(), encoding="utf-8")
            subprocess.run([javac, "-d", directory, str(source)], check=True, capture_output=True)
            res = subprocess.run([java, "-cp", directory, "LseCheck"], check=True, capture_output=True, text=True)
            self.assertEqual(res.stdout.strip(), "OK")


if __name__ == "__main__":
    unittest.main()
