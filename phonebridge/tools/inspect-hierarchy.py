"""Extract only the PhoneBridge dashboard from a USB UI Automator dump."""
from pathlib import Path
import sys
import xml.etree.ElementTree as ET

app = "dev.localworkbench.phonebridge"
raw = sys.stdin.buffer.read()
start, end = raw.find(b"<hierarchy"), raw.find(b"</hierarchy>")
if start < 0 or end < start:
    sys.exit("Android returned no UI hierarchy.")
source = ET.fromstring(raw[start:end + len(b"</hierarchy>")])
result = ET.Element("hierarchy", package=app)

def visit(parent, output):
    for node in parent:
        dest=output
        if node.get("package")==app:
            attributes=dict(node.attrib)
            if attributes.get("password")=="true":
                attributes["text"]=""
            dest=ET.SubElement(output,"node",attributes)
        visit(node,dest)

visit(source,result)
labels={n.get("text") for n in result.iter("node")}
if not {"PhoneBridge","Desktop Mode","Voicemail","Direct Wi-Fi"} <= labels:
    sys.exit("PhoneBridge dashboard is not visible.")
ET.indent(result)
ET.ElementTree(result).write(Path(sys.argv[1]),encoding="utf-8",xml_declaration=True)
