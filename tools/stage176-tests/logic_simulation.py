#!/usr/bin/env python3
"""Simulasi LOGIKA Stage 17.6 dalam Python (BUKAN Kotlin, BUKAN kode produksi).
Dibuat karena lingkungan penulisan tidak punya kompiler Kotlin. Memetakan ulang dua algoritma baru secara apa adanya
(pembuangan baris label tombol di parser; asosiasi opsi->kontrol) untuk memeriksa rancangan pada skenario spesifikasi.
Ini TIDAK menggantikan Tests176.kt, yang harus dijalankan dengan kotlinc."""
import re, sys

# ---------- parser: pembuangan deretan label tombol ----------
def is_run(tokens):
    f = tokens[0]
    if f == "A":   nxt = lambda s: chr(ord(s)+1) if len(s)==1 and "A" <= s <= "Y" else None
    elif f == "a": nxt = lambda s: chr(ord(s)+1) if len(s)==1 and "a" <= s <= "y" else None
    elif f == "1": nxt = lambda s: str(int(s)+1) if s.isdigit() else None
    else: return False
    return all(tokens[k] == nxt(tokens[k-1]) for k in range(1, len(tokens)))

def rail_indices(lines):
    out, run, toks = set(), [], []
    def flush():
        nonlocal run, toks
        if len(toks) >= 2 and is_run(toks): out.update(run)
        run, toks = [], []
    for i, l in enumerate(lines):
        t = l.strip()
        if not t: continue
        parts = t.split()
        if all(re.fullmatch(r"[A-Za-z]|[0-9]{1,2}", p) for p in parts): run.append(i); toks += parts
        else: flush()
    flush()
    return out

NOISE = [r"next|previous|prev|back", r"soal\s*\d+\s*(dari|of|/)\s*\d+", r"sisa\s+waktu\s*\d{1,2}:\d{2}",
         r"pilih\s+salah\s+satu\s+jawaban(\s+yang\s+benar)?", r"klik\b.*\bnext\b.*"]
def parse(raw):
    lines = [l.rstrip() for l in raw.strip().split("\n")]
    kept = [l for l in lines if not any(re.fullmatch(p, l.strip(), re.I) for p in NOISE)]
    idx = rail_indices(kept)
    removed = [kept[i].strip() for i in sorted(idx)]
    kept = [l for i, l in enumerate(kept) if i not in idx]
    text = "\n".join(kept)
    ms = [(m.start(), m.end(), m.group(1)) for m in re.finditer(r"(?m)^([A-Z])\.(?=\s)", text)]
    if len(ms) < 2: return None
    q = text[:ms[0][0]].strip()
    opts = []
    for k, (s, e, lab) in enumerate(ms):
        end = ms[k+1][0] if k+1 < len(ms) else len(text)
        opts.append((lab, " ".join(text[e:end].split())))
    return dict(q=q, opts=opts, removed=removed)

# ---------- asosiasi ----------
def norm(s): return " ".join(re.sub(r"[^0-9a-z]+", " ", s.lower()).split())
def token(t):
    t = re.sub(r"(?i)^(opsi|option|pilihan|choice|jawaban|answer)\s+", "", t.strip()).strip("()[].:- ")
    return t.upper() if re.fullmatch(r"[A-Za-z]", t) else None
def iou(a, b):
    w = min(a[2], b[2]) - max(a[0], b[0]); h = min(a[3], b[3]) - max(a[1], b[1])
    if w <= 0 or h <= 0: return 0
    i = w*h; u = (a[2]-a[0])*(a[3]-a[1]) + (b[2]-b[0])*(b[3]-b[1]) - i
    return i/u
def row_aligned(t, c):
    ov = min(t[3], c[3]) - max(t[1], c[1])
    if ov <= 0 or ov < 0.5*min(t[3]-t[1], c[3]-c[1]): return False
    w = min(t[2], c[2]) - max(t[0], c[0]); inter = w*ov if w > 0 else 0
    return inter < 0.5*min((t[2]-t[0])*(t[3]-t[1]), (c[2]-c[0])*(c[3]-c[1]))

