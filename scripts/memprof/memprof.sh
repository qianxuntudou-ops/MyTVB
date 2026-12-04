#!/bin/bash
# ============================================================================
# memprof.sh — MuMu 模拟器 App 内存巡检脚本（Git Bash 专用）
#
# 用法: bash memprof.sh <子命令> [参数...]
#   start <pkg> [gap=15]  开始一轮巡检：建轮次目录/写 $OUT/current、清理上一轮
#                         残留(按 pid 文件 kill、删旧 logcat.txt)、push 设备端脚本，
#                         后台启动采样(每 gap 秒 dumpsys meminfo -s 追加 samples.log)
#                         与 logcat -v threadtime(先 logcat -c)；pid 写设备端
#                         sampler.pid / logcat.pid；打印轮次目录、两个 pid、pidof
#   cp <label> [--nogc]   检查点：记录前台 Activity；默认先快照 GC 前 PSS(-s 的
#                         主进程 TOTAL)，GC 三优先级：加了 --nogc 直接跳过(gc=no)；
#                         包 debuggable 时 run-as kill -10(gc 列记 yes，含义为
#                         run-as 触发)；包非 debuggable 但 adb 为 root(uid=0)时
#                         shell 直接 kill -10(gc 列记 root)；非 debuggable 且非
#                         root 则跳过并打印一行提示(gc 列仍为 no)。GC 后等 3 秒；
#                         meminfo 全文存 cp_NN_<label>.txt，解析追加
#                         checkpoints.csv(表头仅首次写)并打印该行
#   k <KEYCODE> [count=1] [gap_ms=300]
#                         input keyevent 连发，间隔不低于 280ms；KEYCODE 可为数字
#                         或名字(如 DPAD_DOWN)
#   wait <秒>             睡眠，单次上限 180
#   top                   打印 topResumedActivity 行与 pidof <pkg>
#   shot <name>           exec-out screencap -p 存 $RUN/<name>.png，打印路径
#   dump <label>          非 debuggable 且非 root 的包直接报错退出(release 包拒绝
#                         dumpheap，轮询只会空等到超时)；否则 am dumpheap 到设备端，
#                         轮询文件连续 3 次(间隔 3s)不变且 >1MB(上限 180s)后 pull
#                         为 $RUN/<label>.hprof，hprof-conv 转 $RUN/<label>.std.hprof，
#                         删设备端文件，打印两个大小
#   trim <LEVEL>          am send-trim-memory <pkg> <LEVEL>
#   stop                  停采样/logcat(先删 sampler.pid 让循环自然结束再 kill 兜底)，
#                         拉回 samples.log/logcat.txt 并删设备端日志；samples.log
#                         解析成 samples.csv；最后打印 checkpoints.csv 全文与
#                         采样统计(样本数、total_pss 最小/最大/首/末)
#
# 目录约定：
#   本地 OUT=C:/Users/yangyi/AppData/Local/Temp/memprof
#     轮次目录 $OUT/<pkg>-<YYYYmmdd-HHMMSS>/ ；$OUT/current 内容为 RUN= / PKG=
#   设备端 /data/local/tmp/memprof/：采样与辅助脚本、samples.log、logcat.txt、
#     sampler.pid、logcat.pid、临时 hprof
#
# 说明：
#   - adb/hprof-conv 取自 SDK platform-tools；设备 127.0.0.1:16384 (MuMu, Android 15)
#   - MSYS_NO_PATHCONV=1 防止 Git Bash 把 /data/... 参数转成 Windows 路径
#   - 传给设备 shell 的复杂逻辑一律生成为脚本 push 后执行，避免多层引号转义
#   - meminfo 解析兼容两种 TOTAL 行：旧式 "TOTAL:" 与本机 "TOTAL PSS:"
# ============================================================================

export MSYS_NO_PATHCONV=1
export MSYS2_ARG_CONV_EXCL='*'

