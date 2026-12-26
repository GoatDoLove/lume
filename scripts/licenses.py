"""Junta as licenças das dependências em installer/LICENCAS.txt e falha se alguma não combinar com a GPL-3.0 do Lume.

Uso: python scripts/licenses.py
"""
import json, os, re, subprocess, sys

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
OK = {"MIT", "MIT-0", "Apache-2.0", "BSD-2-Clause", "BSD-3-Clause", "BSD-1-Clause", "ISC", "Zlib", "0BSD", "Unlicense", "CC0-1.0", "BSL-1.0",
      "Unicode-3.0", "Unicode-DFS-2016", "MPL-2.0", "GPL-3.0-only", "NCSA", "OFL-1.1", "LLVM-exception"}
meta = json.loads(subprocess.run(["cargo", "metadata", "--format-version", "1", "--filter-platform", "x86_64-pc-windows-msvc"],
                                 cwd=ROOT, capture_output=True, text=True, encoding="utf-8", check=True).stdout)
packages = {p["id"]: p for p in meta["packages"]}
nodes = {n["id"]: n for n in meta["resolve"]["nodes"]}
# Só o que vai dentro dos executáveis: ignora dependências de compilação e de teste.
seen, todo = set(), list(meta["workspace_members"])
while todo:
    i = todo.pop()
    if i in seen:
        continue
    seen.add(i)
    todo += [d["pkg"] for d in nodes[i]["deps"] if any(k["kind"] is None for k in d["dep_kinds"])]


def allowed(expr):
    """Basta uma alternativa do OR em que todos os termos do AND sejam aceitos."""
    expr = expr.replace("/", " OR ")
    s = re.sub(r"[A-Za-z0-9.\-+]+", lambda m: {"OR": " or ", "AND": " and ", "WITH": " and "}.get(m[0], str(m[0] in OK)), expr)
    return eval(s, {"__builtins__": {}})  # a expressão só contém True, False, or, and e parênteses


bad, out, texts = [], [], {}
for p in sorted((packages[i] for i in seen if i not in meta["workspace_members"]), key=lambda p: p["name"]):
    lic = p["license"] or "?"
    if lic == "?" or not allowed(lic):
        bad.append(f"{p['name']} {p['version']}: {lic}")
    out.append(f"{p['name']} {p['version']}  ({lic})  {p['repository'] or ''}")
    d = os.path.dirname(p["manifest_path"])
    for f in sorted(os.listdir(d)):
        if re.match(r"(?i)(licen[sc]e|copying|notice)", f) and os.path.isfile(os.path.join(d, f)):
            t = open(os.path.join(d, f), encoding="utf-8", errors="replace").read().strip()
            if "GNU GENERAL PUBLIC" not in t[:400]:
                texts.setdefault(t, []).append(p["name"])
font = open(os.path.join(ROOT, "crates/app/ui/fonts/OFL.txt"), encoding="utf-8").read()
with open(os.path.join(ROOT, "installer/LICENCAS.txt"), "w", encoding="utf-8-sig") as f:
    f.write("Lume: código aberto sob a GNU GPL, versão 3. Código-fonte: https://github.com/goatdolove/lume\n\n")
    f.write("Componentes usados. A interface é feita com Slint (https://slint.dev), também sob a GPL-3.0.\n\n")
    f.write("\n".join(out) + "\n\nFonte Outfit\n\n" + font)
    texts[open(os.path.join(ROOT, "LICENSE"), encoding="utf-8").read().strip()] = ["Lume", "slint"]
    for t, names in texts.items():
        f.write(f"\n\n{'=' * 78}\n{', '.join(sorted(set(names)))}\n{'=' * 78}\n{t}\n")
print(f"{len(out)} componentes, {len(texts)} textos de licença")
if bad:
    sys.exit("Licença não permitida:\n" + "\n".join(bad))
