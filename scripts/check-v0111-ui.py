#!/usr/bin/env python3
"""Compare critical UI source methods and resources against a V0.11.1 directory or ZIP."""
from pathlib import Path
import re
import sys
import zipfile

root = Path(__file__).resolve().parents[1]
relative = 'app/src/main/java/fr/local/convertisseuraudio/MainActivity.kt'
methods = [
    'showFiles',
    'trimFile',
    'improveFile',
    'processFile',
    'previewProcessed',
    'inlineNotes',
    'audioHeader',
    'card',
    'cardAdd',
    'field',
    'controlRow',
    'labeledControl',
]

def extract_method(source: str, name: str) -> str:
    start = re.search(r'^    private fun ' + name + r'\(', source, re.M)
    if start is None:
        raise ValueError(f'Missing method: {name}')
    end = re.search(r'^    (?:private |override |@Deprecated|companion )', source[start.end():], re.M)
    return source[start.start():start.end() + end.start()] if end else source[start.start():]

if len(sys.argv) < 2:
    print('Usage: check-v0111-ui.py <v0111-dir-or-zip>')
    sys.exit(2)

ref = Path(sys.argv[1])
new_src = (root / relative).read_text(encoding='utf-8')

if ref.is_dir():
    orig_src = (ref / relative).read_text(encoding='utf-8')
    orig_res = {
        p.relative_to(ref).as_posix(): p.read_bytes()
        for p in (ref / 'app/src/main/res').rglob('*') if p.is_file()
    }
else:
    with zipfile.ZipFile(ref) as base:
        orig_src = base.read(relative).decode('utf-8')
        orig_res = {
            p: base.read(p)
            for p in base.namelist() if p.startswith('app/src/main/res/') and not p.endswith('/')
        }

for name in methods:
    a = extract_method(orig_src, name)
    b = extract_method(new_src, name)
    if name == 'previewProcessed':
        a = a.replace('RecordingNames.copySuggestion(this,file.title)', 'RecordingNames.copySuggestion(this,file.title,suffix)')
    assert a == b, f'UI changed: {name}'
    print(f'{name}: OK' + (' (compact naming exception)' if name == 'previewProcessed' else ''))

actual_res = {
    p.relative_to(root).as_posix(): p.read_bytes()
    for p in (root / 'app/src/main/res').rglob('*') if p.is_file()
}
assert set(actual_res) == set(orig_res), 'Resources added or missing'
for k, v in orig_res.items():
    assert actual_res[k] == v, f'Resource changed: {k}'
print(f'{len(orig_res)} resource files byte-identical')
