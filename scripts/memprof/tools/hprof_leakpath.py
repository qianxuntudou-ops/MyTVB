#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
hprof_leakpath.py — 标准 HPROF 泄漏路径分析: GC 根 → 目标对象最短强引用链(类 LeakCanary leak trace)

用法:
    python hprof_leakpath.py <xxx.std.hprof> --target <类名子串|精确名> [--target ...]
        [--roots java|all] [--exact] [--max-instances 6] [--max-depth 40] [--out 报告.md]
        [--fields 对象id ...] [--chain-parent 对象id ...]   (fields/chain-parent 可与 target 同跑或单独跑)

支持 JAVA PROFILE 1.0.x, id 大小取自文件头(4/8 字节), 字节序自适应
(标准 HPROF 为大端; 小端文件如自测构造的也能解析)。
逻辑:
    pass1 解析字符串表/类表/heap 段/primitive array 表(同 hprof_hist.py 布局注释)。
    pass2 一遍扫描收集全部引用边: 实例引用字段(沿继承链自基类向下)/对象数组元素/
    类静态引用字段。GC 根 = ROOT_* 子 tag + CLASS_DUMP 中类型码 2 的静态引用字段。
    弱引用不作为引用边: java.lang.ref.Reference 及其子类(WeakReference/SoftReference/
    PhantomReference/FinalizerReference/Cleaner/WeakHashMap$Entry 等)的 referent 字段一律不跟。
    --roots java(默认): 只从 java 根起搜 = 类静态字段 + THREAD_OBJECT + JAVA_FRAME/
    JNI_LOCAL/THREAD_BLOCK/NATIVE_STACK/MONITOR_USED(线程栈根); 排除 JNI_GLOBAL/
    UNKNOWN/STICKY_CLASS/INTERNED_STRING/FINALIZING/UNREACHABLE。
    --roots all: 全部根(原行为)。
    java 模式下每个 target 输出最多 3 条不同的最短强引用链; java 根不可达而 all 根
    可达的实例标注「仅被 native(JNI) 持有」并给 all 根最短链。
    --exact: target 按类名精确匹配(默认子串)。
    --fields id: 打印该对象全部字段(对象字段=类名+id; 数组=长度+前几个元素类名)。
    --chain-parent id: 沿 mParent 向上打印 View 父链; 顶端是 DecorView 时打印
    mWindowAttributes(type/title/token)与 mAttachInfo 状态及 mParent 类名。
    id→索引用 numpy 排序数组 + searchsorted; 边按 src 排序后 numpy 向量化多源 BFS 记父边;
    对每个 target(类名匹配的实例, 每 target 最多 max-instances 个, 可达优先)输出最短链。
    链上 Thread/Looper/MessageQueue/Handler 等框架节点原样保留不跳过。
    100MB 级 hprof 几分钟内完成, 峰值内存 < 4GB。
    说明: 未复用 hprof_hist.Hprof, 因其(修正前)按小端解析, 在真实 Android 大端 dump 上
    头部 idsize 校验即失败; 本脚本仅复用其常量与纯函数。