ADB="C:/Users/yangyi/AppData/Local/Android/Sdk/platform-tools/adb.exe"
HPROF_CONV="C:/Users/yangyi/AppData/Local/Android/Sdk/platform-tools/hprof-conv.exe"
SER="127.0.0.1:16384"
OUT="C:/Users/yangyi/AppData/Local/Temp/memprof"
DEV="/data/local/tmp/memprof"
MAX_WAIT=180

die() { echo "ERROR: $*" >&2; exit 1; }
shx() { "$ADB" -s "$SER" shell "$@"; }                       # adb shell（保留退出码）
nosr() { tr -d '\r'; }                                        # 去 adb 输出可能的 \r
safe() { printf '%s' "$1" | tr -c 'A-Za-z0-9._-' '_' | cut -c1-64; }

ensure_device() {
  [ -x "$ADB" ] || die "adb 不存在: $ADB"
  "$ADB" -s "$SER" get-state >/dev/null 2>&1 || "$ADB" connect "$SER" >/dev/null 2>&1
  "$ADB" -s "$SER" get-state 2>/dev/null | grep -q '^device' || die "设备 $SER 不可用(未连接)"
}

need_current() {
  [ -f "$OUT/current" ] || die "$OUT/current 不存在，请先执行 start <pkg>"
  RUN=""; PKG=""
  eval "$(grep -E '^(RUN|PKG)=' "$OUT/current")"
  [ -n "$RUN" ] && [ -d "$RUN" ] || die "current 中 RUN 无效: $RUN"
  [ -n "$PKG" ] || die "current 中 PKG 无效"
}

# 生成脚本到 $OUT/.gen.<name>.sh 并 push 为 $DEV/<name>.sh（内容从 stdin 读）
gen_push() {
  local name="$1" tmp="$OUT/.gen.$1.sh"
  mkdir -p "$OUT"
  cat > "$tmp" || die "写 $tmp 失败"
  "$ADB" -s "$SER" push "$tmp" "$DEV/$name.sh" >/dev/null 2>&1 || die "push $DEV/$name.sh 失败"
}

top_line() { shx dumpsys activity activities 2>/dev/null | grep -m1 'topResumedActivity=' | nosr; }
get_top()  { top_line | grep -o 'u0 [^ }]*\/[^ }]*' | head -n1; }

# dumpsys meminfo -s，遇到瞬时 IOException Timeout 自动重试(最多 3 次)
meminfo_s_retry() {
  local i out=""
  for i in 1 2 3; do
    out=$(shx dumpsys meminfo -s "$PKG" 2>&1)
    printf '%s\n' "$out" | grep -q 'MEMINFO in pid' && { printf '%s\n' "$out"; return 0; }
    sleep 2
  done
  printf '%s\n' "$out"
}

