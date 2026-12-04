#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
summarize_meminfo.py — 汇总 memprof.sh 巡检轮次目录为 Markdown 报告

用法:
    python summarize_meminfo.py <轮次目录> [--out 路径]
    python summarize_meminfo.py --selftest [目录]

输入(轮次目录内, 由 memprof.sh 生成):
    cp_<NN>_<label>.txt   dumpsys meminfo <pkg> 完整原文(Android 15 格式, 可能多进程段)
    checkpoints.csv       检查点汇总(seq,label,time,top,gc,pregc_total_pss_kb,...)
    samples.csv           采样时间序列(time,pids,total_pss_kb,java_kb,native_kb,graphics_kb,code_kb)

输出:
    全文打印 stdout, 并写 <轮次目录>/summary.md(可用 --out 覆盖)。数值统一 MB(KB/1024), 缺失记 '-'。
"""
import argparse
import csv
import glob
import os
import re
import sys

# Android 15 明细行格式: Pss Total, Private Dirty, Private Clean, Swap Dirty, Rss Total,
# heap 行/TOTAL 另有 Heap Size/Alloc/Free; 其余行只有 5 个数字。
# 明细行不预设固定名单, 按各检查点原文出现顺序动态收集(见 parse_cp_file 的 order)。


def kb2mb(kb):
    return '-' if kb is None else f'{kb / 1024:.1f}'


def norm_row(name):
    return re.sub(r'\s+', ' ', name.strip()).lower()


def split_row(line):
    """把 '  Native Heap    24000  0  ...' 拆成 (行名, [数字...]); 无数字尾返回 (None, None)。"""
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


def parse_cp_file(path):
    """解析一个 cp_*.txt, 返回主进程段 dict 或 None。

    dict: {pid, proc, rows:{normname:(pss_total_kb, priv_dirty+clean_kb)},
           order:[(normname, 显示名)... 按原文顺序], po_kb, sys_kb}
    Android 15 列序: PssTotal, PrivDirty, PrivClean, SwapDirty, RssTotal[, HeapSize, HeapAlloc, HeapFree];
    非 heap 行只有 5 个数字。Private(D+C) = nums[1] + nums[2]。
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
            cur = {'pid': int(m.group(1)), 'proc': m.group(2), 'rows': {},
                   'order': [], 'po': None, 'sys': None}
            segs.append(cur)
            in_tab = False
            continue
        if cur is None:
            continue
        if not in_tab:
            if len(re.findall(r'------', line)) >= 5:
                in_tab = True
                continue
            m = re.search(r'Private Other:\s+(\d+)', line)
            if m and cur['po'] is None:
                cur['po'] = int(m.group(1))
            m = re.search(r'\bSystem:\s+(\d+)', line)
            if m and cur['sys'] is None:
                cur['sys'] = int(m.group(1))
            continue
        nm, nums = split_row(line)
        if nm is None:
            continue
        n = norm_row(nm)
        if len(nums) >= 5:
            cur['rows'][n] = (nums[0], nums[1] + nums[2])
            if not any(k == n for k, _ in cur['order']):
                cur['order'].append((n, nm))
        if n == 'total':
            in_tab = False
    return segs


def pick_main(segs, pkg):
    if not segs:
        return None
    if pkg:
        for s in segs:
            if s['proc'] == pkg:
                return s
    return segs[0]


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


def md_table(headers, rows):
    out = ['| ' + ' | '.join(str(h) for h in headers) + ' |',
           '|' + '|'.join(['---'] * len(headers)) + '|']
    for r in rows:
        out.append('| ' + ' | '.join(str(x) for x in r) + ' |')
    return '\n'.join(out)


# ---------------- 表 1: 检查点 × 明细行(Pss / Private 两张) ----------------

def _col(parsed, key):
    if not parsed:
        return None, None
    v = parsed['rows'].get(key)
    return (None, None) if v is None else v


def _row_union(cps):
    """所有检查点明细行的并集, 按原文首次出现顺序。"""
    order = []
    seen = set()
    for _, _, p in cps:
        for k, disp in (p.get('order') or []) if p else []:
            if k not in seen:
                seen.add(k)
                order.append((k, disp))
    return order


