#!/bin/sh
# Pack the WebStudio Android checkout without desktop settings or build products.
set -eu
src=${1:-$HOME/Projects/webstudio-android}
out=$(dirname "$0")/../studio/src/main/assets/webstudio.tgz
python3 - "$src" "$out" <<'PY'
import gzip
import io
from pathlib import Path
import re
import sys
import tarfile

src, out = map(Path, sys.argv[1:])
files = """
androidenv.py bridge.luau check_luau.py lsp/update.sh lsp.py places.py server.py
studio_mcp.py studiotheme.py vcs.py static/app.js static/index.html
static/intellisense.js static/style.css
""".split()
files += ['static/vendor/' + name for name in """
active-line.min.js closebrackets.min.js codemirror.min.css codemirror.min.js
comment.min.js dialog.min.css dialog.min.js fonts/bricolage.woff2
fonts/commitmono-400.woff2 fonts/commitmono-700.woff2 lua.min.js matchbrackets.min.js
search.min.js searchcursor.min.js show-hint.min.css show-hint.min.js
""".split()]

# Build in memory so missing files or new local paths leave the asset untouched.
buf = io.BytesIO()
with tarfile.open(fileobj=buf, mode='w', format=tarfile.USTAR_FORMAT) as archive:
    for name in files:
        path = src / name
        if not path.is_file() or path.resolve() != src.resolve() / name:
            raise SystemExit(f'Expected regular WebStudio file: {name}')
        data = path.read_bytes()
        if name == 'places.py':
            data = re.sub(rb'(?m)^SEARCH = .*$', b"SEARCH = [Path.home() / 'Documents']", data)
        if name == 'server.py':
            data = re.sub(rb'(?m)^FORGEJO_ROOT = .*$', b"FORGEJO_ROOT = os.environ.get('FORGEJO_ROOT')", data)
        if re.search(rb'/(?:home|Users|mnt/storage|run/media)/|/(?i:forgejo)(?:/|["\x27])', data):
            raise SystemExit(f'Check local paths in {name}')
        if name.endswith('.py'):
            compile(data, name, 'exec')
        entry = tarfile.TarInfo('./' + name)
        entry.size = len(data)
        entry.mode = 0o755 if path.stat().st_mode & 0o111 else 0o644
        archive.addfile(entry, io.BytesIO(data))
part = out.with_suffix('.tgz.part')
part.write_bytes(gzip.compress(buf.getvalue(), mtime=0))
part.replace(out)
PY
ls -la "$out"
