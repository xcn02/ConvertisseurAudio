#!/usr/bin/env python3
"""Compare critical UI source methods and resources against the original V0.11.1 ZIP."""
from pathlib import Path
import re, sys, zipfile
root=Path(__file__).resolve().parents[1]
relative='app/src/main/java/fr/local/convertisseuraudio/MainActivity.kt'
methods=['showFiles','trimFile','improveFile','processFile','previewProcessed','inlineNotes','audioHeader','card','cardAdd','field','controlRow','labeledControl']
def method(source,name):
    start=re.search(r'^    private fun '+name+r'\(',source,re.M)
    if start is None: raise ValueError(name)
    end=re.search(r'^    (?:private |override |@Deprecated|companion )',source[start.end():],re.M)
    return source[start.start():start.end()+end.start()] if end else source[start.start():]
with zipfile.ZipFile(sys.argv[1]) as base:
    original=base.read(relative).decode('utf-8');new=(root/relative).read_text()
    for name in methods:
        a,b=method(original,name),method(new,name)
        if name=='previewProcessed':
            a=a.replace('RecordingNames.copySuggestion(this,file.title)','RecordingNames.copySuggestion(this,file.title,suffix)')
        assert a==b, f'UI changed: {name}'
        print(name+': OK'+(' (compact naming exception)' if name=='previewProcessed' else ''))
    resources=[p for p in base.namelist() if p.startswith('app/src/main/res/') and not p.endswith('/')]
    actual={p.relative_to(root).as_posix() for p in (root/'app/src/main/res').rglob('*') if p.is_file()}
    assert actual==set(resources),'Resources added or missing'
    for p in resources: assert (root/p).read_bytes()==base.read(p),f'Resource changed: {p}'
    print(f'{len(resources)} resource files byte-identical')