def _detail_tables(cps):
    order = _row_union(cps)
    heads = ['行 (MB)'] + [f'{s:02d} {l}' for s, l, _ in cps]
    pss_rows, priv_rows = [], []
    for k, disp in order:
        pr, vr = [], []
        for _, _, p in cps:
            a, b = _col(p, k)
            pr.append('-' if a is None else kb2mb(a))
            vr.append('-' if b is None else kb2mb(b))
        pss_rows.append([disp] + pr)
        priv_rows.append([disp] + vr)
    return md_table(heads, pss_rows), md_table(heads, priv_rows)


def build_table1(cps):
    """cps: [(seq, label, parsed_main_or_None)] -> (Pss Total 表, Private(D+C) 表, App Summary 表)"""
    pss_t, priv_t = _detail_tables(cps)
    heads = ['App Summary (MB)'] + [f'{s:02d} {l}' for s, l, _ in cps]
    rows = []
    for disp, key in (('Private Other', 'po'), ('System', 'sys')):
        rows.append([disp] + [kb2mb(p.get(key) if p else None) for _, _, p in cps])
    return pss_t, priv_t, md_table(heads, rows)


# ---------------- 表 2: checkpoints.csv ----------------

def build_table2(rundir):
    path = os.path.join(rundir, 'checkpoints.csv')
    if not os.path.isfile(path):
        return '（无 checkpoints.csv）'
    try:
        with open(path, newline='', encoding='utf-8', errors='replace') as fh:
            rows = list(csv.DictReader(fh))
    except OSError as e:
        return f'（读取 checkpoints.csv 失败: {e}）'
    if not rows:
        return '（checkpoints.csv 为空）'
    heads = ['seq', 'label', 'time', 'top', 'pregc(MB)', 'total(MB)', 'java(MB)',
             'native(MB)', 'graphics(MB)', 'activities', 'views', 'webviews']
    body = []
    for r in rows:
        g = lambda k: r.get(k) or ''
        num = lambda k: kb2mb(int(g(k))) if g(k).isdigit() else '-'
        top = g('top')
        if len(top) > 48:
            top = top[:47] + '…'
        body.append([g('seq'), g('label'), g('time'), top or '-',
                     num('pregc_total_pss_kb'), num('total_pss_kb'), num('java_kb'),
                     num('native_kb'), num('graphics_kb'),
                     g('activities') or '-', g('views') or '-', g('webviews') or '-'])
    return md_table(heads, body)


# ---------------- 表 3: samples.csv ----------------

def hms_to_s(s):
    m = re.fullmatch(r'(\d{1,2}):(\d{2}):(\d{2})', s.strip())
    return int(m.group(1)) * 3600 + int(m.group(2)) * 60 + int(m.group(3)) if m else None


def s_to_hms(sec):
    return f'{sec // 3600:02d}:{sec % 3600 // 60:02d}:{sec % 60:02d}'


def load_samples(rundir):
    """返回 [(sec, total_pss_kb)]; samples.csv 的 pids 列可能含逗号, 统一从行尾取数值列。"""
    path = os.path.join(rundir, 'samples.csv')
    if not os.path.isfile(path):
        return None
    out = []
    try:
        with open(path, encoding='utf-8', errors='replace') as fh:
            lines = fh.read().replace('\r\n', '\n').split('\n')
    except OSError:
        return None
    for line in lines[1:]:
        parts = [p.strip() for p in line.split(',')]
        if len(parts) < 7:
            continue
        t = hms_to_s(parts[0])
        tot = parts[-5]
        if t is None or not tot.isdigit():
            continue
        out.append((t, int(tot)))
    out.sort()
    return out


def _stat(vals):
    if not vals:
        return ('-', '-', '-')
    vs = [v for _, v in vals]
    mb = lambda kb: f'{kb / 1024:.1f}'
    return (mb(sum(vs) / len(vs)), mb(max(vs)), mb(vs[-1]))


