import io
import re
import sys

path = sys.argv[1]
out_path = sys.argv[2] if len(sys.argv) > 2 else "ui_nodes.txt"
text = open(path, encoding="utf-8", errors="replace").read()
with io.open(out_path, "w", encoding="utf-8") as out:
    for node in re.findall(r"<node[^>]*/>", text):
        t = re.search(r' text="([^"]*)"', node).group(1)
        d = re.search(r' content-desc="([^"]*)"', node).group(1)
        b = re.search(r' bounds="(\[[^"]+\])"', node).group(1)
        clickable = 'clickable="true"' in node
        rid = re.search(r' resource-id="([^"]*)"', node).group(1)
        if clickable or t or d:
            out.write(f"{b} {'C' if clickable else ' '} rid={rid} text={t!r} desc={d!r}\n")
