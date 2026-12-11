"""Parse PaletteColorTable.smali into per-key recipe JSON, simulating <clinit> order."""
import json, re, struct

SMALI = r"G:\tmp\x9u_ipsdk_smali\com\oplus\ocs\camera\ipusdk\processunit\filter\palette\PaletteColorTable.smali"
src = open(SMALI, encoding="utf-8").read()

array_data = {}
for m in re.finditer(r":array_([0-9a-f_]+)\s*\n\s*\.array-data\s+(\S+)\s*\n(.*?)\.end array-data", src, re.S):
    label, width, body = m.group(1), m.group(2), m.group(3)
    vals = [int(x.strip().split("#")[0].strip(), 16) for x in body.split("\n") if x.strip().startswith("0x")]
    array_data[f"array_{label}"] = (width, vals)

methods = {}
for mm in re.finditer(r"\.method ([^\n]+)\n(.*?)\n\.end method", src, re.S):
    sig, body = mm.group(1), mm.group(2)
    name = sig.split("(")[0].split()[-1]
    methods[name] = [l.strip() for l in body.split("\n") if l.strip() and not l.strip().startswith(".line")]

def to_signed(v, bits=32):
    if v >= 1 << (bits-1): return v - (1 << bits)
    return v

def fmt_color(c):
    c = c & 0xFFFFFFFF
    return f"#{(c>>16)&0xFF:02X}{(c>>8)&0xFF:02X}{c&0xFF:02X}"

def fmt_float(raw):
    return round(struct.unpack(">f", struct.pack(">I", raw & 0xFFFFFFFF))[0], 3)

def make_row(sig, args):
    sig_types = re.findall(r"\[I|\[F|I|F", sig)
    args = [([] if isinstance(v, int) and not isinstance(v, bool) and sig_types[i] == "[I" else [0.0]*v if isinstance(v, int) and not isinstance(v, bool) and sig_types[i] == "[F" else v) for i, v in enumerate(args)]
    row = {}
    if sig == "([I[FI[I[FI[I[FI[I[FI)V":
        sec, secp, secd, e1, e1p, e1d, e2, e2p, e2d, em, emp, emd = args
        row = {"secondary":{"colors":[fmt_color(c) for c in sec],"positions":secp,"direction":secd},
               "emphasisOne":{"colors":[fmt_color(c) for c in e1],"positions":e1p,"direction":e1d},
               "emphasisTwo":{"colors":[fmt_color(c) for c in e2],"positions":e2p,"direction":e2d},
               "emphasis":{"colors":[fmt_color(c) for c in em],"positions":emp,"direction":emd}}
    elif sig == "([I[F[I[F)V":
        sec, secp, em, emp = args
        row = {"secondary":{"colors":[fmt_color(c) for c in sec],"positions":secp},
               "emphasis":{"colors":[fmt_color(c) for c in em],"positions":emp}}
    elif sig == "([I[I)V":
        sec, em = args
        row = {"secondary":{"colors":[fmt_color(c) for c in sec]},
               "emphasis":{"colors":[fmt_color(c) for c in em]}}
    elif sig == "([I[II)V":
        sec, em, d = args
        row = {"secondary":{"colors":[fmt_color(c) for c in sec]},
               "emphasis":{"colors":[fmt_color(c) for c in em]},
               "direction":d}
    return row

placeholder = None
recipes = {}
seen_missing = set()

def resolve_val(v):
    if isinstance(v, tuple):
        if v and v[0] == "floatarray_filled": return v[1]
        if v and v[0] == "floatarray": return [0.0]*v[1]
        if v and v[0] == "pendingnew": return None
    return v