"""
import argparse
import bisect
import ctypes
import mmap
import os
import struct
import sys
import time
from array import array

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

try:
    import numpy as np
except ModuleNotFoundError:      # python -I 隔离模式不加载 user site
    import site
    sys.path.append(site.USER_SITE)
    import numpy as np

from hprof_hist import (PRIM_ARR_NAME, TSIZE, TCHAR, pretty_name)

# heap 子 tag → body 额外大小(字节, 不含首个 id)。
# 修正: Android ROOT_THREAD_OBJECT(0x08) = id + u4 threadSeq + u4 status(extra=8),
# hprof_hist.ROOT_EXTRA 将其记为 0, 在真实 dump 上会错位, 故此处自带表不复用。
ROOT_EXTRA = {
    0xFF: lambda ids: 0, 0x05: lambda ids: 0, 0x07: lambda ids: 0,
    0x08: lambda ids: 8,                          # thread object: +u4 seq +u4 status
    0x89: lambda ids: 0, 0x8A: lambda ids: 0, 0x8B: lambda ids: 0,
    0x01: lambda ids: ids,                        # jni global: +ref id
    0x02: lambda ids: 8,                          # jni local: +u4 threadSeq +u4 depth
    0x03: lambda ids: 8,                          # java frame: +u4 seq +u4 frameIdx
    0x04: lambda ids: 4,                          # native stack: +u4
    0x06: lambda ids: 4,                          # thread block: +u4
}

# heap 子 tag
S_CLASS = 0x20
S_INST = 0x21
S_OBJARR = 0x22
S_PRIMARR = 0x23
S_PRIMARR_NODATA = 0x24
T_STRING = 0x01
T_LOAD_CLASS = 0x02
T_HEAP_DUMP = 0x0C
T_HEAP_SEG = 0x1C
ROOT_NAMES = {0xFF: 'UNKNOWN', 0x01: 'JNI_GLOBAL', 0x02: 'JNI_LOCAL',
              0x03: 'JAVA_FRAME', 0x04: 'NATIVE_STACK', 0x05: 'STICKY_CLASS',
              0x06: 'THREAD_BLOCK', 0x07: 'MONITOR_USED', 0x08: 'THREAD_OBJECT',
              0x89: 'INTERNED_STRING', 0x8A: 'FINALIZING', 0x8B: 'UNREACHABLE'}
ACT_BASE = {'android.app.Activity'}
FRAG_BASE = {'androidx.fragment.app.Fragment', 'android.app.Fragment',
             'android.support.v4.app.Fragment'}
# java 根 = 类静态字段(单独处理) + 以下线程栈类根; 其余根(JNI_GLOBAL/UNKNOWN/
# STICKY_CLASS/INTERNED_STRING/FINALIZING/UNREACHABLE)只属 all 模式。
JAVA_ROOT_KINDS = {'THREAD_OBJECT', 'JAVA_FRAME', 'JNI_LOCAL', 'THREAD_BLOCK',
                   'NATIVE_STACK', 'MONITOR_USED'}
# 弱引用: Reference 及其子类的 referent 字段不作为引用边
REF_BASES = {'java.lang.ref.Reference'}
VIEW_BASES = {'android.view.View'}
DECOR_NAMES = {'android.view.DecorView', 'com.android.internal.policy.DecorView'}
_NC = object()
MAX_STDOUT_LINES = 480          # stdout 总行数上限(截断, 完整内容写 --out)
MAX_CHAIN_LINES_STDOUT = 80     # stdout 单条链行数上限


def peak_rss_bytes():
    """Windows 取 PeakWorkingSetSize, 其它平台退化 resource.ru_maxrss; 失败返回 None。"""
    try:
        import ctypes.wintypes as wt

        class PMC(ctypes.Structure):
            _fields_ = [('cb', wt.DWORD), ('PageFaultCount', wt.DWORD),
                        ('PeakWorkingSetSize', ctypes.c_size_t),
                        ('WorkingSetSize', ctypes.c_size_t),
                        ('QuotaPeakPagedPoolUsage', ctypes.c_size_t),
                        ('QuotaPagedPoolUsage', ctypes.c_size_t),
                        ('QuotaPeakNonPagedPoolUsage', ctypes.c_size_t),
                        ('QuotaNonPagedPoolUsage', ctypes.c_size_t),
                        ('PagefileUsage', ctypes.c_size_t),
                        ('PeakPagefileUsage', ctypes.c_size_t)]
        pmc = PMC()
        pmc.cb = ctypes.sizeof(PMC)
        k32 = ctypes.windll.kernel32
        k32.GetCurrentProcess.restype = ctypes.c_void_p
        h = k32.GetCurrentProcess()
        ps = ctypes.windll.psapi
        ps.GetProcessMemoryInfo.argtypes = [ctypes.c_void_p, ctypes.POINTER(PMC),
                                            ctypes.wintypes.DWORD]
        ps.GetProcessMemoryInfo.restype = ctypes.wintypes.BOOL
        if ps.GetProcessMemoryInfo(h, ctypes.byref(pmc), pmc.cb):
            return int(pmc.PeakWorkingSetSize)
    except Exception:
        pass
    try:
        import resource
        return resource.getrusage(resource.RUSAGE_SELF).ru_maxrss * 1024
    except Exception:
        return None


def fmt_b(n):
    if n is None:
        return '-'
    if n >= 1 << 20:
        return f'{n / 1048576:.1f}MB'
    if n >= 1024:
        return f'{n / 1024:.1f}KB'
    return f'{n}B'


# ---------------- HPROF 解析(端序自适应) ----------------

class Hprof:
    """最小 HPROF 解析: strings / 类表 / heap 段 / primitive array 表。

    cls[cid] = [superId, instSize, fields[(nid,type)], name]
    field_layout(cid) 沿继承链自基类向下展开 [(name, type, offset)]。"""

    def __init__(self, path):
        self.path = path
        self.fh = open(path, 'rb')
        self.size = os.fstat(self.fh.fileno()).st_size
        head = self.fh.read(64)
        nul = head.find(b'\x00')
        if nul < 0:
            raise ValueError('非法 HPROF: 头部无 \\0')
        self.version = head[:nul].decode('ascii', 'replace')
        be, = struct.unpack_from('>I', head, nul + 1)
        le, = struct.unpack_from('<I', head, nul + 1)
        if be in (4, 8):
            self.E, self.idsize = '>', be
        elif le in (4, 8):
            self.E, self.idsize = '<', le
        else:
            raise ValueError(f'非法 idsize: BE={be} LE={le}')
        self.data_start = nul + 13   # \0 后: u4 idsize + u4 高位时间 + u4 低位时间
        self.I = struct.Struct(self.E + ('Q' if self.idsize == 8 else 'I'))
        self.id_char = 'Q' if self.idsize == 8 else 'I'
        self.IDNP = (self.E if self.E == '<' else '>') + ('u8' if self.idsize == 8 else 'u4')
        self.mm = mmap.mmap(self.fh.fileno(), 0, access=mmap.ACCESS_READ)
        self.mv = memoryview(self.mm)
        self.strings = {}            # stringId -> bytes
        self.cls_nameid = {}         # classObjId -> nameStringId
        self.cls = {}                # classObjId -> [superId, instSize, fields, name]
        self.segs = []               # [(start, end)] heap 段 body 范围
        self._pa_id = array(self.id_char)
        self._pa_bytes = array('q')
        self._pa_t = array('B')
        self._pa_n = array('q')
        self._pa_off = array('q')
        self.pa_rows = []            # 排序后 [(id, bytes, type, nelems, dataoff)]
        self._pa_ids_sorted = []
        self._layout = {}            # cid -> [(name, type, offset)] / None
        self.subclass_first = False  # 实例字段拼接顺序(由 detect_field_order 检测)

    def close(self):
        try:
            self.mv.release()
        except Exception:
            pass
        try:
            self.mm.close()
        except Exception:
            pass
        try:
            self.fh.close()
        except Exception:
            pass

    # ---------- 基础查询 ----------

    def cname(self, cid):
        e = self.cls.get(cid)
        return e[3] if e and e[3] else f'<cid 0x{cid:x}>'

    def str(self, nid):
        b = self.strings.get(nid)
        return b.decode('utf-8', 'replace') if b is not None else '?'

    def inherits(self, cid, names):
        c, guard = cid, 0
        while c and guard < 64:
            e = self.cls.get(c)
            if not e:
                return False
            if e[3] in names:
                return True
            c = e[0]
            guard += 1
        return False

    def field_layout(self, cid):
        """沿继承链展开实例字段: [(name, type, offset)]; 未知类返回 None。memo。
        两条实测特例(见 README):
        1. ART 的 shadow$_klass_/shadow$_monitor_ 在 CLASS_DUMP 声明中位于 Object 基类
           最前, 但实例数据里写在末尾(所有真实字段之后), 按实际数据布局重排。
        2. 字段拼接顺序(基类先/子类先)由 detect_field_order 抽样检测, 存 self.subclass_first。"""
        lay = self._layout.get(cid, _NC)
        if lay is not _NC:
            return lay
        e = self.cls.get(cid)
        if not e:
            self._layout[cid] = None
            return None
        chain = []
        c, guard = cid, 0
        while c and guard < 64:
            ee = self.cls.get(c)
            if not ee:
                break
            chain.append(ee[2])
            c = ee[0]
            guard += 1
        it = chain if self.subclass_first else reversed(chain)
        out = []
        tail = []
        off = 0
        ids = self.idsize
        for fields in it:
            for nid, t in fields:
                nm = self.str(nid)
                if nm.startswith('shadow$_'):
                    tail.append((nm, t))
                    continue
                out.append((nm, t, off))
                off += ids if t == 2 else TSIZE[t]
        for nm, t in tail:
            out.append((nm, t, off))
            off += ids if t == 2 else TSIZE[t]
        self._layout[cid] = out
        return out

    # ---------- pass 1 ----------

    def pass1(self):
        mv = self.mv
        u = struct.unpack_from
        I = self.I.unpack_from
        E = self.E
        ids = self.idsize
        p = self.data_start
        size = self.size
        while p < size:
            tag = mv[p]
            ln, = u(E + 'I', mv, p + 5)
            body = p + 9
            nxt = body + ln
            if tag == T_STRING:
                if ln >= ids:
                    self.strings[I(mv, body)[0]] = bytes(mv[body + ids:body + ln])
            elif tag == T_LOAD_CLASS:
                self.cls_nameid[I(mv, body + 4)[0]] = I(mv, body + 8 + ids)[0]
            elif tag in (T_HEAP_DUMP, T_HEAP_SEG):
                self.segs.append((body, nxt))
                nxt = self._heap1(mv, body, nxt)
            p = nxt
        for cid, nid in self.cls_nameid.items():
            e = self.cls.get(cid)
            if e is not None:
                e[3] = self.str(nid)
        rows = sorted(zip(self._pa_id, self._pa_bytes, self._pa_t, self._pa_n,
                          self._pa_off))
        self.pa_rows = rows
        self._pa_ids_sorted = [r[0] for r in rows]

    def _walk_class(self, mv, p, store=True):
        """p 指向 CLASS_DUMP 的 classObjId。记录 self.cls[cid], 返回结束偏移。"""
        u = struct.unpack_from
        I = self.I.unpack_from
        E = self.E
        ids = self.idsize
        cid = I(mv, p)[0]
        q = p + ids + 4          # 跳过 stackTraceSerial
        sup = I(mv, q)[0]
        q += 6 * ids             # super + loader + signers + prot + res1 + res2
        inst_size, cpn = u(E + 'IH', mv, q)
        q += 6
        for _ in range(cpn):     # 常量池: u2 index, u1 type, value
            t = mv[q + 2]
            q += 3 + (ids if t == 2 else TSIZE[t])
        sn, = u(E + 'H', mv, q)
        q += 2
        statics = []
        for _ in range(sn):      # 静态字段: id name, u1 type, value(仅记录声明)
            nid = I(mv, q)[0]
            t = mv[q + ids]
            statics.append((nid, t))
            q += ids + 1 + (ids if t == 2 else TSIZE[t])
        fn, = u(E + 'H', mv, q)
        q += 2
        fields = []
        for _ in range(fn):      # 实例字段声明: id name, u1 type
            fields.append((I(mv, q)[0], mv[q + ids]))
            q += ids + 1
        if store:
            self.cls[cid] = [sup, inst_size, fields, '']
        return q

    def _heap1(self, mv, s, e):
        u = struct.unpack_from
        I = self.I.unpack_from
        E = self.E
        ids = self.idsize
        pa_id, pa_bytes, pa_t, pa_n, pa_off = (self._pa_id, self._pa_bytes,
                                               self._pa_t, self._pa_n, self._pa_off)
        p = s
        while p < e:
            tag = mv[p]
            p += 1
            if tag == S_INST:
                nb, = u(E + 'I', mv, p + 4 + 2 * ids)
                p += 8 + 2 * ids + nb
            elif tag == S_PRIMARR:
                oid = I(mv, p)[0]
                n, = u(E + 'I', mv, p + 4 + ids)
                et = mv[p + 8 + ids]
                esz = TSIZE[et]
                pa_id.append(oid)
                pa_bytes.append(n * esz)
                pa_t.append(et)
                pa_n.append(n)
                pa_off.append(p + 9 + ids)
                p += 9 + ids + n * esz
            elif tag == S_OBJARR:
                n, = u(E + 'I', mv, p + 4 + ids)
                p += 8 + 2 * ids + n * ids
            elif tag == S_CLASS:
                p = self._walk_class(mv, p)
            elif tag == S_PRIMARR_NODATA:
                p += ids + 5
            elif tag in ROOT_EXTRA:
                p += ids + ROOT_EXTRA[tag](ids)
            else:
                raise ValueError(f'未知 heap 子 tag 0x{tag:02x} @ 文件偏移 0x{p - 1:x}')
        return p

    def pa_row(self, oid):
        i = bisect.bisect_left(self._pa_ids_sorted, oid)
        if i < len(self._pa_ids_sorted) and self._pa_ids_sorted[i] == oid:
            return self.pa_rows[i]
        return None

    def pa_read(self, row, maxlen=None):
        """row = pa_row() 结果; 返回 (elemType, n, 原始字节)。"""
        _, _, t, n, off = row
        want = n * TSIZE[t] if maxlen is None else min(n * TSIZE[t], maxlen)
        self.fh.seek(off)
        return t, n, self.fh.read(want)


# ---------------- 实例字段拼接顺序自动检测 ----------------

def detect_field_order(hp):
    """检测实例数据的字段拼接顺序: 基类字段在前(HPROF 标准)或子类字段在前
    (部分 ART dump/hprof-conv 产物实测为子类先)。
    取最多 4 个「链深≥3 且真实引用字段≥6」的类的实例, 分别按两种顺序读引用字段值,
    统计命中全部对象 id 集的比例; 子类先严格更高才返回 True。"""
    ids = hp.idsize
    u = struct.unpack_from
    I = hp.I.unpack_from
    E = hp.E
    mv = hp.mv
    want = {}
    for cid, e in hp.cls.items():
        d = 0
        c = cid
        objf = 0
        while c and d < 64:
            ee = hp.cls.get(c)
            if not ee:
                break
            for nid, t in ee[2]:
                if t == 2 and not hp.str(nid).startswith('shadow$_'):
                    objf += 1
            c = ee[0]
            d += 1
        if d >= 3 and objf >= 6:
            want[cid] = objf
    idt = 'I' if ids == 4 else 'Q'
    arr = array(idt)
    samples = {}
    for s, e in hp.segs:
        q = s
        while q < e:
            tag = mv[q]
            q += 1
            if tag == S_INST:
                nb, = u(E + 'I', mv, q + 4 + 2 * ids)
                cid = I(mv, q + 4 + ids)[0]
                arr.append(I(mv, q)[0])
                if cid in want and cid not in samples and nb <= 4096:
                    samples[cid] = (q + 8 + 2 * ids, nb)
                q += 8 + 2 * ids + nb
            elif tag == S_PRIMARR:
                n, = u(E + 'I', mv, q + 4 + ids)
                arr.append(I(mv, q)[0])
                q += 9 + ids + n * TSIZE[mv[q + 8 + ids]]
            elif tag == S_OBJARR:
                n, = u(E + 'I', mv, q + 4 + ids)
                arr.append(I(mv, q)[0])
                q += 8 + 2 * ids + n * ids
            elif tag == S_CLASS:
                arr.append(I(mv, q)[0])
                q = hp._walk_class(mv, q, store=False)
            elif tag == S_PRIMARR_NODATA:
                q += ids + 5
            elif tag in ROOT_EXTRA:
                q += ids + ROOT_EXTRA[tag](ids)
            else:
                q += ids + 5
        if len(samples) >= 4:
            break
    IDNP = np.uint32 if ids == 4 else np.uint64
    sids = np.sort(np.frombuffer(arr, dtype=IDNP))
    ns = len(sids)
    scoreA = [0, 0]
    scoreB = [0, 0]
    for cid, (body, nb) in samples.items():
        chain = []
        c = cid
        while c:
            e = hp.cls.get(c)
            if not e:
                break
            chain.append(e[2])
            c = e[0]
        for subclass_first, score in ((False, scoreA), (True, scoreB)):
            off = 0
            offs = []
            it = chain if subclass_first else reversed(chain)
            for fields in it:
                for nid, t in fields:
                    nm = hp.str(nid)
                    if nm.startswith('shadow$_'):
                        continue
                    if t == 2:
                        offs.append(off)
                    off += ids if t == 2 else TSIZE[t]
            for o in offs:
                if o + ids > nb:
                    break
                v = I(mv, body + o)[0]
                if v == 0:
                    continue
                score[1] += 1
                i = int(np.searchsorted(sids, IDNP(v)))
                if i < ns and sids[i] == IDNP(v):
                    score[0] += 1
    if scoreA[1] == 0 or scoreB[1] == 0:
        return False
    return scoreB[0] / scoreB[1] > scoreA[0] / scoreA[1]


# ---------------- pass2: 一遍扫描收集节点 id / 引用边 / GC 根 / target 命中 ----------------

def collect(hp, targets, exact=False):
    """返回 (node_ids, node_kind, node_cls, e_src, e_dst, e_lab, root_list,
             static_roots, hits, lab_names)
    node_*: 与所有 heap 对象(INST/OBJARR/PRIMARR/CLASS)平行的表;
    kind: 0=类 1=实例 2=对象数组 3=基本数组; e_lab: >=0 = lab_names[l>>1] 的引用字段名
    (bit0=静态字段), <0 = -(数组索引+1)。hits[t] = [(oid, 关键字段串|None)]。
    exact=True 时 target 与类名全等匹配, 否则子串匹配。
    Reference 子类的 referent 字段(弱引用)不收集为引用边。"""
    ids = hp.idsize
    u = struct.unpack_from
    I = hp.I.unpack_from
    E = hp.E
    mv = hp.mv
    idt = 'Q' if ids == 8 else 'I'
    node_ids = array(idt)
    node_kind = array('B')
    node_cls = array('q')
    e_src = array('q')
    e_dst = array('q')
    e_lab = array('q')
    root_list = []          # (oid, kind 名)
    static_roots = []       # (oid, 'STATIC 类.字段')
    hits = [[] for _ in targets]
    lab_names = []
    lab_ids = {}

    def intern(nm):
        v = lab_ids.get(nm)
        if v is None:
            v = len(lab_names)
            lab_ids[nm] = v
            lab_names.append(nm)
        return v

    # target 命中类: cid -> (tidx, slot_i, off, 'd'|'h'|None)
    target_extra = {}
    for cid, e in hp.cls.items():
        nm = e[3]
        if exact:
            ti = next((k for k, sub in enumerate(targets) if sub and sub == nm), -1)
        else:
            ti = next((k for k, sub in enumerate(targets) if sub and sub in nm), -1)
        if ti < 0:
            continue
        ek = None
        if hp.inherits(cid, ACT_BASE):
            ek, fname = 'd', 'mDestroyed'
        elif hp.inherits(cid, FRAG_BASE):
            ek, fname = 'h', 'mHost'
        slot_i, off = -1, -1
        lay = hp.field_layout(cid)
        if lay and ek:
            for j, (fnm, t, o) in enumerate(lay):
                if fnm == fname:
                    slot_i, off = j, o
                    break
        target_extra[cid] = (ti, slot_i, off, ek)

    def extra_str(ek, v):
        if ek == 'd':
            return f'mDestroyed={"true" if v == 1 else "false" if v == 0 else v}'
        if ek == 'h':
            return 'mHost=null' if not v else 'mHost=set'
        return None

    icache = {}
    # 弱引用类集: Reference 及全部子类, 其 referent 字段不作为边
    ref_cids = set()
    for cid, e in hp.cls.items():
        if e[3] in REF_BASES or hp.inherits(cid, REF_BASES):
            ref_cids.add(cid)

    def inst_reader(cid):
        """返回 (sst, offs): sst=(Struct, [(slot_i, labc)], 总字节数) 或 None; offs=[(off, labc)]"""
        r = icache.get(cid, _NC)
        if r is not _NC:
            return r
        lay = hp.field_layout(cid)
        if not lay:
            r = (None, [])
        else:
            # Struct 覆盖全部字段(含尾部 shadow$_*), 与实例数据总宽一致;
            # slots/offs 只取真实引用字段(不含 shadow$_*, 那是数据编码不是引用边);
            # Reference 子类的 referent 是弱引用, 不作为边(WeakReference/SoftReference/
            # PhantomReference/FinalizerReference/Cleaner/WeakHashMap$Entry 等)
            weak = cid in ref_cids

            def keep(nm):
                return (not nm.startswith('shadow$_')
                        and not (weak and nm == 'referent'))
            fmt = E + ''.join(hp.id_char if t == 2 else TCHAR[t] for _, t, _ in lay)
            st = struct.Struct(fmt)
            slots = [(j, intern(nm)) for j, (nm, t, _) in enumerate(lay)
                     if t == 2 and keep(nm)]
            offs = [(o, intern(nm)) for (nm, t, o) in lay
                    if t == 2 and keep(nm)]
            r = ((st, slots, st.size), offs)
        icache[cid] = r
        return r

    for s, e in hp.segs:
        p = s
        while p < e:
            tag = mv[p]
            p += 1
            if tag == S_INST:
                oid = I(mv, p)[0]
                cid = I(mv, p + 4 + ids)[0]
                nb, = u(E + 'I', mv, p + 4 + 2 * ids)
                node_ids.append(oid)
                node_kind.append(1)
                node_cls.append(cid)
                body = p + 8 + 2 * ids
                sst, offs = inst_reader(cid)
                te = target_extra.get(cid)
                if sst and sst[2] == nb:
                    st, slots = sst[0], sst[1]
                    vals = st.unpack_from(mv, body)
                    for si, lc in slots:
                        v = vals[si]
                        if v:
                            e_src.append(oid)
                            e_dst.append(v)
                            e_lab.append(lc * 2)
                    if te:
                        ev = vals[te[1]] if te[1] >= 0 else None
                        hits[te[0]].append((oid, extra_str(te[3], ev)))
                else:               # 布局与实例数据不符/未知类: 按偏移逐字段兜底
                    for off, lc in offs:
                        if off + ids <= nb:
                            v = I(mv, body + off)[0]
                            if v:
                                e_src.append(oid)
                                e_dst.append(v)
                                e_lab.append(lc * 2)
                    if te:
                        ev = (I(mv, body + te[2])[0]
                              if te[2] >= 0 and te[2] + ids <= nb else None)
                        hits[te[0]].append((oid, extra_str(te[3], ev)))
                p += 8 + 2 * ids + nb
            elif tag == S_OBJARR:
                oid = I(mv, p)[0]
                n, = u(E + 'I', mv, p + 4 + ids)
                acid = I(mv, p + 8 + ids)[0]
                node_ids.append(oid)
                node_kind.append(2)
                node_cls.append(acid)
                base = p + 8 + 2 * ids
                if n:
                    arr = np.frombuffer(hp.mm, dtype=hp.IDNP, count=n, offset=base)
                    for k, v in enumerate(arr.tolist()):
                        if v:
                            e_src.append(oid)
                            e_dst.append(int(v))
                            e_lab.append(-(k + 1))
                    del arr
                p += 8 + 2 * ids + n * ids
            elif tag == S_PRIMARR:
                oid = I(mv, p)[0]
                n, = u(E + 'I', mv, p + 4 + ids)
                et = mv[p + 8 + ids]
                node_ids.append(oid)
                node_kind.append(3)
                node_cls.append(et)
                p += 9 + ids + n * TSIZE[et]
            elif tag == S_PRIMARR_NODATA:
                p += ids + 5
            elif tag == S_CLASS:
                cid = I(mv, p)[0]
                node_ids.append(cid)
                node_kind.append(0)
                node_cls.append(0)
                q = p + ids + 4
                q += 6 * ids             # super + loader + signers + prot + res1 + res2
                inst_size, cpn = u(E + 'IH', mv, q)
                q += 6
                for _ in range(cpn):     # 常量池
                    t = mv[q + 2]
                    q += 3 + (ids if t == 2 else TSIZE[t])
                sn, = u(E + 'H', mv, q)
                q += 2
                ce = hp.cls.get(cid)
                cbase = (ce[3] if ce and ce[3] else f'<cid 0x{cid:x}>')
                for _ in range(sn):      # 静态字段
                    nid = I(mv, q)[0]
                    t = mv[q + ids]
                    voff = q + ids + 1
                    q += ids + 1 + (ids if t == 2 else TSIZE[t])
                    if t == 2:
                        v = I(mv, voff)[0]
                        if v:
                            fnm = hp.str(nid)
                            e_src.append(cid)
                            e_dst.append(v)
                            e_lab.append(intern(fnm) * 2 + 1)
                            static_roots.append((v, f'STATIC {cbase}.{fnm}'))
                fn, = u(E + 'H', mv, q)
                q += 2
                q += fn * (ids + 1)
                p = q
            elif tag in ROOT_EXTRA:
                oid = I(mv, p)[0]
                root_list.append((oid, ROOT_NAMES.get(tag, f'0x{tag:02x}')))
                p += ids + ROOT_EXTRA[tag](ids)
            else:
                raise ValueError(f'未知 heap 子 tag 0x{tag:02x} @ 文件偏移 0x{p - 1:x}')
    return (node_ids, node_kind, node_cls, e_src, e_dst, e_lab,
            root_list, static_roots, hits, lab_names)


# ---------------- numpy 索引 + 多源 BFS ----------------

class Graph:
    pass


def build_graph(hp, node_ids, node_kind, node_cls, e_src, e_dst, e_lab,
                root_list, static_roots):
    ids = 8 if node_ids.itemsize == 8 else 4
    mask = (1 << (8 * ids)) - 1
    # python array 是原生端序, 与文件端序无关
    IDNP = np.dtype(np.uint64 if ids == 8 else np.uint32)
    node_np = np.frombuffer(node_ids, dtype=IDNP)
    kind_np = np.frombuffer(node_kind, dtype=np.uint8)
    cls_np = np.frombuffer(node_cls, dtype=np.int64)
    order = np.argsort(node_np, kind='stable')
    sids = node_np[order]
    k_s = kind_np[order]
    c_s = cls_np[order]
    N = len(sids)

    def idx_of(oid):
        o = IDNP.type(oid & mask)
        i = int(np.searchsorted(sids, o))
        return i if (i < N and sids[i] == o) else -1

    es = np.frombuffer(e_src, dtype=np.int64)
    ed = np.frombuffer(e_dst, dtype=np.int64)
    el = np.frombuffer(e_lab, dtype=np.int64)
    es_c = es.astype(IDNP)
    ed_c = ed.astype(IDNP)
    si = np.clip(np.searchsorted(sids, es_c), 0, max(N - 1, 0))
    di = np.clip(np.searchsorted(sids, ed_c), 0, max(N - 1, 0))
    valid = N > 0
    if N:
        valid = (sids[si] == es_c) & (sids[di] == ed_c) & (ed != 0) & (es != 0)
    si = si[valid].astype(np.int64)
    di = di[valid].astype(np.int64)
    el = el[valid]
    o = np.argsort(si, kind='stable')
    g = Graph()
    g.sids = sids
    g.k_s = k_s
    g.c_s = c_s
    g.N = N
    g.ss_s = si[o]                  # 按 src 排序: [start,end) 区间 = 节点出边
    g.dd_s = di[o]
    g.lab_s = el[o]
    g.idx_of = idx_of
    g.sstart = np.searchsorted(g.ss_s, np.arange(N, dtype=np.int64), 'left')
    g.send = np.searchsorted(g.ss_s, np.arange(N, dtype=np.int64), 'right')
    # 根: ROOT_* 优先, 静态字段根在后
    root_kind = {}
    for oid, k in root_list:
        i = idx_of(oid)
        if i >= 0 and i not in root_kind:
            root_kind[i] = k
    for oid, k in static_roots:
        i = idx_of(oid)
        if i >= 0 and i not in root_kind:
            root_kind[i] = k
    g.root_kind = root_kind
    g.parent = np.full(N, -2, dtype=np.int32)
    g.parent_edge = np.full(N, -1, dtype=np.int64)
    return g


def bfs(g, max_depth, banned_edges=None):
    """以 root_kind 的根做多源 BFS, 深度上限 max_depth, 写回 g.parent/parent_edge。
    banned_edges: 屏蔽的边索引集合(用于枚举同目标的其它最短链)。"""
    N = g.N
    parent = np.full(N, -2, dtype=np.int32)
    parent_edge = np.full(N, -1, dtype=np.int64)
    roots = np.array(sorted(g.root_kind), dtype=np.int64)
    if roots.size:
        parent[roots] = -1
    F = roots
    sstart, send = g.sstart, g.send
    dd_s, ss_s = g.dd_s, g.ss_s
    ban = (np.array(sorted(banned_edges), dtype=np.int64)
           if banned_edges else None)
    depth = 0
    while F.size and depth < max_depth:
        lens = send[F] - sstart[F]
        total = int(lens.sum())
        if total == 0:
            break
        off = np.zeros(F.size + 1, dtype=np.int64)
        np.cumsum(lens, out=off[1:])
        sel = np.repeat(sstart[F] - off[:-1], lens) + np.arange(total, dtype=np.int64)
        cd = dd_s[sel]
        m = parent[cd] == -2
        if ban is not None:
            m &= ~np.isin(sel, ban)
        sel = sel[m]
        if sel.size == 0:
            break
        cd = dd_s[sel]
        cs = ss_s[sel]
        uq, fi = np.unique(cd, return_index=True)
        parent[uq] = cs[fi].astype(np.int32)
        parent_edge[uq] = sel[fi]
        F = uq
        depth += 1
    g.parent = parent
    g.parent_edge = parent_edge


def enum_chains(g, t_idxs, k, max_depth, build_chain, chain_key):
    """对每个 target 实例枚举最短链: 先取正常 BFS 树上链(保证每实例至少一条),
    再多轮 BFS(屏蔽已记录链的父边)为不足 k 条的实例逼出形态不同的其它最短链
    (链形态 = 根 + 逐跳(类名, 字段名); 同形态不同实例视为同链)。
    返回 (per, per_keys): per[i] = [(nodes, labs)...], per_keys[i] = [key...]。"""
    per = {}
    per_keys = {}
    bfs(g, max_depth)
    for i in t_idxs:
        if int(g.parent[i]) != -2:
            ch = build_chain(i)
            per[i] = [ch]
            per_keys[i] = [chain_key(ch)]
    need = [i for i in t_idxs if len(per.get(i, ())) < k]
    for _round in range(k - 1):
        if not need:
            break
        banned = {int(g.parent_edge[i]) for i in per}
        bfs(g, max_depth, banned)
        nxt = []
        progressed = False
        for i in need:
            if int(g.parent[i]) == -2:
                continue
            ch = build_chain(i)
            key = chain_key(ch)
            if key in per_keys[i]:
                continue        # 形态相同的链已记录, 不再追该实例
            per[i].append(ch)
            per_keys[i].append(key)
            progressed = True
            if len(per[i]) < k:
                nxt.append(i)
        if not progressed:
            break
        need = nxt
    bfs(g, max_depth)   # 恢复正常最短路树
    return per, per_keys


# ---------------- 渲染 ----------------

def make_renderer(g, hp, lab_names):
    sids, k_s, c_s = g.sids, g.k_s, g.c_s

    def cls_name(idx):
        k = int(k_s[idx])
        c = int(c_s[idx])
        oid = int(sids[idx])
        if k == 0:
            return hp.cname(oid)
        if k == 1:
            e = hp.cls.get(c)
            return e[3] if e and e[3] else f'<cid 0x{c:x}>'
        if k == 2:
            return pretty_name(hp.cname(c))
        row = hp.pa_row(oid)
        et = row[2] if row else c
        n = row[3] if row else '?'
        return f'{PRIM_ARR_NAME.get(et, "?")}[{n}]'

    def lab_txt(l):
        if l < 0:
            return f'[{-l - 1}]'
        return lab_names[l >> 1]

    def build_chain(t_idx):
        """返回 (nodes, labs) 根→target; labs[i] = 边 nodes[i]→nodes[i+1]; 不可达 None。"""
        nodes, labs = [], []
        cur = t_idx
        guard = 0
        while True:
            par = int(g.parent[cur])
            if par == -1:
                nodes.append(cur)
                break
            if par == -2:
                return None
            e = int(g.parent_edge[cur])
            labs.append(int(g.lab_s[e]))
            nodes.append(cur)
            cur = int(g.ss_s[e])
            guard += 1
            if guard > 1 << 20:
                return None
        nodes.reverse()
        labs.reverse()
        return nodes, labs

    def chain_key(ch):
        nodes, labs = ch
        rk = g.root_kind.get(nodes[0], '<root>')
        parts = (rk,)
        for i in range(len(labs)):
            parts = parts + ((cls_name(nodes[i]), lab_txt(labs[i]),
                              cls_name(nodes[i + 1])),)
        return parts

    def chain_lines(ch, t_extra):
        nodes, labs = ch
        out = []
        rk = g.root_kind.get(nodes[0], '<root>')
        rk_disp = rk if rk.startswith('STATIC ') else f'ROOT({rk})'
        out.append(f'{rk_disp} → {cls_name(nodes[0])} (0x{int(sids[nodes[0]]):x})')
        last = len(nodes) - 1
        for i in range(len(labs)):
            l = labs[i]
            holder = cls_name(nodes[i])
            fld = lab_txt(l) if l < 0 else '.' + lab_txt(l)
            line = (f'  → {holder}{fld} → '
                    f'{cls_name(nodes[i + 1])} (0x{int(sids[nodes[i + 1]]):x})')
            if i == last - 1 and t_extra:
                line += f'  [{t_extra}]'
            out.append(line)
        return out

    return cls_name, lab_txt, build_chain, chain_key, chain_lines


# ---------------- --fields / --chain-parent: 轻量定位与字段读取 ----------------

def scan_bodies(hp):
    """一遍轻扫描(不建边): 记录全部实例/对象数组/基本数组的 id→(kind, cid, off, n)。"""
    ids = hp.idsize
    u = struct.unpack_from
    I = hp.I.unpack_from
    E = hp.E
    mv = hp.mv
    idt = 'Q' if ids == 8 else 'I'
    n_id = array(idt)
    n_kind = array('B')
    n_cid = array('q')
    n_off = array('q')
    n_n = array('q')
    for s, e in hp.segs:
        q = s
        while q < e:
            tag = mv[q]
            q += 1
            if tag == S_INST:
                oid = I(mv, q)[0]
                nb, = u(E + 'I', mv, q + 4 + 2 * ids)
                n_id.append(oid)
                n_kind.append(1)
                n_cid.append(I(mv, q + 4 + ids)[0])
                n_off.append(q + 8 + 2 * ids)
                n_n.append(nb)
                q += 8 + 2 * ids + nb
            elif tag == S_OBJARR:
                oid = I(mv, q)[0]
                n, = u(E + 'I', mv, q + 4 + ids)
                n_id.append(oid)
                n_kind.append(2)
                n_cid.append(I(mv, q + 8 + ids)[0])
                n_off.append(q + 8 + 2 * ids)
                n_n.append(n)
                q += 8 + 2 * ids + n * ids
            elif tag == S_PRIMARR:
                oid = I(mv, q)[0]
                n, = u(E + 'I', mv, q + 4 + ids)
                et = mv[q + 8 + ids]
                n_id.append(oid)
                n_kind.append(3)
                n_cid.append(et)
                n_off.append(q + 9 + ids)
                n_n.append(n)
                q += 9 + ids + n * TSIZE[et]
            elif tag == S_CLASS:
                q = hp._walk_class(mv, q, store=False)
            elif tag == S_PRIMARR_NODATA:
                q += ids + 5
            elif tag in ROOT_EXTRA:
                q += ids + ROOT_EXTRA[tag](ids)
            else:
                q += ids + 5
    return NodeMap(hp, n_id, n_kind, n_cid, n_off, n_n)


class NodeMap:
    """id → (kind, cid, off, n) 排序索引(kind: 1=实例 2=对象数组 3=基本数组)。"""

    def __init__(self, hp, n_id, n_kind, n_cid, n_off, n_n):
        self.hp = hp
        IDNP = np.dtype(np.uint64 if n_id.itemsize == 8 else np.uint32)
        arr = np.frombuffer(n_id, dtype=IDNP)
        order = np.argsort(arr, kind='stable')
        self.ids = arr[order]
        self.kind = np.frombuffer(n_kind, dtype=np.uint8)[order]
        self.cid = np.frombuffer(n_cid, dtype=np.int64)[order]
        self.off = np.frombuffer(n_off, dtype=np.int64)[order]
        self.n = np.frombuffer(n_n, dtype=np.int64)[order]
        self.N = len(self.ids)
        mask = (1 << (8 * hp.idsize)) - 1
        IDT = IDNP.type

        def lookup(oid):
            o = IDT(oid & mask)
            i = int(np.searchsorted(self.ids, o))
            return i if (i < self.N and self.ids[i] == o) else -1
        self.lookup = lookup

    def label(self, idx):
        hp = self.hp
        k = int(self.kind[idx])
        c = int(self.cid[idx])
        oid = int(self.ids[idx])
        if k == 1:
            return hp.cname(c)
        if k == 2:
            return pretty_name(hp.cname(c))
        row = hp.pa_row(oid)
        et = row[2] if row else c
        n = row[3] if row else '?'
        return f'{PRIM_ARR_NAME.get(et, "?")}[{n}]'

    def label_of(self, oid):
        i = self.lookup(oid)
        return self.label(i) if i >= 0 else f'<未定位 0x{oid:x}>'

    def fields(self, idx):
        """实例/对象数组 → [((name, type, off), value)]; 布局不符时按偏移兜底。"""
        hp = self.hp
        k = int(self.kind[idx])
        if k == 1:
            cid = int(self.cid[idx])
            body = int(self.off[idx])
            nb = int(self.n[idx])
            lay = hp.field_layout(cid)
            if not lay:
                return []
            fmt = hp.E + ''.join(hp.id_char if t == 2 else TCHAR[t]
                                 for _, t, _ in lay)
            st = struct.Struct(fmt)
            if st.size == nb:
                vals = st.unpack_from(hp.mv, body)
                return list(zip(lay, vals))
            out = []
            for nm, t, o in lay:
                w = hp.idsize if t == 2 else TSIZE[t]
                if o + w <= nb:
                    fc = hp.id_char if t == 2 else TCHAR[t]
                    v, = struct.unpack_from(hp.E + fc, hp.mv, body + o)
                    out.append(((nm, t, o), v))
            return out
        if k == 2:
            oid = int(self.ids[idx])
            base = int(self.off[idx])
            n = int(self.n[idx])
            arr = np.frombuffer(hp.mm, dtype=hp.IDNP, count=n, offset=base)
            return [(('[' + str(i) + ']', 2, 0), int(v))
                    for i, v in enumerate(arr.tolist())]
        return []

    def field(self, idx, name):
        """按字段名取对象字段值, 无则 None。"""
        for (nm, t, _o), v in self.fields(idx):
            if nm == name:
                return v
        return None


def read_string_text(hp, nmap, sid, limit=80):
    """String 实例 id → 文本; 失败返回 None。"""
    j = nmap.lookup(sid)
    if j < 0 or int(nmap.kind[j]) != 1:
        return None
    cid = int(nmap.cid[j])
    if hp.cname(cid) != 'java.lang.String':
        return None
    fl = nmap.fields(j)
    vid = None
    for (nm, t, _o), v in fl:
        if nm == 'value' and t == 2:
            vid = v
            break
    if not vid:
        return None
    row = hp.pa_row(vid)
    if row is None:
        return None
    t, n, raw = hp.pa_read(row, maxlen=limit * 2 * TSIZE[row[2]])
    try:
        if t == 5:
            return raw.decode('utf-16-be' if hp.E == '>' else 'utf-16-le',
                              'replace')[:limit]
        if t == 8:
            return raw.decode('utf-8', 'replace')[:limit]
    except Exception:
        return None
    return None


def fmt_value(hp, nmap, t, v, limit=60):
    """字段值格式化: 对象=类名+id(String 附文本, 数组附长度与前几个元素类名)。"""
    if t != 2:
        if t == 4:
            return 'true' if v else 'false'
        if t == 5:
            ch = chr(v) if 32 <= v < 0x110000 and not (0xD800 <= v < 0xE000) else '?'
            return f"'{ch}' (U+{v:04X})"
        return str(v)
    if not v:
        return 'null'
    lbl = nmap.label_of(v)
    extra = ''
    j = nmap.lookup(v)
    if j >= 0:
        kj = int(nmap.kind[j])
        if kj == 2:
            extra = f' 长度={int(nmap.n[j])}'
            names = [nmap.label_of(int(val))
                     for (_nm, _t, _o), val in nmap.fields(j)[:8] if val]
            if names:
                extra += ', 前%d元素: %s' % (len(names), ', '.join(names))
        elif kj == 3:
            extra = f' 长度={int(nmap.n[j])}'
        elif kj == 1 and hp.cname(int(nmap.cid[j])) == 'java.lang.String':
            txt = read_string_text(hp, nmap, v, limit)
            if txt is not None:
                extra = f' "{txt}"'
    return f'{lbl} (0x{v:x})' + extra


def render_fields(lines, hp, nmap, oid):
    lines.append(f'## --fields 0x{oid:x}')
    lines.append('')
    i = nmap.lookup(oid)
    if i < 0:
        lines.append('对象未在堆中定位(检查 id 是否来自同一份 dump)。')
        lines.append('')
        return
    k = int(nmap.kind[i])
    lbl = nmap.label(i)
    if k == 1:
        fl = nmap.fields(i)
        lines.append(f'实例 {lbl} (0x{oid:x}), {len(fl)} 个声明字段(含继承; '
                     f'shadow$_* 数据字段已略):')
        lines.append('```')
        for (nm, t, _o), v in fl:
            if nm.startswith('shadow$_'):
                continue
            lines.append(f'  {nm} = {fmt_value(hp, nmap, t, v)}')
        lines.append('```')
    elif k == 2:
        n = int(nmap.n[i])
        lines.append(f'对象数组 {lbl} (0x{oid:x}), 长度 {n}。')
        lines.append('```')
        shown = 0
        for (nm, t, _o), v in nmap.fields(i):
            lines.append(f'  {nm} = {fmt_value(hp, nmap, t, v)}')
            shown += 1
            if shown >= 12:
                if n > shown:
                    lines.append(f'  …(其余 {n - shown} 个元素省略)')
                break
        lines.append('```')
    else:
        row = hp.pa_row(oid)
        if row is None:
            lines.append(f'基本数组 {lbl} (0x{oid:x}): 无法读取。')
        else:
            t, n, raw = hp.pa_read(row, maxlen=16 * TSIZE[row[2]])
            fc = {4: 'B', 5: 'H', 6: 'f', 7: 'd', 8: 'b', 9: 'h',
                  10: 'i', 11: 'q'}[t]
            vals = list(struct.unpack(hp.E + f'{len(raw) // TSIZE[t]}{fc}', raw))
            lines.append(f'基本数组 {lbl} (0x{oid:x}), 长度 {n}。前 {len(vals)} 个: '
                         f'{vals}')
    lines.append('')


def render_parent_chain(lines, hp, nmap, oid):
    lines.append(f'## --chain-parent 0x{oid:x}(沿 mParent 向上)')
    lines.append('')
    cur = oid
    seen = set()
    top_decor = None
    while True:
        j = nmap.lookup(cur)
        if j < 0:
            lines.append(f'- 0x{cur:x}: 未在堆中定位, 停。')
            break
        lbl = nmap.label(j)
        cid = int(nmap.cid[j])
        is_view = (int(nmap.kind[j]) == 1 and hp.inherits(cid, VIEW_BASES))
        pv = nmap.field(j, 'mParent') if int(nmap.kind[j]) == 1 else None
        if cur == oid:
            lines.append(f'- {lbl} (0x{cur:x})  [起点]')
        elif is_view or pv:
            lines.append(f'- ↑ mParent → {lbl} (0x{cur:x})')
        if cur in seen:
            lines.append('  ↺mParent 环, 停。')
            break
        seen.add(cur)
        if hp.inherits(cid, DECOR_NAMES):
            top_decor = j
        if not is_view:
            lines.append(f'  {lbl} 不是 View, 停。')
            break
        if not pv:
            lines.append(f'  mParent=null, 顶端(无父)。')
            break
        cur = pv
    if top_decor is not None:
        j = top_decor
        lbl = nmap.label(j)
        lines.append(f'- 顶端 {lbl} (0x{int(nmap.ids[j]):x}) 详情:')
        wa = nmap.field(j, 'mWindowAttributes')
        ai = nmap.field(j, 'mAttachInfo')
        mp = nmap.field(j, 'mParent')
        if wa:
            wj = nmap.lookup(wa)
            wl = nmap.label_of(wa) if wj >= 0 else f'<未定位 0x{wa:x}>'
            lines.append(f'  - mWindowAttributes = {wl} (0x{wa:x})')
            if wj >= 0 and int(nmap.kind[wj]) == 1:
                tf = nmap.fields(wj)
                for fname in ('type', 'title', 'token'):
                    for (nm, t, _o), v in tf:
                        if nm == fname:
                            lines.append(f'      {nm} = {fmt_value(hp, nmap, t, v)}')
                            break
        else:
            lines.append('  - mWindowAttributes = null/未定位')
        if ai:
            lines.append(f'  - mAttachInfo = 非空: {nmap.label_of(ai)} (0x{ai:x})')
        else:
            lines.append('  - mAttachInfo = null(窗口未附着, decor 已 teardown)')
        if mp:
            lines.append(f'  - mParent = {nmap.label_of(mp)} (0x{mp:x})')
        else:
            lines.append('  - mParent = null')
    lines.append('')


# ---------------- 主流程 ----------------

def run(path, targets, max_instances, max_depth, out_path, roots='java',
        exact=False, fields_ids=(), parent_ids=(), max_chains=3):
    t0 = time.perf_counter()
    hp = Hprof(path)
    try:
        t1 = time.perf_counter()
        hp.pass1()
        hp.subclass_first = detect_field_order(hp)
        t2 = time.perf_counter()
        (node_ids, node_kind, node_cls, e_src, e_dst, e_lab,
         root_list, static_roots, hits, lab_names) = collect(hp, targets, exact)
        t3 = time.perf_counter()
        g_all = build_graph(hp, node_ids, node_kind, node_cls, e_src, e_dst, e_lab,
                            root_list, static_roots)
        # java 根视图: 共享边/索引, 仅换根集(parent/parent_edge 由 bfs 各自重建)
        g_java = Graph()
        for k, v in vars(g_all).items():
            setattr(g_java, k, v)
        g_java.root_kind = {i: k for i, k in g_all.root_kind.items()
                            if k.startswith('STATIC ') or k in JAVA_ROOT_KINDS}
        bfs(g_all, max_depth)
        bfs(g_java, max_depth)
        t4 = time.perf_counter()
        cls_name, lab_txt, build_chain, chain_key, chain_lines = \
            make_renderer(g_java if roots == 'java' else g_all, hp, lab_names)
        (_cn_a, _lt_a, build_chain_a, chain_key_a, chain_lines_a) = \
            make_renderer(g_all, hp, lab_names)
        idx_of = g_all.idx_of

        lines = []
        lines.append('# HPROF 泄漏路径报告')
        lines.append('')
        lines.append(f'- 文件: `{path}`({fmt_b(hp.size)}, {hp.version}, '
                     f'id={hp.idsize}B, {"大端" if hp.E == ">" else "小端"}, '
                     f'实例字段序: {"子类字段在前(自动检测)" if hp.subclass_first else "基类字段在前(标准)"})')
        lines.append(f'- targets: {targets}; roots={roots}; exact={exact}; '
                     f'max-instances={max_instances}; max-depth={max_depth}; '
                     f'弱引用(Reference.referent)不作为边')
        if roots == 'java':
            lines.append('- java 根 = 类静态字段 + THREAD_OBJECT/JAVA_FRAME/JNI_LOCAL/'
                         'THREAD_BLOCK/NATIVE_STACK/MONITOR_USED; '
                         '排除 JNI_GLOBAL/UNKNOWN/STICKY_CLASS/INTERNED_STRING/'
                         'FINALIZING/UNREACHABLE')
        n_inst = sum(1 for k in node_kind if k == 1)
        n_oarr = sum(1 for k in node_kind if k == 2)
        n_cls = sum(1 for k in node_kind if k == 0)
        n_parr = sum(1 for k in node_kind if k == 3)
        lines.append(f'- 对象 {g_all.N}(实例 {n_inst} / 对象数组 {n_oarr} / '
                     f'类 {n_cls} / 基本数组 {n_parr}), '
                     f'引用边 {len(e_lab)}, GC 根 {len(root_list) + len(static_roots)}'
                     f'(ROOT {len(root_list)} + STATIC {len(static_roots)})')
        t5 = time.perf_counter()
        lines.append(f'- 耗时: pass1 {t2 - t1:.1f}s / 建边 {t3 - t2:.1f}s / '
                     f'BFS {t4 - t3:.1f}s / 总 {t5 - t0:.1f}s; '
                     f'峰值内存 {fmt_b(peak_rss_bytes())}')
        lines.append('')

        for ti, sub in enumerate(targets):
            lines.append(f'## target `{sub}`')
            insts = hits[ti]
            if not insts:
                lines.append('')
                lines.append('无匹配实例。')
                lines.append('')
                continue
            if roots == 'java':
                t_map = []
                for oid, ex in insts:
                    i = idx_of(oid)
                    if i >= 0:
                        t_map.append((i, oid, ex))
                t_idxs = [t[0] for t in t_map]
                per, _pk = (enum_chains(g_java, t_idxs, max_chains, max_depth,
                                        build_chain, chain_key)
                            if t_idxs else ({}, {}))
                # 枚举结束已恢复正常树: 树上可达 = java 根可达
                jtree, rows_nat, rows_dead = [], [], []
                for i, oid, ex in t_map:
                    if int(g_java.parent[i]) != -2:
                        jtree.append((i, oid, ex))
                    else:
                        ca = build_chain_a(i)
                        if ca is not None:
                            rows_nat.append((len(ca[1]), oid, ex, ca))
                        else:
                            rows_dead.append((oid, ex))
                lines.append('')
                lines.append(f'匹配 {len(t_map)} 个实例: '
                             f'java 根可达 {len(jtree)}, '
                             f'仅被非 java 根(native/JNI 等)持有 {len(rows_nat)}, '
                             f'完全不可达 {len(rows_dead)}。')
                groups = {}
                order = []

                def add_chain(ch, oid, ex):
                    k = chain_key(ch)
                    if k not in groups:
                        groups[k] = [ch, []]
                        order.append(k)
                    if (oid, ex) not in groups[k][1]:
                        groups[k][1].append((oid, ex))

                for i, oid, ex in t_map:          # 每实例树上链优先, 保证覆盖
                    if per.get(i):
                        add_chain(per[i][0], oid, ex)
                for i, oid, ex in t_map:          # 再补各实例其它不同链至 max_chains 组
                    for ch in per.get(i, [])[1:]:
                        if len(order) >= max_chains:
                            break
                        add_chain(ch, oid, ex)
                gi = 0
                for k in order:
                    ch, inst_list = groups[k]
                    gi += 1
                    lines.append('')
                    if len(inst_list) > 1:
                        lines.append(f'### 链 {gi}({len(inst_list)} 个实例链相同)')
                    else:
                        lines.append(f'### 链 {gi}(1 个实例)')
                    lines.append('')
                    lines.append('```')
                    lines.extend(chain_lines(ch, None))
                    lines.append('```')
                    inst_txt = ', '.join(
                        f'0x{o2:x}' + (f'({e2})' if e2 else '')
                        for o2, e2 in inst_list)
                    nh = len(ch[1])
                    tail = '(GC 根直接持有)' if nh == 0 else ''
                    lines.append(f'实例: {inst_txt}; 链长 {nh} 跳 {tail}'.rstrip())
                unshown = []
                for i, oid, ex in jtree:
                    if per.get(i) and chain_key(per[i][0]) not in order:
                        unshown.append((oid, ex))
                if unshown:
                    lines.append('')
                    oids = ', '.join(f'0x{o2:x}' for o2, _e in unshown[:20])
                    more = (f' …(+{len(unshown) - 20})'
                            if len(unshown) > 20 else '')
                    lines.append(f'另有 {len(unshown)} 个 java 可达实例未展示'
                                 f'(不同链数达上限 {max_chains}): {oids}{more}')
                if rows_nat:
                    rows_nat.sort(key=lambda r: (r[0], r[2]))
                    lines.append('')
                    lines.append(f'### 仅被 native(JNI) 根持有(java 根不可达): '
                                 f'{len(rows_nat)} 个')
                    nat_groups = []
                    for r in rows_nat:
                        k = chain_key_a(r[3])
                        if nat_groups and nat_groups[-1][0] == k:
                            nat_groups[-1][1].append(r)
                        elif len(nat_groups) < 3:
                            nat_groups.append((k, [r]))
                    gi = 0
                    for _k, grp in nat_groups:
                        gi += 1
                        lines.append('')
                        lines.append(f'#### native 链 {gi}({len(grp)} 个实例)')
                        lines.append('')
                        lines.append('```')
                        lines.extend(chain_lines_a(grp[0][3], grp[0][2]))
                        lines.append('```')
                        inst_txt = ', '.join(f'0x{r2[1]:x}' for r2 in grp)
                        lines.append(f'实例: {inst_txt}; '
                                     f'链长 {len(grp[0][3][1])} 跳')
                if rows_dead:
                    lines.append('')
                    oids = ', '.join(f'0x{r[0]:x}' for r in rows_dead[:20])
                    more = (f' …(+{len(rows_dead) - 20})'
                            if len(rows_dead) > 20 else '')
                    lines.append(f'完全不可达 {len(rows_dead)} 个(无任何根引用链, '
                                 f'等待回收): {oids}{more}')
                lines.append('')
                continue
            rows = []
            for oid, ex in insts:
                i = idx_of(oid)
                if i < 0:
                    continue
                vis = int(g_all.parent[i]) != -2
                ch = build_chain_a(i) if vis else None
                dep = len(ch[0]) - 1 if ch else (1 << 30)
                rows.append((0 if vis else 1, dep, oid, ex, i, ch))
            rows.sort(key=lambda r: (r[0], r[1], r[2]))
            n_vis = sum(1 for r in rows if r[0] == 0)
            show = rows[:max_instances]
            lines.append('')
            lines.append(f'匹配 {len(rows)} 个实例(all 根), 可达 {n_vis}, '
                         f'展示前 {len(show)}(可达优先)。')
            gi = 0
            kx = 0
            while kx < len(show):
                r = show[kx]
                if r[0] == 1:
                    break
                key = chain_key_a(r[5])
                grp = [r]
                j = kx + 1
                while j < len(show):
                    rj = show[j]
                    if rj[0] == 1 or chain_key_a(rj[5]) != key:
                        break
                    grp.append(rj)
                    j += 1
                gi += 1
                lines.append('')
                if len(grp) > 1:
                    lines.append(f'### 链 {gi}({len(grp)} 个实例链完全相同)')
                else:
                    lines.append(f'### 链 {gi}(1 个实例)')
                lines.append('')
                lines.append('```')
                lines.extend(chain_lines_a(grp[0][5], grp[0][3]))
                lines.append('```')
                inst_txt = ', '.join(f'0x{r2[2]:x}' + (f'({r2[3]})' if r2[3] else '')
                                     for r2 in grp)
                nh = len(grp[0][5][1])
                tail = '(GC 根直接持有)' if nh == 0 else ''
                lines.append(f'实例: {inst_txt}; 链长 {nh} 跳 {tail}'.rstrip())
                kx = j
            unreach = [r for r in rows if r[0] == 1]
            if unreach:
                lines.append('')
                oids = ', '.join(f'0x{r[2]:x}' for r in unreach[:20])
                more = f' …(+{len(unreach) - 20})' if len(unreach) > 20 else ''
                lines.append(f'不可达 {len(unreach)} 个实例(无 GC 根引用链, 等待回收): '
                             f'{oids}{more}')
            lines.append('')

        if fields_ids or parent_ids:
            t5b = time.perf_counter()
            nmap = scan_bodies(hp)
            for oid in fields_ids:
                render_fields(lines, hp, nmap, oid)
            for oid in parent_ids:
                render_parent_chain(lines, hp, nmap, oid)
            lines.append(f'(fields/chain-parent 定位扫描耗时 '
                         f'{time.perf_counter() - t5b:.1f}s)')
            lines.append('')

        t6 = time.perf_counter()
        full = '\n'.join(lines) + '\n'
        if out_path:
            with open(out_path, 'w', encoding='utf-8') as fh:
                fh.write(full)
        # stdout 截断打印(单条链超过 MAX_CHAIN_LINES_STDOUT 行只保留前若干行)
        out_lines = full.splitlines()
        limited = []
        chain_n = 0
        for ln in out_lines:
            if ln.startswith('```'):
                chain_n = 0
                limited.append(ln)
                continue
            if chain_n > 0:
                chain_n += 1
                if chain_n > MAX_CHAIN_LINES_STDOUT:
                    continue
            limited.append(ln)
            if ln.startswith('  → '):
                chain_n = max(chain_n, 1)
        if len(limited) > MAX_STDOUT_LINES:
            limited = limited[:MAX_STDOUT_LINES]
            limited.append(f'…(stdout 截断, 共 {len(out_lines)} 行, '
                           f'完整内容见 {out_path or "--out 未指定, 未写文件"})')
        print('\n'.join(limited))
        print(f'\n[耗时 总 {t6 - t0:.1f}s | pass1 {t2 - t1:.1f}s | 建边 {t3 - t2:.1f}s | '
              f'BFS+渲染 {t5 - t3:.1f}s | 峰值内存 {fmt_b(peak_rss_bytes())}]')
    finally:
        try:
            hp.close()
        except Exception:
            pass


def main(argv=None):
    try:
        sys.stdout.reconfigure(encoding='utf-8', errors='replace')
    except Exception:
        pass
    ap = argparse.ArgumentParser(
        description='HPROF 泄漏路径: GC 根 → 目标对象最短引用链')
    ap.add_argument('hprof', help='xxx.std.hprof 路径')
    ap.add_argument('--target', action='append', default=None,
                    help='目标类名(--exact 时全等匹配, 否则子串), 可重复')
    ap.add_argument('--roots', choices=['java', 'all'], default='java',
                    help='根模式: java=类静态字段+线程栈根(默认), all=全部根')
    ap.add_argument('--exact', action='store_true',
                    help='target 按类名精确匹配(避免子串命中内部类)')
    ap.add_argument('--fields', action='append', type=lambda s: int(s, 0),
                    default=None, metavar='ID',
                    help='打印该对象全部字段(支持 0x 十六进制), 可重复')
    ap.add_argument('--chain-parent', action='append', type=lambda s: int(s, 0),
                    default=None, dest='chain_parent', metavar='ID',
                    help='沿 mParent 打印 View 父链(支持 0x), 可重复')
    ap.add_argument('--max-instances', type=int, default=6,
                    help='每个 target 最多展示实例数(默认 6)')
    ap.add_argument('--max-chains', type=int, default=3,
                    help='java 模式每个 target 最多展示不同链数(默认 3)')
    ap.add_argument('--max-depth', type=int, default=40,
                    help='BFS 最大深度(默认 40)')
    ap.add_argument('--out', default=None, help='Markdown 报告路径')
    a = ap.parse_args(argv)
    targets = a.target or []
    fields_ids = a.fields or []
    parent_ids = a.chain_parent or []
    if not targets and not fields_ids and not parent_ids:
        ap.error('需要 --target / --fields / --chain-parent 至少其一')
    run(a.hprof, targets, a.max_instances, a.max_depth, a.out,
        roots=a.roots, exact=a.exact, fields_ids=fields_ids,
        parent_ids=parent_ids, max_chains=a.max_chains)
    return 0


if __name__ == '__main__':
    sys.exit(main())
