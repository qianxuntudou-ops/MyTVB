#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
heap_alloc.py — 从 memprof 各轮次目录的 cp_*.txt(dumpsys meminfo 原文)提取
主进程 Native Heap 的 Pss / Heap Size / Heap Alloc / Heap Free, 以及 Ashmem /
Unknown / Other mmap 的 Pss 和 Dalvik Heap 的 Alloc, 汇总为一张 CSV 表。

用途: 判断 Native Heap 常驻是「仍在使用的分配(Alloc 同步涨)」还是
「分配器未归还的空闲页(Alloc 不涨而 Pss 涨)」。

用法:
    python heap_alloc.py <数据根目录> [--out 路径]
    默认数据根目录: 脚本所在目录的上一级(即 memprof/)
    默认输出: <数据根目录>/heap_alloc.csv

列(单位 KB, 取不到记 '-'):
    dir, seq, label, native_pss, native_heap_size, native_alloc, native_free,
    ashmem_pss, unknown_pss, other_mmap_pss, dalvik_alloc

解析逻辑借鉴同目录 summarize_meminfo.py(Android 15 列序):
    Pss Total, Private Dirty, Private Clean, Swap Dirty, Rss Total[, Heap Size, Heap Alloc, Heap Free]
主进程段 = `** MEMINFO in pid N [pkg] **` 中进程名与包名(目录名去掉 -时间戳)一致的那段。
"""
import argparse
import csv
import glob
import os
import re
import sys


def norm_row(name):
    return re.sub(r'\s+', ' ', name.strip()).lower()


def split_row(line):
    """把 '  Native Heap    24000 0 ...' 拆成 (行名, [数字...]); 无数字尾返回 (None, None)。"""
    toks = line.split()
    if len(toks) < 2:
        return None, None
    nums = []
    i = len(toks) - 1
    while i >= 0 and toks[i].isdigit():
        nums.insert(0, int(toks[i]))
        i -= 1
    if not nums:
        return None, None
    return ' '.join(toks[:i + 1]), nums


def parse_main(path, pkg):
    """解析 cp 文件, 返回主进程段(进程名==pkg)的行 dict, 找不到返回 None。

    rows: {normname: [nums...]} — 该行全部数字列, heap 行应有 8 个,
    非 heap 行 5 个。匹配不到主进程段时退回第一个段。
    """
    try:
        with open(path, encoding='utf-8', errors='replace') as fh:
            text = fh.read().replace('\r\n', '\n')
    except OSError:
        return None
    segs = []
    cur = None
    in_tab = False
    for line in text.split('\n'):
        m = re.match(r'\*\* MEMINFO in pid (\d+) \[(.+?)\] \*\*', line)
        if m:
            cur = {'proc': m.group(2), 'rows': {}}
            segs.append(cur)
            in_tab = False
            continue
        if cur is None:
            continue
        if not in_tab:
            if len(re.findall(r'------', line)) >= 5:
                in_tab = True
            continue
        nm, nums = split_row(line)
        if nm is None:
            continue
        n = norm_row(nm)
        if len(nums) >= 5:
            cur['rows'][n] = nums
        if n == 'total':
            in_tab = False
    for s in segs:
        if pkg and s['proc'] == pkg:
            return s['rows']
    return segs[0]['rows'] if segs else None


def pkg_from_dir(rundir):
    b = os.path.basename(os.path.normpath(rundir))
    m = re.match(r'^(.*)-\d{8}-\d{6}$', b)
    return m.group(1) if m else None


def list_cps(rundir):
    out = []
    for f in glob.glob(os.path.join(rundir, 'cp_*.txt')):
        m = re.match(r'cp_(\d+)_(.+)\.txt$', os.path.basename(f))
        if m:
            out.append((int(m.group(1)), m.group(2), f))
    out.sort()
    return out


# CSV 列 -> (行 norm 名, 数字列下标)
WANT = [
    ('native_pss',       'native heap', 0),
    ('native_heap_size', 'native heap', 5),
    ('native_alloc',     'native heap', 6),
    ('native_free',      'native heap', 7),
    ('ashmem_pss',       'ashmem',      0),
    ('unknown_pss',      'unknown',     0),
    ('other_mmap_pss',   'other mmap',  0),
    ('dalvik_alloc',     'dalvik heap', 6),
]


def main(argv=None):
    sys.stdout.reconfigure(encoding='utf-8', errors='replace')
    default_root = 'C:/Users/yangyi/AppData/Local/Temp/memprof'
    ap = argparse.ArgumentParser(description='提取各轮次 meminfo 的 Native Heap Alloc/Free 等列为 CSV')
    ap.add_argument('root', nargs='?', default=default_root, help='数据根目录(含 <pkg>-<时间戳> 轮次子目录)')
    ap.add_argument('--out', default=None, help='输出 csv 路径(默认 <root>/heap_alloc.csv)')
    a = ap.parse_args(argv)
    out_path = a.out or os.path.join(a.root, 'heap_alloc.csv')

    heads = ['dir', 'seq', 'label'] + [k for k, _, _ in WANT]
    rows_out = []
    for name in sorted(os.listdir(a.root)):
        rundir = os.path.join(a.root, name)
        if not (os.path.isdir(rundir) and re.match(r'^.*-\d{8}-\d{6}$', name)):
            continue
        if not glob.glob(os.path.join(rundir, 'cp_*.txt')):
            continue
        pkg = pkg_from_dir(rundir)
        for seq, label, path in list_cps(rundir):
            rows = parse_main(path, pkg)
            rec = {'dir': name, 'seq': seq, 'label': label}
            for col, key, idx in WANT:
                v = '-'
                if rows and key in rows and idx < len(rows[key]):
                    v = rows[key][idx]
                rec[col] = v
            rows_out.append(rec)

    with open(out_path, 'w', newline='', encoding='utf-8') as fh:
        w = csv.DictWriter(fh, fieldnames=heads)
        w.writeheader()
        w.writerows(rows_out)
    print(f'[written] {out_path} ({len(rows_out)} rows)')
    # stdout 同步打印表
    print('\t'.join(heads))
    for r in rows_out:
        print('\t'.join(str(r[h]) for h in heads))
    return 0


if __name__ == '__main__':
    sys.exit(main())
