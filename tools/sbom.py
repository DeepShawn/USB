"""CycloneDX inventory of locked Android runtime coordinates and native source pins."""
import json
import re
import sys
from pathlib import Path

repo = Path(__file__).resolve().parent.parent
components = []
for line in (repo / "app/gradle.lockfile").read_text().splitlines():
    key, _, configurations = line.partition("=")
    if "debugRuntimeClasspath" not in configurations.split(","):
        continue
    group, artifact, version = key.split(":")
    components.append({
        "type": "library", "group": group, "name": artifact, "version": version,
        "purl": f"pkg:maven/{group}/{artifact}@{version}"
    })

notices = (repo / "THIRD_PARTY_NOTICES").read_text()
for owner, name in [("DeepShawn", "LiquidUI"), ("abbrev", "fatfs")]:
    version = re.search(rf"github.com/{owner}/{name}/tree/([0-9a-f]{{40}})", notices)[1]
    components.append({
        "type": "library", "name": name, "version": version,
        "purl": f"pkg:github/{owner.lower()}/{name.lower()}@{version}"
    })

json.dump({
    "bomFormat": "CycloneDX", "specVersion": "1.6", "version": 1,
    "metadata": {"component": {
        "type": "application", "name": "io.github.deepshawn.usb", "version": re.search(r'versionName = "([^"]+)"', (repo / "app/build.gradle.kts").read_text())[1],
        "licenses": [{"license": {"id": "AGPL-3.0-only"}}]
    }},
    "components": components,
}, sys.stdout, indent=2)
print()