# 解析 dumpsys meminfo（全文或 -s 均可），stdin 输入，$1=pkg
# 输出一行 14 个数（空格分隔）：主进程 total/java/native/code/stack/graphics/
# private_other/system + 所有进程 TOTAL 之和 + views/viewrootimpl/appcontexts/
# activities/webviews；找不到的字段记 0
parse_meminfo() {
  awk -v PKG="$1" '
    function labelval(line, lab,   pos, abs, rest, a) {
      abs = 0
      while ((pos = index(substr(line, abs+1), lab)) > 0) {
        abs = abs + pos
        if (abs == 1 || substr(line, abs-1, 1) == " ") {   # 需行首或空格边界
          rest = substr(line, abs + length(lab))
          sub(/^[ \t]+/, "", rest)
          if (rest ~ /^[0-9]/) { split(rest, a, " "); return a[1] }
          return ""
        }
        abs = abs + length(lab) - 1
      }
      return ""
    }
    function sectval(line, lab,   v) { v = labelval(line, lab); return v + 0 }
    function flushsec() {
      if (nsec == 1) { f_tot=cur_tot; f_java=cur_java; f_nat=cur_nat; f_code=cur_code
        f_stack=cur_stack; f_gfx=cur_gfx; f_po=cur_po; f_sys=cur_sys
        f_views=cur_views; f_vri=cur_vri; f_ctx=cur_ctx; f_act=cur_act; f_wv=cur_wv }
      if (cur_main) { m_tot=cur_tot; m_java=cur_java; m_nat=cur_nat; m_code=cur_code
        m_stack=cur_stack; m_gfx=cur_gfx; m_po=cur_po; m_sys=cur_sys
        m_views=cur_views; m_vri=cur_vri; m_ctx=cur_ctx; m_act=cur_act; m_wv=cur_wv }
    }
    { sub(/\r$/, "") }
    /^\*\* MEMINFO in pid/ {
      flushsec()
      i = index($0, "["); j = index($0, "]")
      cur_main = (substr($0, i+1, j-i-1) == PKG); nsec++
      cur_tot=""; cur_java=""; cur_nat=""; cur_code=""; cur_stack=""
      cur_gfx=""; cur_po=""; cur_sys=""
      cur_views=""; cur_vri=""; cur_ctx=""; cur_act=""; cur_wv=""
      next
    }
    {
      v = labelval($0, "TOTAL:")
      if (v == "") v = labelval($0, "TOTAL PSS:")
      if (v != "") { cur_tot = v + 0; alltot += cur_tot }
      if ((v = labelval($0, "Java Heap:"))     != "") cur_java = v + 0
      if ((v = labelval($0, "Native Heap:"))   != "") cur_nat  = v + 0
      if ((v = labelval($0, "Code:"))          != "") cur_code = v + 0
      if ((v = labelval($0, "Stack:"))         != "") cur_stack = v + 0
      if ((v = labelval($0, "Graphics:"))      != "") cur_gfx  = v + 0
      if ((v = labelval($0, "Private Other:")) != "") cur_po   = v + 0
      if ((v = labelval($0, "System:"))        != "") cur_sys  = v + 0
      if ((v = labelval($0, "Views:"))         != "") cur_views = v + 0
      if ((v = labelval($0, "ViewRootImpl:"))  != "") cur_vri   = v + 0
      if ((v = labelval($0, "AppContexts:"))   != "") cur_ctx   = v + 0
      if ((v = labelval($0, "Activities:"))    != "") cur_act   = v + 0
      if ((v = labelval($0, "WebViews:"))      != "") cur_wv    = v + 0
    }
    END {
      flushsec()
      if (m_tot == "") { m_tot=f_tot; m_java=f_java; m_nat=f_nat; m_code=f_code
        m_stack=f_stack; m_gfx=f_gfx; m_po=f_po; m_sys=f_sys
        m_views=f_views; m_vri=f_vri; m_ctx=f_ctx; m_act=f_act; m_wv=f_wv }
      print m_tot+0, m_java+0, m_nat+0, m_code+0, m_stack+0, m_gfx+0, m_po+0, m_sys+0, alltot+0, m_views+0, m_vri+0, m_ctx+0, m_act+0, m_wv+0
    }
  '
}

cmd_start() {
  ensure_device
  local pkg="${1:-}" gap="${2:-15}"
  [ -n "$pkg" ] || die "用法: start <pkg> [gap=15]"
  case "$gap" in ''|*[!0-9]*) die "gap 非法: $gap";; esac
  shx pm path "$pkg" 2>/dev/null | grep -q '^package:' || die "包未安装: $pkg"
  mkdir -p "$OUT"
  shx mkdir -p "$DEV" >/dev/null
  gen_push sampler <<'EOF_SAMPLER'
#!/system/bin/sh
PKG="$1"; DIR="$2"; GAP="${3:-15}"
echo $$ > "$DIR/sampler.pid"
while [ -f "$DIR/sampler.pid" ]; do
  echo "=== $(date +%H:%M:%S) pid=$(pidof "$PKG" | tr ' ' ',')" >> "$DIR/samples.log"
  dumpsys meminfo -s "$PKG" >> "$DIR/samples.log" 2>&1
  sleep "$GAP"
