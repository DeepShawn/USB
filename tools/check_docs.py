"""Check relative links in tracked project Markdown without network access."""
import re
import subprocess
from pathlib import Path
from urllib.parse import unquote, urlsplit

errors = []
for filename in subprocess.check_output(["git", "ls-files", "-z", "*.md"]).decode().split("\0"):
    if not filename:
        continue
    source = Path(filename)
    body = source.read_text(encoding="utf-8")
    if body.count("```") % 2:
        errors.append(f"{source} has an unclosed code fence")
    for link in re.findall(r"\]\(([^ )]+)\)", body):
        parsed = urlsplit(link)
        if parsed.scheme or not parsed.path:
            continue
        if not (source.parent / unquote(parsed.path)).exists():
            errors.append(f"{source} links to missing {link}")
if errors:
    raise SystemExit("\n".join(errors))