def build_table3(rundir, cps):
    samples = load_samples(rundir)
    if samples is None:
        return '（无 samples.csv）\n\n（无检查点分段）'
    if not samples:
        return '（samples.csv 无有效样本）\n\n（无检查点分段）'
    parts = []
    # 3a: 30 秒窗口
    t0 = samples[0][0]
    wins = {}
    for t, v in samples:
        wins.setdefault((t - t0) // 30, []).append((t, v))
    rows = []
    for k in sorted(wins):
        lo, hi = t0 + k * 30, t0 + k * 30 + 30
        mean, mx, last = _stat(wins[k])
        rows.append([f'{k}', f'{s_to_hms(lo)} - {s_to_hms(hi)}', len(wins[k]), mean, mx])
    parts.append(md_table(['窗口(30s)', '时间范围', '样本数', '均值(MB)', '最大(MB)'], rows))
    # 3b: 按 checkpoints.csv 的 time 分段
    cpts = []
    for seq, label, path in cps:
        cp = load_cp_csv_row(rundir, seq)
        if cp:
            t = hms_to_s(cp.get('time', ''))
            if t is not None:
                cpts.append((t, f'cp{seq:02d}({label})'))
    cpts.sort()
    times = [t for t, _ in cpts]
    names = [n for _, n in cpts]
    segs = {}
    for t, v in samples:
        idx = 0
        while idx < len(times) and t >= times[idx]:
            idx += 1
        segs.setdefault(idx, []).append((t, v))
    rows = []
    for idx in sorted(segs):
        if idx == 0:
            name = f'start → {names[0]}' if names else 'start → end'
        elif idx < len(names):
            name = f'{names[idx - 1]} → {names[idx]}'
        else:
            name = f'{names[-1]} → end' if names else f'段{idx}'
        mean, mx, last = _stat(segs[idx])
        lo = s_to_hms(min(t for t, _ in segs[idx]))
        hi = s_to_hms(max(t for t, _ in segs[idx]))
        rows.append([name, f'{lo}~{hi}', len(segs[idx]), mean, mx, last])
    parts.append(md_table(['段', '样本时间范围', '样本数', '均值(MB)', '最大(MB)', '末值(MB)'], rows))
    return '\n\n'.join(parts)


def load_cp_csv_row(rundir, seq):
    path = os.path.join(rundir, 'checkpoints.csv')
    if not os.path.isfile(path):
        return None
    try:
        with open(path, newline='', encoding='utf-8', errors='replace') as fh:
            for r in csv.DictReader(fh):
                if (r.get('seq') or '').strip() == str(seq):
                    return r
    except OSError:
        return None
    return None


# ---------------- 主流程 ----------------

def build_report(rundir):
    pkg = pkg_from_dir(rundir)
    cps = list_cps(rundir)
    parts = [f'# 内存巡检汇总 — {os.path.basename(os.path.normpath(rundir))}']
    note = f'包: {pkg}(由目录名推断)' if pkg else '包: 未知(目录名无 <pkg>-<时间戳> 形状)'
    parts.append(note)
    if cps:
        table1 = []
        for seq, label, path in cps:
            segs = parse_cp_file(path)
            main = pick_main(segs, pkg)
            if main is None:
                table1.append((seq, label, None))
            else:
                table1.append((seq, label, main))
        pss_t, priv_t, as_t = build_table1(table1)
        parts.append('## 表 1a Pss Total MB\n\n' + pss_t)
        parts.append('## 表 1b Private Dirty+Clean MB\n\n' + priv_t)
        parts.append('## 表 1c App Summary\n\n' + as_t)
    else:
        parts.append('## 表 1a/1b/1c meminfo 明细\n\n（无 cp_*.txt）')
    parts.append('## 表 2 检查点汇总\n\n' + build_table2(rundir))
    parts.append('## 表 3 采样时间序列\n\n' + build_table3(rundir, cps))
    return '\n\n'.join(parts) + '\n'


def selftest(outdir):
    """生成样例轮次目录并跑全流程, 校验关键数值。"""
    os.makedirs(outdir, exist_ok=True)
    run = os.path.join(outdir, 'com.mytvb.app-20260101-100000')
    os.makedirs(run, exist_ok=True)

    def meminfo_text(pid, proc, scale=1.0):
        f = lambda v: int(v * scale)
        # (行名, PssTotal, PrivDirty, PrivClean, SwapDirty, RssTotal, HeapSize, HeapAlloc, HeapFree)
        # None 的 heap 列在非 heap 行不打印(Android 15 只输出 5 个数字)
        rows = [
            ('Native Heap', 24000, 23800, 200, 0, 24200, 27436, 20288, 2536),
            ('Dalvik Heap', 7800, 7740, 60, 0, 9000, 18668, 9334, 9334),
            ('Dalvik Other', 1200, 1200, 0, 0, 2400, None, None, None),
            ('Stack', 128, 128, 0, 0, 256, None, None, None),
            ('Ashmem', 40, 0, 0, 0, 400, None, None, None),
            ('Gfx dev', 2048, 2048, 0, 0, 2048, None, None, None),
            ('Other dev', 256, 256, 0, 0, 512, None, None, None),
            ('.so mmap', 3000, 1500, 900, 0, 4000, None, None, None),
            ('.jar mmap', 0, 0, 0, 0, 0, None, None, None),
            ('.apk mmap', 400, 400, 0, 0, 800, None, None, None),
            ('.ttf mmap', 100, 100, 0, 0, 200, None, None, None),
            ('.dex mmap', 5000, 20, 5000, 0, 6000, None, None, None),
            ('.oat mmap', 1200, 1200, 0, 0, 2400, None, None, None),
            ('.art mmap', 2000, 2000, 0, 0, 3000, None, None, None),
            ('Other mmap', 400, 400, 0, 0, 800, None, None, None),
            ('EGL mtrack', 3072, 3072, 0, 0, 3072, None, None, None),
            ('GL mtrack', 2048, 2048, 0, 0, 2048, None, None, None),
            ('Unknown', 800, 800, 0, 0, 1600, None, None, None),
        ]
        core = [sum(r[i] for r in rows) for i in range(1, 6)]
        lines = [f'** MEMINFO in pid {pid} [{proc}] **',
                 '                   Pss  Private  Private     Swap      Rss     Heap     Heap     Heap',
                 '                 Total    Dirty    Clean    Dirty    Total     Size    Alloc     Free',
                 '                ------   ------   ------   ------   ------   ------   ------   ------']
        for nm, *vals in rows:
            vis = [f(v) for v in vals[:5]] + ([] if vals[5] is None else [f(v) for v in vals[5:]])
            lines.append(f'{nm:>16} ' + ''.join(f'{v:>9}' for v in vis))
        heap = [f(46104), f(29622), f(11870)]
        lines.append(f'{"TOTAL":>16} ' + ''.join(f'{v:>9}' for v in [f(x) for x in core] + heap))
        lines += [
            '', ' App Summary', '                       Pss(KB)                        Rss(KB)',
            '                        ------                         ------',
            f'           Java Heap:   {f(8420):>6}                     Java Heap:   {f(8420):>6}',
            f'         Native Heap:  {f(23800):>6}                    Native Heap:  {f(23800):>6}',
            f'                Code:   {f(8434):>6}                           Code:  {f(14380):>6}',
            f'               Stack:    {f(128):>6}                          Stack:    {f(128):>6}',
            f'            Graphics:   {f(7168):>6}                       Graphics:   {f(7168):>6}',
            f'       Private Other:   {f(3540):>6}                  Private Other:   {f(3540):>6}',
            f'              System:   {f(8002):>6}                         System:  {f(16890):>6}',
            '',
            f'                TOTAL PSS:   {f(53492):>6}            TOTAL RSS:   {f(70000):>6}',
            '', ' Objects',
            '               Views:       86        ViewRootImpl:        2',
            '         AppContexts:        5           Activities:        2',
            '            WebViews:        0', '',
        ]
        return '\n'.join(lines)

    with open(os.path.join(run, 'cp_01_cold.txt'), 'w', encoding='utf-8', newline='\n') as fh:
        fh.write('Applications Memory Usage (in Kilobytes):\n\n')
        fh.write(meminfo_text(1234, 'com.mytvb.app', 1.0))
        fh.write('\n')
        fh.write(meminfo_text(2345, 'com.mytvb.app:push', 0.2))
    with open(os.path.join(run, 'cp_02_warm.txt'), 'w', encoding='utf-8', newline='\n') as fh:
        fh.write(meminfo_text(1234, 'com.mytvb.app', 0.95))
    with open(os.path.join(run, 'checkpoints.csv'), 'w', encoding='utf-8', newline='') as fh:
        fh.write('seq,label,time,top,gc,pregc_total_pss_kb,java_kb,native_kb,code_kb,stack_kb,'
                 'graphics_kb,private_other_kb,system_kb,total_pss_kb,allproc_total_pss_kb,'
                 'views,viewroots,appcontexts,activities,webviews\n')
        fh.write('1,cold,10:00:30,u0 com.mytvb.app/.ui.MainActivity ...,,51200,8420,23800,8434,128,7168,3540,8002,53492,60100,86,2,5,2,0\n')
        fh.write('2,warm,10:02:00,u0 com.mytvb.app/.ui.BrowseActivity ...,gc,49152,8000,23000,8434,128,7000,3500,7800,50800,59000,80,2,5,2,0\n')
    with open(os.path.join(run, 'samples.csv'), 'w', encoding='utf-8', newline='') as fh:
        fh.write('time,pids,total_pss_kb,java_kb,native_kb,graphics_kb,code_kb\n')
        for i in range(12):
            t = 10 * 3600 + i * 15
            # 10:00:00..10:02:45; 多进程 pids='1234,2400' 不加引号, 模拟真实格式(字段会多一个)
            fh.write(f'{s_to_hms(t)},1234,2400,{52000 + i * 100},8500,24000,7000,8400\n')
    md = build_report(run)
    out = os.path.join(run, 'summary.md')
    with open(out, 'w', encoding='utf-8') as fh:
        fh.write(md)
    checks = [
        '## 表 1a Pss Total MB',
        '## 表 1b Private Dirty+Clean MB',
        '| Dalvik Other | 1.2 |',                 # 1200/1024=1.2, 非 heap 行只有 5 个数字
        '| .so mmap | 2.9 |',                    # Pss 3000/1024
        '| .so mmap | 2.3 |',                    # Private 1500+900=2400/1024
        '| EGL mtrack | 3.0 |',                  # 3072/1024
        '| Unknown | 0.8 |',
        '| TOTAL | 52.2 |',                      # Pss 53492
        '| TOTAL | 51.6 |',                      # Private D+C 52872
        '| Private Other | 3.5 |',               # 3540/1024
        '| System | 7.8 |',                      # 8002/1024
        '| 1 | cold | 10:00:30 |',
        '| 2 | warm | 10:02:00 |',
        '| 0 | 10:00:00 - 10:00:30 | 2 | 50.8 | 50.9 |',  # 30s 窗口聚合
        'start → cp01(cold)',                     # 分段
        'cp01(cold) → cp02(warm)',
        'cp02(warm) → end',
    ]
    bad = [c for c in checks if c not in md]
    if bad:
        print('FAIL summarize_meminfo.py 自测, 缺少:')
        for b in bad:
            print('  ' + b)
        return 1
    print(f'PASS summarize_meminfo.py 自测 (样例目录: {run}, 报告: {out})')
    return 0


def main(argv=None):
    sys.stdout.reconfigure(encoding='utf-8', errors='replace')
    ap = argparse.ArgumentParser(description='汇总 memprof.sh 巡检轮次目录为 Markdown 报告')
    ap.add_argument('rundir', nargs='?', help='巡检轮次目录')
    ap.add_argument('--out', default=None, help='输出 md 路径(默认 <轮次目录>/summary.md)')
    ap.add_argument('--selftest', nargs='?', const='', default=None, metavar='DIR',
                    help='生成样例轮次目录并自测')
    a = ap.parse_args(argv)
    if a.selftest is not None:
        d = a.selftest or os.path.join(os.path.dirname(os.path.abspath(__file__)), 'selftest')
        return selftest(d)
    if not a.rundir:
        ap.error('需要轮次目录')
    if not os.path.isdir(a.rundir):
        print(f'ERROR: 目录不存在: {a.rundir}', file=sys.stderr)
        return 2
    md = build_report(a.rundir)
    print(md)
    out = a.out or os.path.join(a.rundir, 'summary.md')
    with open(out, 'w', encoding='utf-8') as fh:
        fh.write(md)
    print(f'[written] {out}', file=sys.stderr)
    return 0


if __name__ == '__main__':
    sys.exit(main())