done
EOF_SAMPLER
  gen_push launcher <<'EOF_LAUNCHER'
#!/system/bin/sh
PKG="$1"; DIR="$2"; GAP="$3"
rm -f "$DIR/sampler.pid" "$DIR/logcat.pid"
nohup sh "$DIR/sampler.sh" "$PKG" "$DIR" "$GAP" </dev/null >/dev/null 2>&1 &
n=0
while [ ! -f "$DIR/sampler.pid" ] && [ "$n" -lt 25 ]; do sleep 0.2; n=$((n+1)); done
logcat -c 2>/dev/null
nohup logcat -v threadtime -f "$DIR/logcat.txt" </dev/null >/dev/null 2>&1 &
echo $! > "$DIR/logcat.pid"
sleep 0.5
echo "sampler_pid=$(cat "$DIR/sampler.pid" 2>/dev/null)"
echo "logcat_pid=$(cat "$DIR/logcat.pid" 2>/dev/null)"
EOF_LAUNCHER
  gen_push stopdev <<'EOF_STOPDEV'
#!/system/bin/sh
DIR="$1"; MODE="$2"
SP="$DIR/sampler.pid"; LP="$DIR/logcat.pid"
SPID=""; LPID=""
[ -f "$SP" ] && SPID=$(cat "$SP" 2>/dev/null)
[ -f "$LP" ] && LPID=$(cat "$LP" 2>/dev/null)
if [ "$MODE" = "stop" ]; then
  rm -f "$SP"
  sleep 2
  [ -n "$SPID" ] && kill "$SPID" 2>/dev/null
  [ -n "$LPID" ] && kill "$LPID" 2>/dev/null
  sleep 1
  rm -f "$LP"
