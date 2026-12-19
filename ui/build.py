#!/usr/bin/env python3
"""Собирает полный HTML-документ для Android (assets/index.html) из фрагмента scanner.html."""
import re, pathlib
here = pathlib.Path(__file__).parent
src = (here / "scanner.html").read_text(encoding="utf-8")
title = re.search(r"<title>(.*?)</title>", src).group(1)
body = re.sub(r"<title>.*?</title>\s*", "", src, count=1)
body = re.sub(r'<meta name="claude:[^>]*>\s*', "", body)
doc = f'''<!doctype html>
<html lang="ru">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<meta name="color-scheme" content="dark light">
<title>{title}</title>
</head>
<body>
{body}
</body>
</html>
'''
# <style> и <script> внутри body допустимы; переносим style в head для чистоты
m = re.search(r"<style>.*?</style>", doc, re.S)
style = m.group(0); doc = doc.replace(style, "", 1).replace("</head>", style + "\n</head>", 1)
out = here.parent / "app/src/main/assets/index.html"
out.parent.mkdir(parents=True, exist_ok=True)
out.write_text(doc, encoding="utf-8")
print("written", out, len(doc), "bytes")
