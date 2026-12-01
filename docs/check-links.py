#!/usr/bin/env python3
"""Fail when a built page links to a file the site doesn't have.

    python3 docs/check-links.py [site-dir] [base-path]   (defaults: _site /plumeria)

Every src and href in every page, either quote style, that isn't an absolute
URL must land on a file inside the site: a link that climbs out of it (a guide
page's ../../ to a repository file) is as broken there as a missing page. Run
by .github/workflows/site.yml after the build.
"""
import glob, html, os, re, sys

site = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else "_site")
base = (sys.argv[2] if len(sys.argv) > 2 else "/plumeria").rstrip("/") + "/"
bad = set()
for page in glob.glob(os.path.join(site, "**", "*.html"), recursive=True):
    with open(page, encoding="utf-8") as f:
        text = f.read()
    for url in re.findall(r"""(?:href|src)=["']([^"']+)["']""", text):
        url = html.unescape(url).split("#")[0].split("?")[0]
        if not url or re.match(r"^[a-z]+:", url):
            continue
        if url.startswith(base):
            target = os.path.join(site, url[len(base):])
        else:
            target = os.path.abspath(os.path.join(os.path.dirname(page), url))
        if url.endswith("/") or os.path.isdir(target):
            target = os.path.join(target, "index.html")
        if not target.startswith(site + os.sep) or not os.path.exists(target):
            bad.add((os.path.relpath(page, site), url))
for page, url in sorted(bad):
    print(f"{page}: {url}")
print(f"{len(bad)} broken links" if bad else "every link lands on a file in the site")
sys.exit(1 if bad else 0)