else
  [ -n "$SPID" ] && kill "$SPID" 2>/dev/null
  [ -n "$LPID" ] && kill "$LPID" 2>/dev/null
  rm -f "$SP" "$LP" "$DIR/logcat.txt" "$DIR/samples.log" "$DIR"/*.hprof
fi
EOF_STOPDEV
  shx sh "$DEV/stopdev.sh" "$DEV" clean >/dev/null
  local run="$OUT/${pkg}-$(date +%Y%m%d-%H%M%S)"
  mkdir -p "$run"
  printf 'RUN=%s\nPKG=%s\n' "$run" "$pkg" > "$OUT/current"
  local out spid lpid
  out=$(shx sh "$DEV/launcher.sh" "$pkg" "$DEV" "$gap") || die "launcher 启动失败: $out"
  spid=$(printf '%s\n' "$out" | sed -n 's/^sampler_pid=//p' | nosr)
  lpid=$(printf '%s\n' "$out" | sed -n 's/^logcat_pid=//p' | nosr)
  [ -n "$spid" ] || die "sampler pid 缺失: $out"
  [ -n "$lpid" ] || die "logcat pid 缺失: $out"
  echo "轮次目录:    $run"
  echo "sampler pid: $spid"
  echo "logcat pid:  $lpid"
  echo "pidof $pkg: $(shx pidof "$pkg" 2>/dev/null | nosr)"
}

cmd_cp() {
  need_current; ensure_device
  local nogc=0 label="" a out
  for a in "$@"; do
    if [ "$a" = "--nogc" ]; then nogc=1; elif [ -z "$label" ]; then label="$a"; fi
  done
  [ -n "$label" ] || die "用法: cp <label> [--nogc]"
  label=$(safe "$label")
  local seq
  seq=$(grep -c -E '^[0-9]+,' "$RUN/checkpoints.csv" 2>/dev/null)
  seq=$(( ${seq:-0} + 1 ))
  local seq2; printf -v seq2 '%02d' "$seq"
  local pid; pid=$(shx pidof "$PKG" 2>/dev/null | awk '{print $1}' | nosr)
  [ -n "$pid" ] || die "进程未运行: $PKG"
  local top; top=$(get_top)
  local pregc="" gc=no
  if [ "$nogc" = 0 ]; then
    pregc=$(meminfo_s_retry | parse_meminfo "$PKG" | awk '{print $1}')
    if shx dumpsys package "$PKG" 2>/dev/null | grep -q DEBUGGABLE; then
      out=$(shx run-as "$PKG" kill -10 "$pid" 2>&1) || die "run-as kill -10 失败: $out"
      gc=yes
      sleep 3
    elif shx id 2>/dev/null | grep -q '^uid=0'; then
      out=$(shx kill -10 "$pid" 2>&1) || die "root kill -10 失败: $out"
      gc=root
      sleep 3
    else
      echo "提示: 非 debuggable 且非 root，未做 GC" >&2
    fi
  fi
  local cpfile="$RUN/cp_${seq2}_${label}.txt"
  out=$(shx dumpsys meminfo "$PKG" 2>&1)
  printf '%s\n' "$out" > "$cpfile"
  grep -q 'MEMINFO in pid' "$cpfile" || echo "WARN: $cpfile 无 MEMINFO 数据: $(head -c 200 "$cpfile")" >&2
  read -r mtot java nat code stack gfx po sys alltot views vri ctx act wv \
    <<< "$(parse_meminfo "$PKG" < "$cpfile")"
  [ -f "$RUN/checkpoints.csv" ] || echo 'seq,label,time,top,gc,pregc_total_pss_kb,java_kb,native_kb,code_kb,stack_kb,graphics_kb,private_other_kb,system_kb,total_pss_kb,allproc_total_pss_kb,views,viewroots,appcontexts,activities,webviews' > "$RUN/checkpoints.csv"
  local row="${seq},${label},$(date +%H:%M:%S),${top},${gc},${pregc},${java},${nat},${code},${stack},${gfx},${po},${sys},${mtot},${alltot},${views},${vri},${ctx},${act},${wv}"
  printf '%s\n' "$row" >> "$RUN/checkpoints.csv"
  echo "$row"
}

cmd_k() {
  ensure_device
  local key="${1:-}" count="${2:-1}" gap="${3:-300}" i out
  [ -n "$key" ] || die "用法: k <KEYCODE> [count=1] [gap_ms=300]"
  case "$count" in ''|*[!0-9]*) die "count 非法: $count";; esac
  case "$gap" in ''|*[!0-9]*) die "gap_ms 非法: $gap";; esac
  [ "$count" -ge 1 ] || count=1
  [ "$gap" -lt 280 ] && gap=280
  for ((i=1; i<=count; i++)); do
    out=$(shx input keyevent "$key" 2>&1) || die "input keyevent $key 失败: $out"
    [ "$i" -lt "$count" ] && sleep "$(printf '%d.%03d' $((gap/1000)) $((gap%1000)))"
  done
  echo "已发送 ${count}x keyevent $key (间隔 ${gap}ms)"
}

cmd_wait() {
  local s="${1:-}"
  case "$s" in ''|*[!0-9]*) die "用法: wait <秒>(纯数字, 上限 180)";; esac
  if [ "$s" -gt "$MAX_WAIT" ]; then
    echo "wait 超过上限，按 ${MAX_WAIT}s 执行"
    s=$MAX_WAIT
  fi
  sleep "$s"
}

cmd_top() {
  need_current; ensure_device
  echo "topResumedActivity: $(top_line)"
  echo "pidof $PKG: $(shx pidof "$PKG" 2>/dev/null | nosr)"
}

cmd_shot() {
  need_current; ensure_device
  local name; name=$(safe "${1:-}")
  [ -n "$name" ] || die "用法: shot <name>"
  local f="$RUN/$name.png"
  "$ADB" -s "$SER" exec-out screencap -p > "$f" || die "screencap 失败"
  echo "$f"
}

cmd_dump() {
  need_current; ensure_device
  local label; label=$(safe "${1:-}")
  [ -n "$label" ] || die "用法: dump <label>"
  local devfile="$DEV/$label.hprof" out res
  if ! shx dumpsys package "$PKG" 2>/dev/null | grep -q DEBUGGABLE \
     && ! shx id 2>/dev/null | grep -q '^uid=0'; then
    die "非 debuggable 且非 root，release 包拒绝 dumpheap，不做 dump: $PKG"
  fi
  out=$(shx am dumpheap "$PKG" "$devfile" 2>&1) || die "am dumpheap 失败: $out"
  gen_push dumppoll <<'EOF_DUMPPOLL'
#!/system/bin/sh
F="$1"; MAX="${2:-180}"
last=-1; same=0; t=0
while [ "$t" -lt "$MAX" ]; do
  sz=$(wc -c < "$F" 2>/dev/null)
  [ -z "$sz" ] && sz=0
  if [ "$sz" -gt 0 ] && [ "$sz" = "$last" ]; then same=$((same+1)); else same=1; fi
  if [ "$same" -ge 3 ] && [ "$sz" -gt 1000000 ]; then echo "OK $sz"; exit 0; fi
  last="$sz"; sleep 3; t=$((t+3))
done
echo "TIMEOUT $last"
exit 1
EOF_DUMPPOLL
  res=$(shx sh "$DEV/dumppoll.sh" "$devfile" "$MAX_WAIT" | nosr)
  if ! printf '%s\n' "$res" | grep -q '^OK'; then
    shx rm -f "$devfile"
    die "dump 未达到稳定条件(超时或 <1MB): $res"
  fi
  "$ADB" -s "$SER" pull "$devfile" "$RUN/$label.hprof" >/dev/null || { shx rm -f "$devfile"; die "pull 失败"; }
  "$HPROF_CONV" "$RUN/$label.hprof" "$RUN/$label.std.hprof" || { shx rm -f "$devfile"; die "hprof-conv 失败"; }
  shx rm -f "$devfile"
  echo "$RUN/$label.hprof ($(wc -c < "$RUN/$label.hprof") bytes)"
  echo "$RUN/$label.std.hprof ($(wc -c < "$RUN/$label.std.hprof") bytes)"
}

cmd_trim() {
  need_current; ensure_device
  local out
  [ -n "${1:-}" ] || die "用法: trim <LEVEL> (如 COMPLETE / RUNNING_MODERATE / RUNNING_LOW / RUNNING_CRITICAL)"
  out=$(shx am send-trim-memory "$PKG" "$1" 2>&1) || die "send-trim-memory 失败: $out"
  echo "已发送 trim-memory $1 → $PKG"
}

cmd_stop() {
  need_current; ensure_device
  gen_push stopdev <<'EOF_STOPDEV'
#!/system/bin/sh
DIR="$1"; MODE="$2"
SP="$DIR/sampler.pid"; LP="$DIR/logcat.pid"
SPID=""; LPID=""
[ -f "$SP" ] && SPID=$(cat "$SP" 2>/dev/null)
[ -f "$LP" ] && LPID=$(cat "$LP" 2>/dev/null)
if [ "$MODE" = "stop" ]; then
  rm -f "$SP"
  sleep 2
  [ -n "$SPID" ] && kill "$SPID" 2>/dev/null
  [ -n "$LPID" ] && kill "$LPID" 2>/dev/null
  sleep 1
  rm -f "$LP"
else
  [ -n "$SPID" ] && kill "$SPID" 2>/dev/null
  [ -n "$LPID" ] && kill "$LPID" 2>/dev/null
  rm -f "$SP" "$LP" "$DIR/logcat.txt" "$DIR/samples.log" "$DIR"/*.hprof
fi
EOF_STOPDEV
  shx sh "$DEV/stopdev.sh" "$DEV" stop >/dev/null
  local have_samples=0
  "$ADB" -s "$SER" pull "$DEV/samples.log" "$RUN/samples.log" >/dev/null 2>&1 && have_samples=1 \
    || echo "WARN: 设备端 samples.log 不存在" >&2
  "$ADB" -s "$SER" pull "$DEV/logcat.txt" "$RUN/logcat.txt" >/dev/null 2>&1 \
    || echo "WARN: 设备端 logcat.txt 不存在" >&2
  shx rm -f "$DEV/samples.log" "$DEV/logcat.txt"
  if [ "$have_samples" = 1 ]; then
    echo 'time,pids,total_pss_kb,java_kb,native_kb,graphics_kb,code_kb' > "$RUN/samples.csv"
    awk -v PKG="$PKG" '
      BEGIN { OFS = "," }
      function labelval(line, lab,   pos, abs, rest, a) {
        abs = 0
        while ((pos = index(substr(line, abs+1), lab)) > 0) {
          abs = abs + pos
          if (abs == 1 || substr(line, abs-1, 1) == " ") {
            rest = substr(line, abs + length(lab))
            sub(/^[ \t]+/, "", rest)
            if (rest ~ /^[0-9]/) { split(rest, a, " "); return a[1] }
            return ""
          }
          abs = abs + length(lab) - 1
        }
        return ""
      }
      function flushrow() { if (t != "") print t, pids, tot, java, nat, gfx, code }
      { sub(/\r$/, "") }
      /^=== / {
        flushrow()
        t = $2
        pids = ""
        if ($3 ~ /^pid=/) { pids = substr($3, 5) }
        ismain = 0; tot = ""; java = ""; nat = ""; gfx = ""; code = ""
        next
      }
      /^\*\* MEMINFO in pid/ {
        i = index($0, "["); j = index($0, "]")
        ismain = (substr($0, i+1, j-i-1) == PKG)
        next
      }
      {
        v = labelval($0, "TOTAL:")
        if (v == "") v = labelval($0, "TOTAL PSS:")
        if (v != "" && ismain) tot = v
        if (ismain) {
          if ((v = labelval($0, "Java Heap:"))   != "") java = v
          if ((v = labelval($0, "Native Heap:")) != "") nat  = v
          if ((v = labelval($0, "Graphics:"))    != "") gfx  = v
          if ((v = labelval($0, "Code:"))        != "") code = v
        }
      }
      END { flushrow() }
    ' "$RUN/samples.log" >> "$RUN/samples.csv"
  else
    echo 'time,pids,total_pss_kb,java_kb,native_kb,graphics_kb,code_kb' > "$RUN/samples.csv"
  fi
  echo "samples.csv: $RUN/samples.csv (共 $(wc -l < "$RUN/samples.csv") 行含表头)"
  echo "logcat.txt:  $RUN/logcat.txt"
  echo "----- checkpoints.csv -----"
  cat "$RUN/checkpoints.csv" 2>/dev/null || echo "(无 checkpoints.csv)"
  echo "----- 采样统计 -----"
  awk -F, 'NR>1 && $3 ~ /^[0-9]+$/ {
      n++; v = $3 + 0
      if (!s || v < mn) mn = v
      if (!s || v > mx) mx = v
      if (!s) { f = v; s = 1 }
      l = v
    }
    END {
      if (!s) print "样本数: 0"
      else printf "样本数: %d | total_pss_kb 最小=%d 最大=%d 首=%d 末=%d\n", n, mn, mx, f, l
    }' "$RUN/samples.csv"
}

cmd="${1:-}"
if [ -z "$cmd" ]; then
  die "用法: bash memprof.sh start|cp|k|wait|top|shot|dump|trim|stop ... (详见脚本头注释)"
fi
shift
case "$cmd" in
  start) cmd_start "$@" ;;
  cp)    cmd_cp "$@" ;;
  k)     cmd_k "$@" ;;
  wait)  cmd_wait "$@" ;;
  top)   cmd_top ;;
  shot)  cmd_shot "$@" ;;
  dump)  cmd_dump "$@" ;;
  trim)  cmd_trim "$@" ;;
  stop)  cmd_stop ;;
  *)     die "未知子命令: $cmd (可用: start/cp/k/wait/top/shot/dump/trim/stop)" ;;
esac
