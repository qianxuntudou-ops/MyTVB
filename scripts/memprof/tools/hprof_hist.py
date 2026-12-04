#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
hprof_hist.py — 标准 HPROF(Android am dumpheap + hprof-conv 产物)直方图 / Bitmap / 泄漏分析

用法:
    python hprof_hist.py <xxx.std.hprof> [--top 60] [--bitmaps 40] [--arrays 30] [--out 报告.md]
    python hprof_hist.py --selftest [目录]

支持 JAVA PROFILE 1.0.x, id 大小取自文件头(4/8 字节), 字节序自适应
(标准 HPROF / Android dump 为大端; 小端文件如自测场景 3 也能解析)。
报告打印 stdout(长表截断)并写 --out 的 Markdown。
设计: memoryview/struct 批量解包, 除引用链分析外不逐对象建 Python 对象, 200MB 级几分钟内完成。
"""
import argparse
import bisect
import heapq
import mmap
import os
import struct
import sys
from array import array
from collections import defaultdict

try:
    import numpy as np
except ModuleNotFoundError:      # python -I 隔离模式不加载 user site
    import site
    sys.path.append(site.USER_SITE)
    try:
        import numpy as np
    except ModuleNotFoundError:
        np = None

# ---- record tags ----
T_STRING = 0x01
T_LOAD_CLASS = 0x02
T_HEAP_DUMP = 0x0C
T_HEAP_SEG = 0x1C
T_HEAP_END = 0x2C
# ---- heap 子 tags ----
S_CLASS = 0x20
S_INST = 0x21
S_OBJARR = 0x22
S_PRIMARR = 0x23
S_PRIMARR_NODATA = 0x24
# root 子 tag → body 额外大小(字节, 不含首个 id)
ROOT_EXTRA = {
    0xFF: lambda ids: 0, 0x05: lambda ids: 0, 0x07: lambda ids: 0,
    0x08: lambda ids: 8,                          # thread object: +u4 threadSeq +u4 status
    0x89: lambda ids: 0, 0x8A: lambda ids: 0, 0x8B: lambda ids: 0,
    # Android 扩展 root(interned/finalizing/unreachable)
    0x01: lambda ids: ids,                        # jni global: +ref id
    0x02: lambda ids: 8,                          # jni local: +u4 threadSeq +u4 depth
    0x03: lambda ids: 8,                          # java frame: +u4 threadSeq +u4 frameIdx
    0x04: lambda ids: 4,                          # native stack: +u4
    0x06: lambda ids: 4,                          # thread block: +u4
}
# 值类型码 → 字节数(2=object 按 id 大小)
TSIZE = {2: None, 4: 1, 5: 2, 6: 4, 7: 8, 8: 1, 9: 2, 10: 4, 11: 8}
TCHAR = {2: 'id', 4: 'B', 5: 'H', 6: 'f', 7: 'd', 8: 'b', 9: 'h', 10: 'i', 11: 'q'}
PRIM_ARR_NAME = {4: 'boolean[]', 5: 'char[]', 6: 'float[]', 7: 'double[]',
                 8: 'byte[]', 9: 'short[]', 10: 'int[]', 11: 'long[]'}
JARR = {'Z': 'boolean[]', 'C': 'char[]', 'F': 'float[]', 'D': 'double[]',
        'B': 'byte[]', 'S': 'short[]', 'I': 'int[]', 'J': 'long[]'}
INTEREST_NAMED = ['android.webkit.WebView', 'android.view.ViewRootImpl',
                  'com.google.android.exoplayer2.ExoPlayerImpl', 'android.view.Surface',
                  'android.graphics.SurfaceTexture', 'android.media.MediaCodec']
PRIM_TYPES = (8, 5, 10, 11)   # 报告专题: byte/char/int/long
_NC = object()                # memo 哨兵(区分「未缓存」与「缓存了 None」)


def pretty_name(nm):
    """[Lx.Y; → x.Y[]; [[I → int[][]; 其它原样。"""
    if not nm:
        return '<unknown>'
    if nm.startswith('['):
        k = 0
        while k < len(nm) and nm[k] == '[':
            k += 1
        el = nm[k:]
        if el.startswith('L') and el.endswith(';'):
            base = el[1:-1]
        elif el in JARR:
            base = JARR[el]
        else:
            base = el or '?'
        return base + '[]' * k
    return nm


def bucket_of(nm):
    """包前缀聚合: java./android./androidx./kotlin*/com.mytvb.* 取前 3 段, 其余取前 2 段; 基础类型数组各算一组。"""
    if nm.endswith('[]'):
        base = nm[:-2]
        if base and '.' not in base and base in ('byte', 'char', 'short', 'boolean',
                                                 'int', 'long', 'float', 'double'):
            return nm
    parts = nm.split('.')
    fine = nm.startswith(('java.', 'android.', 'androidx.', 'kotlin', 'com.mytvb.'))
    n = 3 if fine else 2
    return '.'.join(parts[:n]) if len(parts) > n else nm


def fmt_b(n):
    if n is None:
        return '-'
    if n >= 1 << 20:
        return f'{n / 1048576:.2f}MB'
    if n >= 1024:
        return f'{n / 1024:.1f}KB'
    return f'{n}B'


class Hprof:
    def __init__(self, path):
        self.path = path
        self.fh = open(path, 'rb')
        self.size = os.fstat(self.fh.fileno()).st_size
        head = self.fh.read(64)
        nul = head.find(b'\x00')
        if nul < 0:
            raise ValueError('非法 HPROF: 头部无 \\0')
        self.version = head[:nul].decode('ascii', 'replace')
        # 端序自适应: 标准 HPROF(含 Android am dumpheap + hprof-conv 产物)为大端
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
        self.mm = mmap.mmap(self.fh.fileno(), 0, access=mmap.ACCESS_READ)
        self.mv = memoryview(self.mm)
        self.subclass_first = False  # 实例字段拼接顺序(由 detect_field_order 检测)
        # 元数据
        self.strings = {}          # stringId -> bytes
        self.cls_nameid = {}       # classObjId -> nameStringId
        self.cls = {}              # classObjId -> [superId, instSize, fields[(nid,type)], name]
        self.inst = {}             # classObjId -> [count, shallowBytes]
        self.objarr = {}           # arrClassObjId -> [count, bytes(n*idsize)]
        self.segs = []             # [(start,end)] heap segment body 范围
        # primitive arrays 平行表(pass1 收集, 结束后排序)
        self._pa_id = array(self.id_char)
        self._pa_bytes = array('q')
        self._pa_t = array('B')
        self._pa_n = array('q')
        self._pa_off = array('q')
        self.pa_rows = []          # 排序后 [(id, bytes, type, nelems, dataoff)]
        # pass2 产物
        self.bitmaps = []          # [(oid, cid, w, h, alloc)] alloc<0 表示类无该字段
        self.act_info = {}         # cid -> [total, destroyed_true, destroyed_false]
        self.frag_info = {}        # cid -> [total, host_null]
        self.thread_count = 0
        self.thread_name_sids = [] # String 对象 id 列表
        self._sv_str = array(self.id_char)
        self._sv_val = array(self.id_char)
        self._sv_index = None      # (sorted_ids, sorted_vals)
        # 缓存
        self._layout = {}          # cid -> [(fieldname, type, offset)] / None
        self._icache = {}          # cid -> (Struct|None, ref_slots, special_reader|None)
        self._oacache = {}         # n -> Struct
        self.special = {}          # cid -> reader tuple
        self.act_cids = set()
        self.frag_cids = set()
        self.view_cids = set()
        self.bitmap_cids = set()

    def close(self):
        try:
            self.mv.release()
        except Exception:
            pass
        try:
            self.mm.close()
        finally:
            self.fh.close()

    # ---------- 基础查询 ----------

    def cname(self, cid):
        e = self.cls.get(cid)
        return e[3] if e and e[3] else f'<cid 0x{cid:x}>'

    def cpname(self, cid):
        return pretty_name(self.cname(cid))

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
        两条实测特例(与 hprof_leakpath 一致):
        1. ART 的 shadow$_klass_/shadow$_monitor_ 在 CLASS_DUMP 声明中位于 Object 基类
           最前, 但实例数据里写在末尾, 按实际数据布局重排到尾部。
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

    def detect_field_order(self):
        """检测实例数据的字段拼接顺序: 基类字段在前(HPROF 标准)或子类字段在前
        (部分 ART dump/hprof-conv 产物实测为子类先)。numpy 不可用时保持 False。
        取最多 4 个「链深≥3 且真实引用字段≥6」的类的实例, 分别按两种顺序读引用字段值,
        统计命中全部对象 id 集的比例; 子类先严格更高才返回 True。"""
        if np is None:
            return False
        ids = self.idsize
        u = struct.unpack_from
        I = self.I.unpack_from
        E = self.E
        mv = self.mv
        want = {}
        for cid, e in self.cls.items():
            d = 0
            c = cid
            objf = 0
            while c and d < 64:
                ee = self.cls.get(c)
                if not ee:
                    break
                for nid, t in ee[2]:
                    if t == 2 and not self.str(nid).startswith('shadow$_'):
                        objf += 1
                c = ee[0]
                d += 1
            if d >= 3 and objf >= 6:
                want[cid] = objf
        idt = 'I' if ids == 4 else 'Q'
        arr = array(idt)
        samples = {}
        for s, e in self.segs:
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
                    q = self._walk_class(mv, q, False)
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
                e = self.cls.get(c)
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
                        nm = self.str(nid)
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

    # ---------- pass 1: 结构与统计 ----------

    def pass1(self):
        mv = self.mv
        u = struct.unpack_from
        I = self.I.unpack_from
        E = self.E
        ids = self.idsize
        p = self.data_start
        size = self.size
        while p < size:
            tag, = u('<B', mv, p)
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
            elif tag == T_HEAP_END:
                pass
            # 其余 record(STACK_FRAME/TRACE 等)忽略
            p = nxt
        # 类名回填
        for cid, nid in self.cls_nameid.items():
            e = self.cls.get(cid)
            if e is not None:
                e[3] = self.str(nid)
        # primitive array 表排序
        rows = sorted(zip(self._pa_id, self._pa_bytes, self._pa_t, self._pa_n, self._pa_off))
        self.pa_rows = rows
        self._pa_ids_sorted = [r[0] for r in rows]

    def _valsize(self, mv, pos, t):
        return self.idsize if t == 2 else TSIZE[t]

    def _walk_class(self, mv, p, store):
        """p 指向 CLASS_DUMP 的 classObjId。返回结束偏移。store=False 仅跳过。"""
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
            q += 3 + self._valsize(mv, q + 2, mv[q + 2])
        sn, = u(E + 'H', mv, q)
        q += 2
        statics = []
        for _ in range(sn):      # 静态字段: id name, u1 type, value
            nid = I(mv, q)[0]
            t = mv[q + ids]
            statics.append((nid, t))
            q += ids + 1 + self._valsize(mv, q + ids + 1, t)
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
        inst = self.inst
        objarr = self.objarr
        pa_id, pa_bytes, pa_t, pa_n, pa_off = (self._pa_id, self._pa_bytes,
                                               self._pa_t, self._pa_n, self._pa_off)
        p = s
        while p < e:
            tag = mv[p]
            p += 1
            if tag == S_INST:
                cid = I(mv, p + 4 + ids)[0]
                nb, = u(E + 'I', mv, p + 4 + 2 * ids)
                st = inst.get(cid)
                if st is None:
                    inst[cid] = [1, nb]
                else:
                    st[0] += 1
                    st[1] += nb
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
                acid = I(mv, p + 8 + ids)[0]
                st = objarr.get(acid)
                if st is None:
                    objarr[acid] = [1, n * ids]
                else:
                    st[0] += 1
                    st[1] += n * ids
                p += 8 + 2 * ids + n * ids
            elif tag == S_CLASS:
                p = self._walk_class(mv, p, True)
            elif tag == S_PRIMARR_NODATA:
                pass
            elif tag in ROOT_EXTRA:
                p += ids + ROOT_EXTRA[tag](ids)
            else:
                raise ValueError(f'未知 heap 子 tag 0x{tag:02x} @ 文件偏移 0x{p - 1:x}')
        return p

    # ---------- pass 2 准备: special 读者 ----------

    def prepare_special(self):
        ACT = {'android.app.Activity'}
        FRAG = {'androidx.fragment.app.Fragment', 'android.app.Fragment',
                'android.support.v4.app.Fragment'}
        for cid, e in self.cls.items():
            nm = e[3]
            if nm == 'java.lang.String' or nm == 'java.lang.Thread':
                continue
            if self.inherits(cid, ACT):
                self.act_cids.add(cid)
            elif self.inherits(cid, FRAG):
                self.frag_cids.add(cid)
        # view 基类 cid 集(含子类)
        for cid, e in self.cls.items():
            if self.inherits(cid, {'android.view.View', 'android.view.ViewGroup'}):
                self.view_cids.add(cid)

        def slot(lay, name):
            for i, (nm, t, o) in enumerate(lay or ()):
                if nm == name:
                    return i
            return -1

        for cid, (cnt, _) in self.inst.items():
            nm = self.cname(cid)
            lay = self.field_layout(cid)
            rd = None
            if nm == 'java.lang.String':
                rd = ('string', slot(lay, 'value'))
            elif nm == 'java.lang.Thread':
                rd = ('thread', slot(lay, 'name'))
            elif self.inherits(cid, {'android.graphics.Bitmap'}):
                self.bitmap_cids.add(cid)
                rd = ('bitmap', slot(lay, 'mWidth'), slot(lay, 'mHeight'),
                      slot(lay, 'mAllocationByteCount'))
            elif cid in self.act_cids:
                rd = ('activity', slot(lay, 'mDestroyed'))
            elif cid in self.frag_cids:
                rd = ('fragment', slot(lay, 'mHost'))
            if rd:
                self.special[cid] = rd

    def _on_special(self, rd, vals, oid, cid):
        kind = rd[0]
        if kind == 'bitmap':
            _, iw, ih, ial = rd
            w = vals[iw] if iw >= 0 else 0
            h = vals[ih] if ih >= 0 else 0
            al = vals[ial] if ial >= 0 else -1
            self.bitmaps.append((oid, cid, w, h, al))
        elif kind == 'activity':
            _, islot = rd
            dv = vals[islot] if islot >= 0 else None
            e = self.act_info.get(cid)
            if e is None:
                e = self.act_info[cid] = [0, 0, 0]
            e[0] += 1
            if dv == 1:
                e[1] += 1
            elif dv == 0:
                e[2] += 1
        elif kind == 'fragment':
            _, islot = rd
            hv = vals[islot] if islot >= 0 else None
            e = self.frag_info.get(cid)
            if e is None:
                e = self.frag_info[cid] = [0, 0]
            e[0] += 1
            if hv == 0:
                e[1] += 1
        elif kind == 'thread':
            _, islot = rd
            self.thread_count += 1
            self.thread_name_sids.append(vals[islot] if islot >= 0 else 0)
        elif kind == 'string':
            _, islot = rd
            self._sv_str.append(oid)
            self._sv_val.append(vals[islot] if islot >= 0 else 0)

    # ---------- 扫描(引用匹配 + special 读取) ----------

    def _inst_cache(self, cid):
        c = self._icache.get(cid, _NC)
        if c is not _NC:
            return c
        lay = self.field_layout(cid)
        if not lay:
            c = (None, None, None)
        else:
            fmt = self.E + ''.join(self.id_char if t == 2 else TCHAR[t]
                                   for _, t, _ in lay)
            st = struct.Struct(fmt)
            refs = [i for i, (_, t, _) in enumerate(lay) if t == 2]
            c = (st, refs, self.special.get(cid))
        self._icache[cid] = c
        return c

    def scan(self, frontier, special=False):
        """遍历全部 heap 段。frontier: 命中引用值集合 → {target: [(holder_oid, holder_cid, holder_bytes), ...≤8]}。
        special=True 时顺带读 Bitmap/Activity/Fragment/Thread/String 字段。"""
        mv = self.mv
        u = struct.unpack_from
        I = self.I.unpack_from
        E = self.E
        ids = self.idsize
        hits = {}
        if special:
            self.bitmaps = []
            self.act_info = {}
            self.frag_info = {}
            self.thread_count = 0
            self.thread_name_sids = []
            self._sv_str = array(self.id_char)
            self._sv_val = array(self.id_char)
        for s, e in self.segs:
            p = s
            while p < e:
                tag = mv[p]
                p += 1
                if tag == S_INST:
                    oid = I(mv, p)[0]
                    cid = I(mv, p + 4 + ids)[0]
                    nb, = u(E + 'I', mv, p + 4 + 2 * ids)
                    d = p + 8 + 2 * ids
                    st, refs, rd = self._inst_cache(cid)
                    if st is not None:
                        vals = st.unpack_from(mv, d)
                        if frontier and refs:
                            for k in refs:
                                v = vals[k]
                                if v and v in frontier:
                                    hh = hits.get(v)
                                    if hh is None:
                                        hits[v] = [(oid, cid, nb)]
                                    elif len(hh) < 8:
                                        hh.append((oid, cid, nb))
                        if special and rd:
                            self._on_special(rd, vals, oid, cid)
                    p = d + nb
                elif tag == S_OBJARR:
                    n, = u(E + 'I', mv, p + 4 + ids)
                    acid = I(mv, p + 8 + ids)[0]
                    d = p + 8 + 2 * ids
                    if frontier and n:
                        st = self._oacache.get(n)
                        if st is None:
                            st = self._oacache[n] = struct.Struct(
                                f'{self.E}{n}' + self.id_char)
                        hh = None
                        for v in st.unpack_from(mv, d):
                            if v and v in frontier:
                                if hh is None:
                                    hh = hits.get(v)
                                    if hh is None:
                                        hh = hits[v] = []
                                if len(hh) < 8:
                                    hh.append((oid, acid, n * ids))
                    p = d + n * ids
                elif tag == S_PRIMARR:
                    n, = u(E + 'I', mv, p + 4 + ids)
                    p += 9 + ids + n * TSIZE[mv[p + 8 + ids]]
                elif tag == S_CLASS:
                    p = self._walk_class(mv, p, False)
                elif tag == S_PRIMARR_NODATA:
                    pass
                elif tag in ROOT_EXTRA:
                    p += ids + ROOT_EXTRA[tag](ids)
                else:
                    raise ValueError(f'未知 heap 子 tag 0x{tag:02x} @ 文件偏移 0x{p - 1:x}')
        return hits

    # ---------- 引用链(逐轮 BFS, 每轮一次全堆扫描) ----------

    def _prio(self, cid):
        if cid in self.act_cids:
            return 5
        if cid in self.frag_cids:
            return 4
        if self.cname(cid).startswith('com.mytvb.'):
            return 3
        if cid in self.view_cids:
            return 2
        return 1

    def trace(self, targets, hits1, max_hops=6):
        """targets: [(oid, kind)] kind: 'arr'|'bm'。
        返回 (chains{oid:[类名...]}, owners{oid:类名|None}, stopped{oid:True})。
        数组链遇 com.mytvb.*/Activity/Fragment/View 即停; Bitmap 链遇 com.mytvb.* 即停记 owner。"""
        chains, owners, nodes, kinds = {}, {}, {}, {}
        stopped = set()
        for oid, kind in targets:
            chains[oid] = []
            nodes[oid] = oid
            kinds[oid] = kind
            if kind == 'bm':
                owners[oid] = None
        visited = set()
        frontier = set(nodes)
        hits = hits1
        for hop in range(max_hops):
            if not nodes:
                break
            if hop > 0:
                hits = self.scan(frontier)
            nxt = set()
            fin = []
            for t, node in nodes.items():
                cands = hits.get(node)
                if not cands:
                    fin.append(t)
                    continue
                pick = max(cands, key=lambda ev: self._prio(ev[1]))
                cn = self.cpname(pick[1])
                chains[t].append(cn)
                if kinds[t] == 'bm':
                    if self.cname(pick[1]).startswith('com.mytvb.'):
                        owners[t] = cn
                        stopped.add(t)
                        fin.append(t)
                        continue
                elif (self.cname(pick[1]).startswith('com.mytvb.')
                        or pick[1] in self.act_cids or pick[1] in self.frag_cids
                        or pick[1] in self.view_cids):
                    stopped.add(t)
                    fin.append(t)
                    continue
                if pick[0] in visited:
                    chains[t].append('↺环')
                    fin.append(t)
                    continue
                visited.add(pick[0])
                nodes[t] = pick[0]
                nxt.add(pick[0])
            for t in fin:
                nodes.pop(t, None)
            frontier = nxt
        for t in nodes:
            chains[t].append(f'…(>{max_hops} 跳未止)')
        return chains, owners, stopped

    # ---------- primitive array 查询与读取 ----------

    def pa_lookup(self, oid):
        i = bisect.bisect_left(self._pa_ids_sorted, oid)
        if i < len(self._pa_ids_sorted) and self._pa_ids_sorted[i] == oid:
            return self.pa_rows[i]
        return None

    def pa_bytes_of(self, oid):
        r = self.pa_lookup(oid)
        return r[1] if r else 0

    def read_pa(self, row, maxlen=None):
        _, _, t, n, off = row
        want = n * TSIZE[t] if maxlen is None else min(n * TSIZE[t], maxlen)
        self.fh.seek(off)
        return t, n, self.fh.read(want)

    def decode_string_obj(self, sid):
        """String 对象 id → 文本(经其 value char[]/byte[]); 失败返回 None。"""
        if self._sv_index is None:
            pairs = sorted(zip(self._sv_str, self._sv_val))
            self._sv_index = ([a for a, _ in pairs], [b for _, b in pairs])
        ids, vals = self._sv_index
        i = bisect.bisect_left(ids, sid)
        if i >= len(ids) or ids[i] != sid:
            return None
        row = self.pa_lookup(vals[i])
        if row is None:
            return None
        t, n, raw = self.read_pa(row)
        try:
            if t == 5:
                enc = 'utf-16-be' if self.E == '>' else 'utf-16-le'
                return raw.decode(enc, 'replace')
            if t == 8:
                try:
                    return raw.decode('utf-8')
                except UnicodeDecodeError:
                    return raw.decode('latin-1')
        except Exception:
            return None
        return None


# ---------------- 报告 ----------------

def run_analysis(path, top_n, bm_n, arr_n):
    h = Hprof(path)
    h.pass1()
    h.subclass_first = h.detect_field_order()
    h.prepare_special()
    facts = {'idsize': h.idsize, 'version': h.version, 'size': h.size,
             'n_cls': len(h.cls), 'n_inst': sum(v[0] for v in h.inst.values()),
             'n_pa': len(h.pa_rows)}
    # --- 1. 类直方图 ---
    hist = []
    for cid, (c, b) in h.inst.items():
        hist.append((h.cpname(cid), c, b))
    for acid, (c, b) in h.objarr.items():
        hist.append((h.cpname(acid), c, b))
    pa_agg = {}
    for _, b, t, _, _ in h.pa_rows:
        e = pa_agg.get(t)
        if e is None:
            pa_agg[t] = [1, b]
        else:
            e[0] += 1
            e[1] += b
    for t, (c, b) in pa_agg.items():
        hist.append((PRIM_ARR_NAME[t], c, b))
    hist.sort(key=lambda x: -x[2])
    facts['hist'] = hist
    buckets = defaultdict(lambda: [0, 0, 0])   # bucket -> [类种数, 实例数, 字节]
    for nm, c, b in hist:
        e = buckets[bucket_of(nm)]
        e[0] += 1
        e[1] += c
        e[2] += b
    blist = sorted(buckets.items(), key=lambda kv: -kv[1][2])
    facts['buckets'] = blist
    # --- 2. 基础类型大数组(每类型前 N) ---
    by_type = defaultdict(list)
    for row in h.pa_rows:
        if row[2] in PRIM_TYPES:
            by_type[row[2]].append(row)
    tops = {}
    for t in PRIM_TYPES:
        tops[t] = heapq.nlargest(arr_n, by_type.get(t, ()), key=lambda r: r[1])
    big_ids = [r[0] for rows in tops.values() for r in rows]
    # --- pass2 第一轮: special 字段读取 + 大数组引用者 ---
    hits1 = h.scan(set(big_ids), special=True)
    # --- Bitmap 目标(第一轮扫描的产物) ---
    bm_ids = [b[0] for b in h.bitmaps]
    hits_bm = h.scan(set(bm_ids)) if bm_ids else {}
    hits0 = dict(hits1)
    hits0.update(hits_bm)          # big_ids 与 bm_ids 无重叠
    bm_holders = {oid: hits_bm.get(oid, []) for oid in bm_ids}
    # --- 引用链 ---
    targets = [(oid, 'arr') for oid in big_ids] + [(oid, 'bm') for oid in bm_ids]
    chains, owners, stopped = h.trace(targets, hits0)
    facts['path'] = path
    facts['tops'] = tops
    facts['chains'] = chains
    facts['owners'] = owners
    facts['stopped'] = stopped
    facts['bm_holders'] = bm_holders
    facts['bitmaps'] = h.bitmaps
    facts['act_info'] = h.act_info
    facts['frag_info'] = h.frag_info
    # --- 3. Bitmap 统计 ---
    px_total = 0
    for oid, cid, w, hgt, al in h.bitmaps:
        px_total += al if al >= 0 else w * hgt * 4
    facts['bm_px_total'] = px_total
    holder_agg = defaultdict(lambda: [0, 0])   # cid -> [count, bytes]
    for oid in bm_ids:
        for _, hc, hb in bm_holders.get(oid, ()):
            e = holder_agg[hc]
            e[0] += 1
            e[1] += hb
    facts['bm_holder_agg'] = sorted(
        ((h.cpname(c), n, b) for c, (n, b) in holder_agg.items()), key=lambda x: -x[1])
    owner_agg = defaultdict(lambda: [0, 0])
    bm_px = {}
    for oid, cid, w, hgt, al in h.bitmaps:
        px = al if al >= 0 else w * hgt * 4
        bm_px[oid] = px
        own = owners.get(oid) or '<未定位>'
        e = owner_agg[own]
        e[0] += 1
        e[1] += px
    facts['bm_owner_agg'] = sorted(owner_agg.items(), key=lambda kv: -kv[1][1])
    facts['bm_px_map'] = bm_px
    # --- 4. 泄漏嫌疑 ---
    named = {}
    for nm in INTEREST_NAMED:
        cid = next((c for c, e in h.cls.items() if e[3] == nm), None)
        named[nm] = h.inst.get(cid, [0, 0])[0] if cid else 0
    facts['named'] = named
    facts['thread_count'] = h.thread_count
    tnames = []
    for sid in h.thread_name_sids:
        if sid:
            nm = h.decode_string_obj(sid)
            if nm:
                tnames.append(nm)
    tc = defaultdict(int)
    for nm in tnames:
        tc[nm] += 1
    facts['thread_names'] = sorted(tc.items(), key=lambda kv: (-kv[1], kv[0]))
    # --- 5. String ---
    str_cid = next((c for c, e in h.cls.items() if e[3] == 'java.lang.String'), None)
    scnt = h.inst.get(str_cid, [0, 0])[0] if str_cid else 0
    sbytes = sum(h.pa_bytes_of(v) for v in h._sv_val)
    facts['str_count'] = scnt
    facts['str_bytes'] = sbytes
    facts['h'] = h
    return facts


def render(facts, top_n, bm_n, arr_n, full, out_path):
    h = facts['h']
    L = []
    add = L.append
    add(f'# HPROF 堆分析 — {os.path.basename(facts["path"])}')
    add(f'文件: {fmt_b(facts["size"])} | {facts["version"]} | id {facts["idsize"]}B | '
        f'类 {facts["n_cls"]:,} | 实例 {facts["n_inst"]:,} | 基础数组 {facts["n_pa"]:,}')
    lim = lambda n: n if full else min(n, 20)

    # 1 类直方图
    add('## 1. 类直方图(按 shallow 字节降序, top {})'.format(top_n))
    rows = [[i + 1, nm, f'{c:,}', fmt_b(b)]
            for i, (nm, c, b) in enumerate(facts['hist'][:top_n])]
    add('| # | 类 | 实例数 | shallow |')
    add('|---|---|---|---|')
    for r in rows[:lim(len(rows))]:
        add('| ' + ' | '.join(str(x) for x in r) + ' |')
    if not full and len(rows) > 20:
        add(f'…(其余 {len(rows) - 20} 行见报告文件)')
    add('### 包/前缀聚合(top 40)')
    rows = [[i + 1, k, f'{v[0]:,}', f'{v[1]:,}', fmt_b(v[2])]
            for i, (k, v) in enumerate(facts['buckets'][:40])]
    add('| # | 前缀 | 类种数 | 实例数 | shallow |')
    add('|---|---|---|---|---|')
    for r in rows[:lim(len(rows))]:
        add('| ' + ' | '.join(str(x) for x in r) + ' |')
    if not full and len(rows) > 20:
        add(f'…(其余 {len(rows) - 20} 行见报告文件)')

    # 2 基础类型大数组
    add(f'## 2. 基础类型大数组(每类型前 {arr_n}; 引用链向上≤6 跳, 遇 com.mytvb.*/Activity/Fragment/View 即停)')
    for t in PRIM_TYPES:
        rows = []
        for r in facts['tops'][t]:
            oid, b, _, n, _ = r
            ch = facts['chains'].get(oid) or []
            tail = ' [stop]' if oid in facts.get('stopped', ()) else ''
            chain_txt = (' ← '.join(ch) + tail) if ch else '(无引用者)'
            rows.append([fmt_b(b), f'{n:,}', f'0x{oid:x}', chain_txt])
        if not rows:
            continue
        add(f'### {PRIM_ARR_NAME[t]}')
        add('| 字节 | 元素 | 对象 id | 引用链(← = 被谁引用) |')
        add('|---|---|---|---|')
        for r in rows[:lim(len(rows))]:
            add('| ' + ' | '.join(str(x) for x in r) + ' |')
        if not full and len(rows) > 10:
            add(f'…(其余 {len(rows) - 10} 行见报告文件)')

    # 3 Bitmap
    add('## 3. Bitmap 专题')
    add(f'- 实例数: {len(facts["bitmaps"]):,} | 像素字节合计: {fmt_b(facts["bm_px_total"])}')
    add('### 直接引用者类(top 20)')
    add('| 类 | 引用 Bitmap 数 | 引用者 shallow 合计 |')
    add('|---|---|---|')
    for nm, n, b in facts['bm_holder_agg'][:lim(20)]:
        add(f'| {nm} | {n} | {fmt_b(b)} |')
    add('### owner 聚合(沿引用链向上第一个 com.mytvb.*)')
    add('| owner | Bitmap 数 | 像素字节 |')
    add('|---|---|---|')
    for nm, e in facts['bm_owner_agg'][:lim(20)]:
        add(f'| {nm} | {e[0]} | {fmt_b(e[1])} |')
    add(f'### 前 {bm_n} 大 Bitmap')
    big = sorted(facts['bitmaps'], key=lambda b: -facts['bm_px_map'].get(b[0], 0))[:bm_n]
    add('| 对象 id | 类 | 尺寸 | 像素字节 | 引用链 |')
    add('|---|---|---|---|---|')
    for oid, cid, w, hgt, al in big[:lim(len(big))]:
        src = f'{al:,}(mAllocationByteCount)' if al >= 0 else f'{w}x{hgt}x4'
        ch = facts['chains'].get(oid) or []
        tail = ' [stop]' if oid in facts.get('stopped', ()) else ''
        add(f'| 0x{oid:x} | {h.cpname(cid)} | {w}x{hgt} | {fmt_b(facts["bm_px_map"].get(oid, 0))} '
            f'({src}) | {" ← ".join(ch) + tail if ch else "(无引用者)"} |')

    # 4 泄漏嫌疑
    add('## 4. 泄漏嫌疑')
    add('### Activity 子类')
    if facts['act_info']:
        add('| 类 | 实例数 | mDestroyed=true(已销毁) | mDestroyed=false |')
        add('|---|---|---|---|')
        for cid, (tot, tr, fl) in sorted(facts['act_info'].items(), key=lambda kv: -kv[1][0]):
            add(f'| {h.cpname(cid)} | {tot} | {tr} | {fl} |')
    else:
        add('(无 Activity 实例)')
    add('### Fragment 子类')
    if facts['frag_info']:
        add('| 类 | 实例数 | mHost=0(未附着) |')
        add('|---|---|---|')
        for cid, (tot, hn) in sorted(facts['frag_info'].items(), key=lambda kv: -kv[1][0]):
            add(f'| {h.cpname(cid)} | {tot} | {hn} |')
    else:
        add('(无 Fragment 实例)')
    add('### 组件/播放器实例数')
    add('| 类 | 实例数 |')
    add('|---|---|')
    for nm in INTEREST_NAMED:
        add(f'| {nm} | {facts["named"][nm]} |')
    add(f'### 存活 java.lang.Thread: {facts["thread_count"]} 个; 前 20 个线程名')
    add('| 线程名 | 数量 |')
    add('|---|---|')
    for nm, c in facts['thread_names'][:20]:
        add(f'| {nm} | {c} |')

    # 5 String
    add('## 5. String')
    add(f'- java.lang.String 实例数: {facts["str_count"]:,} | '
        f'关联 char[]/byte[] 总字节: {fmt_b(facts["str_bytes"])}')
    if out_path:
        add(f'\n(完整报告: {out_path})')
    return '\n'.join(L) + '\n'


# ---------------- 自测: 手写最小合法 hprof ----------------

def _build_test_hprof(path, idsize=8, with_alloc_field=True, endian='>'):
    """构造最小合法 hprof。默认大端(标准 HPROF / Android dump 的真实形态)。"""
    import struct as S
    P = S.pack
    E = endian
    IC = 'Q' if idsize == 8 else 'I'

    def i(v):
        return P(E + IC, v)

    out = bytearray()
    out += b'JAVA PROFILE 1.0.3\x00'
    out += P(E + 'III', idsize, 0, 0)

    sid = 0x10
    sids = {}

    def addstr(s):
        nonlocal sid
        sid += 1
        b = s.encode()
        sids[s] = sid
        out.extend(P(E + 'BII', 0x01, 0, idsize + len(b)))
        out.extend(i(sid))
        out.extend(b)
        return sid

    cids = {}
    cidv = 0x100

    def addclass(name, super_cid, fields):
        nonlocal cidv
        cidv += 1
        cids[name] = cidv
        nid = addstr(name)
        out.extend(P(E + 'BII', 0x02, 0, 8 + 2 * idsize))
        out.extend(P(E + 'I', 1))
        out.extend(i(cidv))
        out.extend(P(E + 'I', 0))
        out.extend(i(nid))
        body = i(cidv) + P(E + 'I', 0) + i(super_cid) + i(0) * 5 + P(E + 'IH', 16, 0)
        body += P(E + 'H', 0)
        body += P(E + 'H', len(fields))
        for fname, t in fields:
            body += i(addstr(fname)) + P(E + 'B', t)
        sub = bytes([0x20]) + body
        out.extend(P(E + 'BII', 0x1C, 0, len(sub)))
        out.extend(sub)
        return cidv

    heap = bytearray()

    def inst(oid, cid, data):
        heap.extend(bytes([0x21]))
        heap.extend(i(oid))
        heap.extend(P(E + 'I', 0))
        heap.extend(i(cid))
        heap.extend(P(E + 'I', len(data)))
        heap.extend(data)

    def parr(oid, et, raw):
        heap.extend(bytes([0x23]))
        heap.extend(i(oid))
        heap.extend(P(E + 'I', 0))
        heap.extend(P(E + 'I', len(raw) // TSIZE[et]))
        heap.extend(P(E + 'B', et))
        heap.extend(raw)

    def oarr(oid, acid, elems):
        heap.extend(bytes([0x22]))
        heap.extend(i(oid))
        heap.extend(P(E + 'I', 0))
        heap.extend(P(E + 'I', len(elems)))
        heap.extend(i(acid))
        for e in elems:
            heap.extend(i(e))

    addclass('java.lang.String', 0, [('value', 2), ('coder', 8)])
    addclass('java.lang.Thread', 0, [('name', 2)])
    bf = [('mWidth', 10), ('mHeight', 10)]
    if with_alloc_field:
        bf.append(('mAllocationByteCount', 10))
    addclass('android.graphics.Bitmap', 0, bf)
    addclass('android.app.Activity', 0, [])
    addclass('com.mytvb.ui.MainActivity', cids['android.app.Activity'],
             [('mDestroyed', 4), ('title', 2)])
    addclass('androidx.fragment.app.Fragment', 0, [('mHost', 2)])
    addclass('com.mytvb.ui.MyFragment', cids['androidx.fragment.app.Fragment'],
             [('mTag', 2)])
    addclass('android.view.View', 0, [])
    addclass('com.mytvb.ui.IconView', cids['android.view.View'], [('icon', 2)])
    addclass('com.mytvb.data.Cache', 0, [('data', 2), ('next', 2)])
    addclass('com.example.lib.Pool', 0, [('buf', 2)])
    addclass('com.mytvb.data.Item', 0, [('name', 2)])
    addclass('[Lcom.mytvb.data.Item;', 0, [])
    addclass('android.webkit.WebView', 0, [])

    # byte[] 1000B ← Cache(com.mytvb, 停) ← MainActivity(存活)
    heap.extend(bytes([0xFF]) + i(0x2001))          # 一个 root
    inst(0x2001, cids['com.mytvb.ui.MainActivity'], P(E + 'B', 0) + i(0x3001))
    inst(0x2002, cids['com.mytvb.ui.MainActivity'], P(E + 'B', 1) + i(0))
    parr(0x4001, 8, b'a' * 1000)
    # int[] 800B ← Pool(非 mytvb, 继续上溯) ← Cache(停)  → 多跳链
    parr(0x4005, 10, P(E + '200i', *range(200)))
    inst(0x6002, cids['com.example.lib.Pool'], i(0x4005))
    inst(0x3001, cids['com.mytvb.data.Cache'], i(0x4001) + i(0x6002))
    # String 'main' ← Thread
    enc16 = 'utf-16-be' if E == '>' else 'utf-16-le'
    parr(0x4002, 5, 'main'.encode(enc16))
    inst(0x5001, cids['java.lang.String'], i(0x4002) + P(E + 'b', 0))
    inst(0x6001, cids['java.lang.Thread'], i(0x5001))
    # Bitmap ×2
    if with_alloc_field:
        inst(0x7001, cids['android.graphics.Bitmap'], P(E + 'iii', 100, 50, 20000))
        inst(0x7002, cids['android.graphics.Bitmap'], P(E + 'iii', 64, 32, 8192))
    else:
        inst(0x7001, cids['android.graphics.Bitmap'], P(E + 'ii', 100, 50))
        inst(0x7002, cids['android.graphics.Bitmap'], P(E + 'ii', 64, 32))
    # IconView → Bitmap 0x7001 (owner = com.mytvb.ui.IconView)
    inst(0xB001, cids['com.mytvb.ui.IconView'], i(0x7001))
    # int[] / long[] 小数组
    parr(0x4003, 10, P(E + '10i', *range(10)))
    parr(0x4004, 11, P(E + '5q', 1, 2, 3, 4, 5))
    # Item + 对象数组
    inst(0x8001, cids['com.mytvb.data.Item'], i(0))
    oarr(0x9001, cids['[Lcom.mytvb.data.Item;'], [0x8001, 0])
    # Fragment 未附着
    inst(0xA001, cids['com.mytvb.ui.MyFragment'], i(0) + i(0))
    # WebView 一个, 验证计数
    inst(0xC001, cids['android.webkit.WebView'], b'')

    out.extend(P(E + 'BII', 0x1C, 0, len(heap)))
    out.extend(heap)
    out.extend(P(E + 'BII', 0x2C, 0, 0))
    with open(path, 'wb') as fh:
        fh.write(bytes(out))
    return cids


def selftest(outdir):
    os.makedirs(outdir, exist_ok=True)
    ok = True

    def check(label, got, want):
        nonlocal ok
        if got != want:
            ok = False
            print(f'FAIL {label}: got={got!r} want={want!r}')

    # 场景 1: idsize=8 大端(标准 HPROF 形态), 有 mAllocationByteCount
    p1 = os.path.join(outdir, 't1.std.hprof')
    cids = _build_test_hprof(p1, 8, True, '>')
    facts = run_analysis(p1, 60, 40, 30)
    hist = {nm: (c, b) for nm, c, b in facts['hist']}
    check('MainActivity 计数', hist.get('com.mytvb.ui.MainActivity', (0, 0))[0], 2)
    check('Item[] 计数', hist.get('com.mytvb.data.Item[]', (0, 0)), (1, 16))
    check('byte[] top1', facts['tops'][8][0][1], 1000)
    check('int[] top1', facts['tops'][10][0][1], 800)
    check('int[] top2', facts['tops'][10][1][1], 40)
    check('long[] top1', facts['tops'][11][0][1], 40)
    check('byte[] 引用链(1 跳停)', facts['chains'].get(0x4001), ['com.mytvb.data.Cache'])
    check('int[] 引用链(2 跳停)', facts['chains'].get(0x4005),
          ['com.example.lib.Pool', 'com.mytvb.data.Cache'])
    check('Bitmap 像素合计', facts['bm_px_total'], 28192)
    check('Bitmap owner', facts['owners'].get(0x7001), 'com.mytvb.ui.IconView')
    check('Activity 统计', facts['act_info'].get(cids['com.mytvb.ui.MainActivity']), [2, 1, 1])
    check('Fragment 统计', facts['frag_info'].get(cids['com.mytvb.ui.MyFragment']), [1, 1])
    check('WebView 计数', facts['named']['android.webkit.WebView'], 1)
    check('Thread 数', facts['thread_count'], 1)
    check('Thread 名', facts['thread_names'], [('main', 1)])
    check('String 计数', facts['str_count'], 1)
    check('String 关联字节', facts['str_bytes'], 8)   # char[] 4 元素 ×2
    # 场景 2: idsize=4 大端, 无 mAllocationByteCount → 走 mWidth*mHeight*4
    p2 = os.path.join(outdir, 't2.std.hprof')
    _build_test_hprof(p2, 4, False, '>')
    facts2 = run_analysis(p2, 60, 40, 30)
    check('fallback 像素合计', facts2['bm_px_total'], 28192)
    check('idsize4 byte[] top1', facts2['tops'][8][0][1], 1000)
    # 场景 3: idsize=4 小端(自测构造形态), 验证端序自适应
    p3 = os.path.join(outdir, 't3.std.hprof')
    _build_test_hprof(p3, 4, True, '<')
    facts3 = run_analysis(p3, 60, 40, 30)
    hist3 = {nm: (c, b) for nm, c, b in facts3['hist']}
    check('小端 MainActivity 计数', hist3.get('com.mytvb.ui.MainActivity', (0, 0))[0], 2)
    check('小端 byte[] top1', facts3['tops'][8][0][1], 1000)
    check('小端 Bitmap 像素合计', facts3['bm_px_total'], 28192)
    check('小端 Thread 名', facts3['thread_names'], [('main', 1)])
    md = render(facts, 60, 40, 30, True, None)
    if 'com.example.lib.Pool ← com.mytvb.data.Cache [stop]' not in md:
        ok = False
        print('FAIL 报告缺少引用链文本')
    facts['h'].close()
    facts2['h'].close()
    facts3['h'].close()
    for p in (p1, p2, p3):
        os.remove(p)
    if ok:
        print(f'PASS hprof_hist.py 自测 (目录: {outdir})')
        return 0
    return 1


def main(argv=None):
    try:
        sys.stdout.reconfigure(encoding='utf-8', errors='replace')
    except Exception:
        pass
    ap = argparse.ArgumentParser(description='标准 HPROF 直方图/Bitmap/泄漏分析')
    ap.add_argument('hprof', nargs='?', help='xxx.std.hprof 路径')
    ap.add_argument('--top', type=int, default=60, help='类直方图条数(默认 60)')
    ap.add_argument('--bitmaps', type=int, default=40, help='Bitmap 明细条数(默认 40)')
    ap.add_argument('--arrays', type=int, default=30, help='每类基础数组条数(默认 30)')
    ap.add_argument('--out', default=None, help='Markdown 报告路径(默认 <hprof>.hist.md)')
    ap.add_argument('--selftest', nargs='?', const='', default=None, metavar='DIR',
                    help='构造最小合法 hprof 并自测解析')
    a = ap.parse_args(argv)
    if a.selftest is not None:
        d = a.selftest or os.path.join(os.path.dirname(os.path.abspath(__file__)), 'selftest')
        return selftest(d)
    if not a.hprof:
        ap.error('需要 hprof 路径或 --selftest')
    if not os.path.isfile(a.hprof):
        print(f'ERROR: 文件不存在: {a.hprof}', file=sys.stderr)
        return 2
    out = a.out or (a.hprof + '.hist.md')
    facts = run_analysis(a.hprof, a.top, a.bitmaps, a.arrays)
    facts['path'] = a.hprof
    brief = render(facts, a.top, a.bitmaps, a.arrays, False, out)
    full = render(facts, a.top, a.bitmaps, a.arrays, True, out)
    print(brief, end='')
    with open(out, 'w', encoding='utf-8') as fh:
        fh.write(full)
    print(f'[written] {out}', file=sys.stderr)
    facts['h'].close()
    return 0


if __name__ == '__main__':
    sys.exit(main())