def associate(q, screen):
    texts, tnodes, nodes = screen["texts"], screen["textNodes"], screen["nodes"]
    controls = [(token(n["text"]), n) for n in nodes if token(n["text"]) and n["text"].lower() not in ("next",)]
    key = norm(" ".join(texts)); notes = []; bind = {}; used = []
    for lab, ot in q["opts"]:
        on = norm(ot)
        tb = [n["b"] for n in tnodes if norm(n["text"]) in (on, norm(lab) + " " + on)]
        al = [(t, n) for t, n in controls if any(row_aligned(b, n["b"]) for b in tb)]
        if tb and al:
            same = [(t, n) for t, n in al if t == lab]
            if len(same) == 1: bind[lab] = ("ROW_ALIGNED", same[0][1]["text"]); used.append(same[0][1]["text"]); continue
            bind[lab] = ("AMBIGUOUS", "label_conflict" if not same else "dup"); continue
    pend = [lab for lab, _ in q["opts"] if lab not in bind]
    if pend:
        ords = [ord(t) - 64 for t, _ in controls]
        issue = None
        if len(set(ords)) != len(ords): issue = "duplicate_control_labels"
        elif sorted(ords) != list(range(1, len(ords)+1)): issue = "rail_not_consecutive"
        elif len(controls) > len(q["opts"]) + 2: issue = "rail_larger_than_options"
        else:
            rows = []
            for t, n in sorted(controls, key=lambda x: (x[1]["b"][1]+x[1]["b"][3])//2):
                cy = (n["b"][1]+n["b"][3])//2
                if rows and abs(cy - rows[-1][0]) <= (n["b"][3]-n["b"][1])//2: rows[-1][1].append((t, n))
                else: rows.append([cy, [(t, n)]])
            order = [ord(t)-64 for r in rows for t, n in sorted(r[1], key=lambda x: (x[1]["b"][0]+x[1]["b"][2])//2)]
            if order != sorted(order): issue = "rail_order_mismatch"
        for lab in pend:
            cands = [(t, n) for t, n in controls if t == lab]
            ot = dict(q["opts"])[lab]
            if not cands: continue
            if norm(ot) not in key: continue
            if issue: bind[lab] = ("AMBIGUOUS", issue); continue
            bind[lab] = ("LABEL_RAIL", cands[0][1]["text"]); used.append(cands[0][1]["text"])
    unmapped = [t for t, n in controls if n["text"] not in used]
    return bind, unmapped

def screen(opts, labels, q="Soal?", prefix=True, rowx=None):
    nodes = []
    for i, l in enumerate(labels):
        b = (60+i*190, 1500, 220+i*190, 1620) if rowx is None else (rowx, 500+i*150, rowx+120, 620+i*150)
        nodes.append(dict(text=l, b=b))
    line = lambda i: f"{chr(65+i)}. {opts[i]}" if prefix else opts[i]
    tn = [dict(text=q, b=(50, 200, 1030, 420))] + [dict(text=line(i), b=(50, 500+i*150, 850 if rowx else 1030, 620+i*150)) for i in range(len(opts))]
    texts = ["Soal 3 dari 10", q] + [line(i) for i in range(len(opts))] + labels + ["Next"]
    return dict(nodes=nodes, textNodes=tn, texts=texts), "\n".join(texts)

passed = failed = 0
def chk(name, cond):
    global passed, failed
    if cond: passed += 1
    else: failed += 1; print("GAGAL:", name)

V = ["Daerah pertahanan dan daerah belakang", "Daerah penyerangan dan daerah depan", "Daerah serang dan daerah bertahan", "Daerah smash dan daerah block", "Daerah servis dan daerah netral"]
VQ = "Permainan bola volley dimainkan ... dibagi 2 bagian yaitu ...."
# 1: 4 teks + 5 tombol
sc, ext = screen(V[:4], list("ABCDE"), VQ); q = parse(ext)
chk("4 opsi (bukan 5)", q and len(q["opts"]) == 4 and q["opts"][3][1] == V[3])
b, un = associate(q, sc)
chk("A-D -> LABEL_RAIL", all(b[l][0] == "LABEL_RAIL" and b[l][1] == l for l in "ABCD"))
chk("E tidak terpetakan", un == ["E"])
# 2: 5 + 5
sc, ext = screen(V, list("ABCDE"), VQ); q = parse(ext); b, un = associate(q, sc)
chk("5+5 semua terhubung", len(q["opts"]) == 5 and all(b[l][0] == "LABEL_RAIL" for l in "ABCDE") and un == [])
# 3 multiline + tombol
raw = "Manakah pernyataan yang benar?\nA. Matahari terbit di timur\ndan terbenam di barat\nB. Bulan lebih besar\ndari matahari\nC. Bumi datar\nD. Air mendidih pada\n100 derajat Celsius\nA\nB\nC\nD\nE"
q = parse(raw); chk("multiline + tombol", q and len(q["opts"]) == 4 and q["opts"][3][1] == "Air mendidih pada 100 derajat Celsius")
# 6/7 instruksi + navigasi
q = parse("Soal 3 dari 10\nSisa waktu 12:34\nPilih salah satu jawaban yang benar\nApa ibu kota Jepang?\nA. Osaka\nB. Kyoto\nC. Tokyo\nA\nB\nC\nD\nE\nKlik Next untuk lanjut\nPrevious\nNext")
chk("instruksi/nav/tombol dibuang", q and q["q"] == "Apa ibu kota Jepang?" and q["opts"][2][1] == "Tokyo")
# satu huruf sendirian tidak dibuang
q = parse("Vitamin larut lemak adalah vitamin\nK\nA. A dan D\nB. B dan C"); chk("huruf tunggal dipertahankan", q and "K" in q["q"])
# 5 baris sejajar
sc, ext = screen(["Osaka", "Kyoto", "Tokyo"], list("ABC"), "Apa ibu kota Jepang?", rowx=900); q = parse(ext)
b, un = associate(q, sc); chk("ROW_ALIGNED", all(b[l][0] == "ROW_ALIGNED" for l in "ABC"))
sc, _ = screen(["Osaka", "Kyoto", "Tokyo"], ["B", "A", "C"], "Apa ibu kota Jepang?", rowx=900)
b, un = associate(q, sc); chk("label bentrok -> ambigu", b["A"][0] == "AMBIGUOUS" and b["B"][0] == "AMBIGUOUS")
# 8 ambigu
base, ext = screen(V[:4], list("ABCD"), VQ); q = parse(ext)
for name, labels in (("dup", list("ABBD")), ("urutan", list("BACD")), ("terlalu besar", list("ABCDEFGH")), ("kosong", [])):
    sc, _ = screen(V[:4], labels, VQ); b, un = associate(q, sc)
    chk("tanpa klik: " + name, all(v[0] != "LABEL_RAIL" and v[0] != "ROW_ALIGNED" for v in b.values()))
# 9 soal berubah
sc2, _ = screen(["Merkurius", "Venus", "Bumi", "Mars"], list("ABCDE"), "Planet ketiga ...")
b, un = associate(q, sc2); chk("soal lama pada layar soal baru -> tidak ada hubungan", not b)
print(f"Simulasi logika Python: lulus={passed} gagal={failed}")
sys.exit(1 if failed else 0)
