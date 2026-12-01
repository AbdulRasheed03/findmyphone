"""Builds demo-artifact.html: the dashboard with sample data, everything inlined."""
from pathlib import Path
root = Path(__file__).parent
static = root / "backend" / "static"
html = (static / "index.html").read_text()
css = (static / "style.css").read_text()
js = (static / "app.js").read_text()
html = html.replace('<html lang="en">', '<html lang="en" data-demo="true">')
html = html.replace('<link rel="stylesheet" href="https://unpkg.com/leaflet@1.9.4/dist/leaflet.css">\n', "")
html = html.replace('<link rel="stylesheet" href="/static/style.css">', f"<style>\n{css}</style>")
html = html.replace('<script src="https://unpkg.com/leaflet@1.9.4/dist/leaflet.js"></script>\n', "")
html = html.replace('<script src="/static/app.js"></script>', f"<script>\n{js}</script>")
(root / "demo-artifact.html").write_text(html)
print("built demo-artifact.html")
