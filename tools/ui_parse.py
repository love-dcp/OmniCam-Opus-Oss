import re
import sys

path = sys.argv[1]
wanted = sys.argv[2] if len(sys.argv) > 2 else ""
text = open(path, encoding="utf-8", errors="replace").read()
packages = set(re.findall(r'package="([^"]+)"', text))
print("packages:", packages)
for node in re.findall(r"<node[^>]*/>", text):
    package = re.search(r'package="([^"]+)"', node).group(1)
    if wanted == "@all":
        label = re.search(r' text="([^"]*)"', node).group(1)
        desc = re.search(r' content-desc="([^"]*)"', node).group(1)
        if label:
            print(re.search(r' bounds="(\[[^"]+\])"', node).group(1), package, label)
        continue
    if package != "com.coloros.gallery3d":
        continue
    txt = re.search(r' text="([^"]*)"', node).group(1)
    desc = re.search(r' content-desc="([^"]*)"', node).group(1)
    rid = re.search(r' resource-id="([^"]*)"', node).group(1)
    clickable = "clickable=\"true\"" in node
    bounds = re.search(r' bounds="(\[[^"]+\])"', node).group(1)
    label = txt or desc
    if clickable and label and wanted in label:
        print(bounds, "|", rid, "|", txt, "|", desc)