def run_method(name):
    global placeholder, recipes
    lines = methods[name]
    regs = {}
    i = 0
    while i < len(lines):
        l = lines[i]
        m = re.match(r"const(?:/4|/16)? (v\d+), (-?0x[0-9a-f]+|-?\d+)(?:\s+#.*)?$", l)
        if m:
            regs[m.group(1)] = to_signed(int(m.group(2), 0))
            i += 1; continue
        m = re.match(r"const/high16 (v\d+), (-?0x[0-9a-f]+)(?:\s+#.*)?$", l)
        if m:
            regs[m.group(1)] = to_signed(int(m.group(2), 16))
            i += 1; continue
        m = re.match(r'const-string (v\d+), "(.*)"$', l)
        if m:
            regs[m.group(1)] = m.group(2)
            i += 1; continue
        m = re.match(r"new-instance (v\d+), Lcom/oplus/ocs/camera/ipusdk/processunit/filter/palette/PaletteColorRow;", l)
        if m:
            regs[m.group(1)] = ("pendingnew", m.group(1))
            i += 1; continue
        m = re.match(r"move-object(?:/from16)? (v\d+), (v\d+)$", l)
        if m:
            regs[m.group(1)] = regs.get(m.group(2))
            i += 1; continue
        m = re.match(r"move(?:/from16)? (v\d+), (v\d+)$", l)
        if m:
            regs[m.group(1)] = regs.get(m.group(2))
            i += 1; continue
        m = re.match(r"new-array (v\d+), (v\d+), \[F$", l)
        if m:
            regs[m.group(1)] = ("floatarray", regs.get(m.group(2), 0))
            i += 1; continue
        m = re.match(r"filled-new-array \{([^}]+)\}, \[I$", l)
        if m:
            regs["_pending_intarray"] = [regs.get(v.strip()) for v in m.group(1).split(",")]
            missing = [v.strip() for v, rv in zip(m.group(1).split(","), regs["_pending_intarray"]) if rv is None]
            if missing:
                seen_missing.add((name, tuple(missing)))
            i += 1; continue
        m = re.match(r"move-result-object (v\d+)$", l)
        if m and "_pending_intarray" in regs:
            regs[m.group(1)] = regs.pop("_pending_intarray")
            i += 1; continue
        m = re.match(r"fill-array-data (v\d+), :(array_[0-9a-f_]+)", l)
        if m:
            reg = m.group(1); label = m.group(2)
            if reg in regs and isinstance(regs[reg], tuple) and regs[reg][0] == "floatarray":
                width, vals = array_data.get(label, (None, []))
                regs[reg] = ("floatarray_filled", [fmt_float(v) for v in vals])
            i += 1; continue
        m = re.match(r"sget-object (v\d+), .*PaletteColorTable;->PLACEHOLDER_RECIPE", l)
        if m:
            regs[m.group(1)] = placeholder
            i += 1; continue
        m = re.match(r"invoke-direct \{([^}]+)\}, Lcom/oplus/ocs/camera/ipusdk/processunit/filter/palette/PaletteColorRow;-><init>(\(\S+\)V)", l)
        if m:
            argregs = [a.strip() for a in m.group(1).split(",")]
            sig = m.group(2)
            target = argregs[0]
            vals = [resolve_val(regs.get(r)) for r in argregs[1:]]
            regs[target] = make_row(sig, vals)
            i += 1; continue
        m = re.match(r"invoke-direct/range \{(?:v\d+) \.\. (v\d+)\}, Lcom/oplus/ocs/camera/ipusdk/processunit/filter/palette/PaletteColorRow;-><init>(\(\S+\)V)", l)
        if m:
            sig = m.group(2)
            last = int(m.group(1)[1:])
            sig_types = re.findall(r"\[I|\[F|I|F", sig)
            n_params = len(sig_types)
            start = last - n_params
            vals = [resolve_val(regs.get(f"v{k}")) for k in range(start+1, last+1)]
            row = make_row(sig, vals)
            for r, rv in regs.items():
                if isinstance(rv, tuple) and rv and rv[0] == "pendingnew":
                    regs[r] = row
                    break
            regs[f"v{start}"] = row
            i += 1; continue
        m = re.match(r"invoke-interface \{([^}]+)\}, Ljava/util/Map;->put", l)
        if m:
            argregs = [a.strip() for a in m.group(1).split(",")]
            key = None; row = None
            for r in argregs:
                v = regs.get(r)
                if isinstance(v, str) and not v.startswith("PLACEHOLDER"): key = v
                elif isinstance(v, dict): row = v
            if key and row is not None:
                if row is placeholder:
                    recipes[key] = "PLACEHOLDER"
                else:
                    recipes[key] = row
            i += 1; continue
        m = re.match(r"sput-object (v\d+), .*PaletteColorTable;->PLACEHOLDER_RECIPE", l)
        if m:
            v = regs.get(m.group(1))
            if isinstance(v, dict): placeholder = v
            i += 1; continue
        i += 1

# execute <clinit> first (builds placeholder), then add* methods in declared order
clinit_key = next(k for k in methods if "<clinit>" in k)
run_method(clinit_key)
clinit_calls = re.findall(r"invoke-static \{v0\}, .*PaletteColorTable;->(add\w+)\(Ljava/util/Map;\)V", "\n".join(methods[clinit_key]))
for name in clinit_calls:
    run_method(name)

out = {"placeholder": placeholder, "recipes": recipes}
with open(r"G:\tmp\x9u_palette_recipes.json", "w", encoding="utf-8") as f:
    json.dump(out, f, ensure_ascii=False, indent=2)
print(f"recipes: {len(recipes)}, placeholder: {'yes' if placeholder else 'no'}")
real = [k for k, v in recipes.items() if v != "PLACEHOLDER"]
print(f"real recipes: {len(real)}")
for k in sorted(recipes):
    tag = "PLACEHOLDER" if recipes[k] == "PLACEHOLDER" else "real"
    print(f"  {k}: {tag}")
if seen_missing:
    print("missing regs:")
    for name, regs in sorted(seen_missing):
        print(f"  {name}: {regs}")
