/* ================================================================
   v3 公共层 · base.js —— 画板审阅框架(普通脚本,file:// 下不用 module)
   页面稿唯一入口:ZUI.init({ title, note, pages:[{id,label}], states:[{id,label}] })
   hash 路由 5 段:#<page>-<state>-<orientation>-<theme>-<accent>
   (兼容旧 4 段无 state 写法,state 缺省 content;其后以 ~ 追加可选键值附加段,
    仅非默认项写入:~r=分辨率 ~u=界面缩放 ~t=文字 ~c=卡片偏移 ~embed=1 嵌入模式)
   尺寸适配系统:ZUI.init({ adaptive:true }) 启用,四维 = 分辨率/界面缩放/文字/卡片,
   ZUI.designScale/ZUI.colsFor 移植 App UiScale.kt 与 WideScreenGrid.kt 公式
   动效系统:ZUI.spring/duration/speed/tabs(.select)/navInd/swap/stagger/flip/
   pagePush/pagePop/scrollTo/burst/demo(.replayAll);全局速度写根变量 --speed,hash 不含速度
   ================================================================ */
(function(){
  'use strict';
  const html = document.documentElement;
  let opts = { title:'', note:'', pages:[], states:[{ id:'content', label:'内容' }], adaptive:false };
  const state = { page:null, st:'content', orient:'landscape', theme:'dark', accent:'violet', zoom:'fit', speed:'1',
                  res:'1920x1080', ui:100, text:100, card:0, embed:false };   /* res/ui/text/card = 适配四维(仅 adaptive 页生效),embed = 嵌入模式 */
  let accentTouched = false;
  let wrap = null;

  /* ================= 图标库(24 viewBox · 描边 2 · 线性,全站一套;实心播放类另表) ================= */
  const IC = {
    home:'<path d="M4 11.2 12 4l8 7.2"/><path d="M6.2 9.8V20h11.6V9.8"/>',
    cat:'<rect x="4" y="4" width="7" height="7" rx="2"/><rect x="13" y="4" width="7" height="7" rx="2"/><rect x="4" y="13" width="7" height="7" rx="2"/><rect x="13" y="13" width="7" height="7" rx="2"/>',
    dyn:'<path d="M3.5 12h4l2.5-6.5 4.5 13 2.5-6.5h3.5"/>',
    live:'<rect x="3" y="5" width="18" height="13.5" rx="3"/><path d="M10.4 9.2v5.2l4.4-2.6z"/>',
    radio:'<circle cx="12" cy="12" r="2.1"/><path d="M7.8 16.2a6 6 0 0 1 0-8.4M16.2 7.8a6 6 0 0 1 0 8.4M5 19a10 10 0 0 1 0-14M19 5a10 10 0 0 1 0 14"/>',
    fruit:'<circle cx="12" cy="14.6" r="5.4"/><path d="M12 9.2V6.6"/><path d="M12 6.8c1.4-2.1 3.6-2.6 5.6-1.5-.9 1.9-3 2.5-5.6 1.5z"/>',
    'cctv-live':'<rect x="4" y="8" width="15.5" height="11" rx="3"/><path d="M15.8 4.6a4.6 4.6 0 0 1 3.6 3.6"/>',
    'cctv-vod':'<rect x="3.5" y="5.5" width="17" height="12" rx="2.5"/><path d="M10.3 9.2v4.6l4.2-2.3z"/><path d="M9 20.5h6"/>',
    me:'<circle cx="12" cy="8.2" r="3.4"/><path d="M5 20c1.2-3.4 4-5 7-5s5.8 1.6 7 5"/>',
    search:'<circle cx="11" cy="11" r="6.2"/><path d="m15.6 15.6 4.2 4.2"/>',
    /* 方齿齿轮:中心(12,12),齿根圆 r7.2 / 齿顶圆 r10 / 中心孔 r3,8 齿均布(齿宽 22° + 槽 23°),齿侧沿径向;JS 按几何生成后写死 */
    gear:'<circle cx="12" cy="12" r="3"/><path d="M19.07 13.37A7.2 7.2 0 0 1 17.97 16.03L20.29 17.59A10 10 0 0 1 17.59 20.29L16.03 17.97A7.2 7.2 0 0 1 13.37 19.07L13.91 21.82A10 10 0 0 1 10.09 21.82L10.63 19.07A7.2 7.2 0 0 1 7.97 17.97L6.41 20.29A10 10 0 0 1 3.71 17.59L6.03 16.03A7.2 7.2 0 0 1 4.93 13.37L2.18 13.91A10 10 0 0 1 2.18 10.09L4.93 10.63A7.2 7.2 0 0 1 6.03 7.97L3.71 6.41A10 10 0 0 1 6.41 3.71L7.97 6.03A7.2 7.2 0 0 1 10.63 4.93L10.09 2.18A10 10 0 0 1 13.91 2.18L13.37 4.93A7.2 7.2 0 0 1 16.03 6.03L17.59 3.71A10 10 0 0 1 20.29 6.41L17.97 7.97A7.2 7.2 0 0 1 19.07 10.63L21.82 10.09A10 10 0 0 1 21.82 13.91L19.07 13.37Z"/>',
    clock:'<circle cx="12" cy="12" r="8"/><path d="M12 7.5V12l3 2"/>',
    dm:'<rect x="3.5" y="4.5" width="17" height="12" rx="3.5"/><path d="M9 20l2.4-3.5M8.5 8.5h7M8.5 12h4.5"/>',
    like:'<path d="M7 10.5V20M15.2 5.6 13.8 9.7H19a2 2 0 0 1 2 2.4l-1.3 5.4a2 2 0 0 1-2 1.5H7v-9.5l3.8-7.4a2.8 2.8 0 0 1 4.4 3.4z"/>',
    coin:'<circle cx="12" cy="12" r="8"/><path d="M9.2 9.3l2.8 2.7 2.8-2.7M12 12v5M9.6 14.6h4.8"/>',
    star:'<path d="m12 4 2.4 5 5.4.7-4 3.7 1 5.3-4.8-2.7-4.8 2.7 1-5.3-4-3.7 5.4-.7z"/>',
    share:'<circle cx="6" cy="12" r="2.5"/><circle cx="17" cy="6.5" r="2.5"/><circle cx="17" cy="17.5" r="2.5"/><path d="m8.3 10.8 6.4-3.2M8.3 13.2l6.4 3.2"/>',
    lock:'<rect x="6" y="10.5" width="12" height="9" rx="2.5"/><path d="M8.8 10.5V8a3.2 3.2 0 0 1 6.4 0v2.5"/>',
    eps:'<path d="M5 6.5h9M5 12h9M5 17.5h9"/><path d="m17.5 9.3 3.2 2.7-3.2 2.7z"/>',
    full2:'<path d="M10 4H4v6M14 20h6v-6"/>',
    prev:'<path d="M17.5 5.5v13l-9-6.5z"/><path d="M6.5 5.5v13"/>',
    next:'<path d="M6.5 5.5v13l9-6.5z"/><path d="M17.5 5.5v13"/>',
    'play-f':'<path d="M7 5.8v12.4a.7.7 0 0 0 1.05.6l10-6.2a.7.7 0 0 0 0-1.2l-10-6.2A.7.7 0 0 0 7 5.8z"/>',
    signal:'<svg class="ic" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><rect x="3" y="14" width="3.4" height="6" rx="1"/><rect x="8.2" y="11" width="3.4" height="9" rx="1"/><rect x="13.4" y="8" width="3.4" height="12" rx="1"/><rect x="18.6" y="5" width="3.4" height="15" rx="1"/></svg>',
    wifi:'<svg class="ic" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M12 19.6a1.9 1.9 0 1 0 0-3.8 1.9 1.9 0 0 0 0 3.8z"/><path d="M7.4 13.9a6.6 6.6 0 0 1 9.2 0l-1.7 1.7a4.2 4.2 0 0 0-5.8 0z"/><path d="M4.2 10.4a11.2 11.2 0 0 1 15.6 0l-1.7 1.7a8.8 8.8 0 0 0-12.2 0z"/></svg>',
    batt:'<svg class="ic" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><rect x="2" y="8" width="17" height="8" rx="2" opacity=".4"/><rect x="3.5" y="9.5" width="12" height="5" rx="1"/><path d="M20.5 10.5v3a2 2 0 0 0 0-4z"/></svg>',
  };
  const ICF = {   /* 实心播放类 */
    play:'<path d="M8.5 5.2v13.6a.8.8 0 0 0 1.2.7l11-6.8a.8.8 0 0 0 0-1.4l-11-6.8a.8.8 0 0 0-1.2.7z"/>',
    pause:'<rect x="6.5" y="5" width="3.6" height="14" rx="1.2"/><rect x="13.9" y="5" width="3.6" height="14" rx="1.2"/>',
  };
  const IC_WARNED = {};   /* 未知键名只 warn 一次,防循环演示刷屏 */
  const icMiss = (api, n) => {
    if (!IC_WARNED[api + ':' + n]){ IC_WARNED[api + ':' + n] = true; console.warn('[ZUI.' + api + '] 未知图标键名:' + n); }
    return '';
  };
  const ic  = n => {
    let v = IC[n];
    if (v === undefined) v = ICF[n];   /* 线性表查不到回落实心表 */
    if (v === undefined) return icMiss('icon', n);   /* 查不到返回空串并 warn,不抛错 */
    /* 填充型图标(signal/wifi/batt)已是完整 <svg> 字符串,原样返回,不再包裹 */
    return v.indexOf('<svg') === 0 ? v : `<svg class="ic" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${v}</svg>`;
  };
  const icf = n => {
    let v = ICF[n];
    if (v === undefined) v = IC[n];    /* 实心表查不到回落线性表 */
    if (v === undefined) return icMiss('iconF', n);
    /* 回落命中填充型完整 <svg>(signal/wifi/batt)时同样原样返回 */
    return v.indexOf('<svg') === 0 ? v : `<svg class="ic icf" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">${v}</svg>`;
  };

  /* ================= 动效系统 =================
     时长/曲线 token 见 base.css(--dur-* 与 --ease-*),统一受 --speed(全局演示速度)缩放;
     JS 侧 DUR 表与 CSS 同值,供 WAAPI/setTimeout 经 ZUI.duration(name) 取当前计算值。
     弹簧:阻尼弹簧方程逐帧采样(质量 1)到振幅收敛,输出 CSS linear() 采样曲线与总时长。 */
  const DUR = {
    '--dur-focus-in':110, '--dur-focus-out':80, '--dur-press':130, '--dur-tap':70,
    '--dur-fast':150, '--dur-base':220, '--dur-slide':320, '--dur-expand':420,
    '--dur-shimmer':1250, '--dur-toast-hold':2200, '--dur-hud-in':140, '--dur-hud-out':220,
    '--dur-burst':460, '--dur-stagger-step':40,
  };
  const SPR = {};                          /* spring 名 → { easing, ms } */
  function speed(){
    const v = parseFloat(state.speed);
    return v > 0 ? v : 1;
  }
  function cssVar(name){
    try { return (getComputedStyle(html).getPropertyValue(name) || '').trim(); } catch (e){ return ''; }
  }
  /* ZUI.spring(zeta, stiffness, mass = 1):a = -k·x - 2ζ√(k·m)·v,240Hz 积分、120fps 关键帧,
     收敛阈值 |x| < 0.001(速度 < 0.001·ω0 防过零误停);返回 { easing:'linear(...)', duration(ms) } */
  function spring(zeta, stiffness, mass){
    mass = mass === undefined ? 1 : mass;
    const w0 = Math.sqrt(stiffness / mass);
    const dt = 1 / 240, frameMs = 1000 / 120, maxMs = 8000;
    let x = 1, v = 0, t = 0, acc = 0;
    const frames = [1];
    while (t < maxMs){
      const a = -stiffness * x - 2 * zeta * Math.sqrt(stiffness * mass) * v;
      v += a * dt; x += v * dt; t += dt * 1000; acc += dt * 1000;
      if (acc >= frameMs - 1e-9){ frames.push(x); acc = 0; }
      if (Math.abs(x) < 0.001 && Math.abs(v) < 0.001 * w0) break;
    }
    frames.push(0);                        /* 终帧补零:linear() 落点 = 目标位 */
    const pts = frames.map(xv => (1 - xv).toFixed(4));   /* 位移 1→0 映射为进度 0→1 */
    return { easing:'linear(' + pts.join(',') + ')', duration:Math.round(frames.length * frameMs) };
  }
  function installSprings(){
    [['spring-return', .78, 160], ['spring-cancel', .88, 280], ['spring-ind-x', .9, 246.7],
     ['spring-ind-w', .7, 195], ['spring-ind-h', .5, 195], ['spring-press', .35, 1500]]
    .forEach(d => {
      const r = spring(d[1], d[2], 1);
      SPR[d[0]] = { easing:r.easing, ms:r.duration };
      html.style.setProperty('--' + d[0], r.easing);
      html.style.setProperty('--' + d[0] + '-dur', 'calc(' + r.duration + 'ms / var(--speed, 1))');
    });
  }
  /* ZUI.duration('--dur-base' | '--spring-xxx-dur') → 当前速度下的毫秒(setTimeout/WAAPI 用) */
  function duration(name){
    const k = String(name);
    if (k.indexOf('--spring-') === 0){
      const s = SPR[k.slice(2).replace(/-dur$/, '')];
      return Math.round((s ? s.ms : 220) / speed());
    }
    const base = DUR[k];
    return Math.round((base !== undefined ? base : 220) / speed());
  }
  /* cubic-bezier 求值器(平滑滚动用,与 --ease-out 同参) */
  function bezier(x1, y1, x2, y2){
    const cx = 3*x1, bx = 3*(x2-x1)-cx, ax = 1-cx-bx;
    const cy = 3*y1, by = 3*(y2-y1)-cy, ay = 1-cy-by;
    const fx = t => ((ax*t + bx)*t + cx)*t, dfx = t => (3*ax*t + 2*bx)*t + cx, fy = t => ((ay*t + by)*t + cy)*t;
    return p => {
      let t = p;
      for (let i = 0; i < 8; i++){
        const e = fx(t) - p, d = dfx(t);
        if (Math.abs(e) < 1e-5 || !d) break;
        t = Math.max(0, Math.min(1, t - e/d));
      }
      return fy(t);
    };
  }
  /* 平滑滚动:200ms --ease-out(keepInView 与 ZUI.scrollTo 统一走这里) */
  function smoothScroll(node, tx, ty, ms){
    if (node.__zuiRaf) cancelAnimationFrame(node.__zuiRaf);
    const sx = node.scrollLeft, sy = node.scrollTop, t0 = performance.now(), ease = bezier(0, 0, .2, 1);
    const step = t => {
      const p = Math.max(0, Math.min(1, (t - t0) / ms)), e = ease(p);
      node.scrollTop = sy + (ty - sy) * e;
      node.scrollLeft = sx + (tx - sx) * e;
      node.__zuiRaf = p < 1 ? requestAnimationFrame(step) : null;
    };
    node.__zuiRaf = requestAnimationFrame(step);
  }
  /* 画板 fit 缩放系数 = 视觉宽 / 布局宽(transform:scale 不改 offsetWidth);
     scrollLeft/scrollTop 是布局(设计)像素,与缩放后的 getBoundingClientRect 混算前必须除以它 */
  function boardZoom(el){
    const b = el && el.closest ? el.closest('section.board') : null;
    if (!b) return 1;
    const w = b.offsetWidth;
    return w > 0 ? b.getBoundingClientRect().width / w : 1;
  }
  /* ZUI.scrollTo(el, opts):把 el 滚入最近可滚祖先视野,200ms --ease-out;
     opts:{ container, duration(ms,未除速度), margin, block, inline } */
  function scrollToEl(el, o){
    o = o || {};
    if (!el) return;
    try {
      let node = o.container || null, p = el.parentElement;
      while (!node && p && p !== document.body){
        const cs = getComputedStyle(p);
        if (/(auto|scroll)/.test(cs.overflowY) || /(auto|scroll)/.test(cs.overflowX)) node = p;
        p = p.parentElement;
      }
      if (!node){ el.scrollIntoView({ behavior:'smooth', block:o.block || 'nearest', inline:o.inline || 'nearest' }); return; }
      const ncs = getComputedStyle(node), canY = /(auto|scroll)/.test(ncs.overflowY), canX = /(auto|scroll)/.test(ncs.overflowX);
      const z = boardZoom(node);
      const er = el.getBoundingClientRect(), pr = node.getBoundingClientRect(), m = o.margin === undefined ? 8 : o.margin;
      let tx = node.scrollLeft, ty = node.scrollTop;
      if (canY){
        if (er.top < pr.top) ty = node.scrollTop + (er.top - pr.top) / z - m;
        else if (er.bottom > pr.bottom) ty = node.scrollTop + (er.bottom - pr.bottom) / z + m;
      }
      if (canX){
        if (er.left < pr.left) tx = node.scrollLeft + (er.left - pr.left) / z - m;
        else if (er.right > pr.right) tx = node.scrollLeft + (er.right - pr.right) / z + m;
      }
      tx = Math.max(0, Math.min(tx, node.scrollWidth - node.clientWidth));
      ty = Math.max(0, Math.min(ty, node.scrollHeight - node.clientHeight));
      if (tx !== node.scrollLeft || ty !== node.scrollTop)
        smoothScroll(node, tx, ty, Math.max(1, Math.round((o.duration === undefined ? 200 : o.duration) / speed())));
    } catch (e){}
  }

  /* ---- 页签滑动胶囊指示器:ZUI.tabs(tabsEl) ----
     直接子项 = 页签(.tab / [role=tab] / 任意子元素,排除 .tab-ind);选中 = .sel / aria-selected / aria-current。
     点击或 Enter 选中,左右键在页签间移焦;外部改选中类(MutationObserver)也会带动指示器;
     字体加载/窗口 resize 自动重定位。ZUI.tabs.select(tabsEl, i) 编程选中。 */
  const TABS = [];
  function tabsInit(tabsEl){
    if (!tabsEl) return null;
    if (tabsEl.__zuiTabs) return tabsEl.__zuiTabs;
    try { if (getComputedStyle(tabsEl).position === 'static') tabsEl.style.position = 'relative'; } catch (e){}
    const items = Array.prototype.filter.call(tabsEl.children, el => !el.classList.contains('tab-ind'));
    let ind = null;
    Array.prototype.forEach.call(tabsEl.children, el => { if (el.classList.contains('tab-ind')) ind = el; });
    if (!ind){
      ind = document.createElement('span');
      ind.className = 'tab-ind';
      ind.innerHTML = '<span class="i"></span>';
      tabsEl.appendChild(ind);
    }
    const ctx = { el:tabsEl, items:items, ind:ind };
    tabsEl.__zuiTabs = ctx;
    TABS.push(ctx);
    function selIdx(){
      for (let i = 0; i < items.length; i++){
        const el = items[i];
        if (el.classList.contains('sel') || el.getAttribute('aria-selected') === 'true' || el.hasAttribute('aria-current')) return i;
      }
      return -1;
    }
    let last = selIdx();
    function move(imm){
      const i = selIdx();
      if (i < 0) return;
      last = i;
      const it = items[i], r = getComputedStyle(it);
      if (imm) ind.style.transition = 'none';   /* 首次定位不播过渡 */
      ind.style.width = it.offsetWidth + 'px';
      ind.style.height = it.offsetHeight + 'px';
      ind.style.borderRadius = r.borderTopLeftRadius;
      ind.style.transform = 'translate(' + it.offsetLeft + 'px,' + it.offsetTop + 'px)';
      if (imm){ void ind.offsetWidth; ind.style.transition = ''; }
    }
    function squeeze(){
      if (!ind.style.width) return;             /* 首次定位不挤压 */
      ind.classList.add('sq');
      setTimeout(() => ind.classList.remove('sq'), duration('--spring-ind-h-dur'));
    }
    function select(i){
      if (i < 0 || i >= items.length) return;
      items.forEach((el, j) => {
        el.classList.toggle('sel', j === i);
        if (el.getAttribute('role') === 'tab' || el.hasAttribute('aria-selected'))
          el.setAttribute('aria-selected', j === i ? 'true' : 'false');
      });
      if (i !== last){ squeeze(); move(); }
    }
    tabsEl.addEventListener('click', e => {
      const it = items.find(el => el === e.target || (el.contains && el.contains(e.target)));
      if (it) select(items.indexOf(it));
    });
    tabsEl.addEventListener('keydown', e => {
      const ci = items.indexOf(document.activeElement);
      if (ci < 0) return;
      if (e.key === 'ArrowLeft' || e.key === 'ArrowRight'){
        e.preventDefault(); e.stopPropagation();   /* 页签内移焦,不上抛给全局 moveFocus */
        items[(ci + (e.key === 'ArrowRight' ? 1 : items.length - 1)) % items.length].focus();
      } else if (e.key === 'Enter' || e.key === ' '){
        e.preventDefault(); e.stopPropagation();
        select(ci);
      }
    });
    if (window.MutationObserver){
      new MutationObserver(() => {
        const i = selIdx();
        if (i < 0) return;
        if (i !== last){ squeeze(); move(); }
        else {
          /* 仍是同一项也可能要校正:选中瞬间 .sel/.unsel 短暂并存(未选样式含边框,盒更宽),
             指示器按旧宽定位;页面侧随后补删 .unsel 使页签缩窄,再触发本 observer 时
             重新测量,尺寸/位置有出入就无过渡校正,消除残留偏差 */
          const it = items[i];
          if (ind.offsetWidth !== it.offsetWidth || ind.offsetLeft !== it.offsetLeft
            || ind.offsetHeight !== it.offsetHeight || ind.offsetTop !== it.offsetTop) move(true);
        }
      }).observe(tabsEl, { subtree:true, attributes:true, attributeFilter:['class','aria-selected','aria-current'] });
    }
    ctx.select = select;
    ctx.refresh = () => move(true);
    move(true);
    return ctx;
  }

  /* ---- 侧栏导航指示器:ZUI.navInd(railEl) ----
     直接子项中 .sel / .on / [aria-current] 为选中,竖向 translateY(--spring-cancel);
     宿主 static 时自动补 relative。返回 { el, ind, update } 供外部刷新。 */
  const NAVS = [];
  function navInd(railEl){
    if (!railEl) return null;
    if (railEl.__zuiNav) return railEl.__zuiNav;
    try { if (getComputedStyle(railEl).position === 'static') railEl.style.position = 'relative'; } catch (e){}
    const ind = document.createElement('span');
    ind.className = 'nav-ind';
    railEl.appendChild(ind);
    function update(imm){
      const kids = railEl.children;
      for (let i = 0; i < kids.length; i++){
        const el = kids[i];
        if (el === ind) continue;
        if (el.classList.contains('sel') || el.classList.contains('on') || el.hasAttribute('aria-current')){
          if (imm) ind.style.transition = 'none';   /* 首次定位不播过渡(照 tabsInit.move(true)) */
          ind.style.height = el.offsetHeight + 'px';
          ind.style.transform = 'translateY(' + el.offsetTop + 'px)';
          if (imm){ void ind.offsetWidth; ind.style.transition = ''; }
          return;
        }
      }
    }
    const ctx = { el:railEl, ind:ind, update:update };
    railEl.__zuiNav = ctx;
    NAVS.push(ctx);
    update(true);
    railEl.addEventListener('click', () => setTimeout(update, 0));
    return ctx;
  }
  function repositionAll(){
    TABS.forEach(c => { try { c.refresh(); } catch (e){} });
    NAVS.forEach(c => { try { c.update(); } catch (e){} });
  }

  /* ---- 内容溶解:ZUI.swap(container, renderFn, { expand }) ----
     旧内容淡出 110ms(--ease-in-out)→ renderFn 换 DOM → 新内容淡入 150ms;
     expand = true:新内容 scale .975→1 + translateY(10px→0),260ms --ease-out(骨架→内容)。 */
  function swap(container, renderFn, o){
    o = o || {};
    if (!container) return;
    const restore = function(){
      container.style.transition = ''; container.style.opacity = ''; container.style.transform = '';
    };
    try {
      const out = Math.round(110 / speed());
      container.style.transition = 'opacity ' + out + 'ms var(--ease-in-out)';
      container.style.opacity = '0';
      setTimeout(function(){
        try {
          if (typeof renderFn === 'function') renderFn(container);
          const inMs = o.expand ? Math.round(260 / speed()) : Math.round(150 / speed());
          if (o.expand){
            container.style.transition = 'none';
            container.style.transform = 'scale(.975) translateY(10px)';
            container.style.opacity = '0';
            void container.offsetWidth;
            container.style.transition = 'opacity ' + inMs + 'ms var(--ease-out), transform ' + inMs + 'ms var(--ease-out)';
            container.style.opacity = '1';
            container.style.transform = 'none';
          } else {
            container.style.transition = 'opacity ' + inMs + 'ms var(--ease-out)';
            container.style.opacity = '1';
          }
          setTimeout(restore, inMs + 60);
        } catch (err){ restore(); }
      }, out + 10);
    } catch (err){ restore(); }
  }
  /* ---- 列表依次进场:ZUI.stagger(container) ----
     子项写 --i(序号)并加 .stagger/.in;时长/延迟/可见性兜底见 base.css .stagger.in 规则。 */
  function stagger(container){
    if (!container) return;
    Array.prototype.forEach.call(container.children, function(c, i){ c.style.setProperty('--i', i); });
    container.classList.add('stagger', 'in');
  }

  /* ---- 共享元素转场:ZUI.flip(fromEl, toEl, { duration, easing, back, onDone }) ----
     取两元素视口 rect,克隆 fromEl 视框挂 body 下 fixed 覆盖层(z-index 9999,不受画板缩放影响),
     WAAPI 插值位置/尺寸/圆角(圆角 from→to 由动画线性插值);结束显示 toEl、移除覆盖层。
     默认入场 420ms --ease-expand;back = true 用 --spring-return 反向。
     o.onDone(可选,无参数):动画终了(finish / cancel / 立即完成 / 参数缺失提前返回)后回调一次;
     done 时照旧恢复 fromEl/toEl 调用前的内联 visibility(02/03 页依赖此行为,不变),onDone 在恢复之后调用。 */
  function flip(fromEl, toEl, o){
    o = o || {};
    const onDone = typeof o.onDone === 'function' ? o.onDone : null;
    let ended = false;
    const fireDone = function(){ if (!ended){ ended = true; if (onDone) onDone(); } };
    if (!fromEl || !toEl){ fireDone(); return; }
    try {
      const fr = fromEl.getBoundingClientRect(), tr = toEl.getBoundingClientRect();
      if (!fr.width && !fr.height) return;
      const rad = el => {
        const v = parseFloat(getComputedStyle(el).borderTopLeftRadius);
        return isNaN(v) ? 0 : v;
      };
      const dur = o.duration !== undefined ? o.duration
        : (o.back ? duration('--spring-return-dur') : duration('--dur-expand'));
      const easing = o.easing || (o.back ? (SPR['spring-return'] ? SPR['spring-return'].easing : 'cubic-bezier(.3,0,.1,1)')
                                          : (cssVar('--ease-expand') || 'cubic-bezier(.32,.08,.18,1)'));
      const lay = document.createElement('div');
      lay.style.cssText = 'position:fixed;inset:0;z-index:9999;pointer-events:none;';
      const g = fromEl.cloneNode(true);
      g.removeAttribute('data-autofocus');
      g.style.cssText += ';position:fixed;margin:0;left:0;top:0;transform:none;visibility:visible;opacity:1;max-width:none;max-height:none;';
      lay.appendChild(g);
      document.body.appendChild(lay);
      const fv = fromEl.style.visibility, tv = toEl.style.visibility;
      fromEl.style.visibility = 'hidden';
      toEl.style.visibility = 'hidden';
      const anim = g.animate([
        { left:fr.left + 'px', top:fr.top + 'px', width:fr.width + 'px', height:fr.height + 'px', borderRadius:rad(fromEl) + 'px' },
        { left:tr.left + 'px', top:tr.top + 'px', width:tr.width + 'px', height:tr.height + 'px', borderRadius:rad(toEl) + 'px' },
      ], { duration:Math.max(1, dur), easing:easing, fill:'both' });
      const done = function(){
        toEl.style.visibility = tv;            /* 显示 toEl(恢复原 visibility) */
        fromEl.style.visibility = fv;
        if (lay.parentNode) lay.parentNode.removeChild(lay);
        fireDone();
      };
      anim.onfinish = done;
      anim.oncancel = done;
    } catch (e){ fireDone(); }
  }

  /* ---- 页面推入/返回:ZUI.pagePush(newEl, oldEl) / ZUI.pagePop(newEl, oldEl) ----
     新页 translateX(100%→0),旧页 0→-25% 并压暗(.page-dim),320ms --ease-move;返回反向。
     newEl/oldEl 需已可见;static 定位自动补 relative。 */
  function ensurePos(el){
    try { if (getComputedStyle(el).position === 'static') el.style.position = 'relative'; } catch (e){}
  }
  function clearAnims(el){
    try { (el.getAnimations ? el.getAnimations() : []).forEach(a => a.cancel()); } catch (e){}
  }
  function dimOn(el, on){
    ensurePos(el);
    let d = null;
    Array.prototype.forEach.call(el.children, c => { if (c.classList && c.classList.contains('page-dim')) d = c; });
    if (on){
      if (!d){ d = document.createElement('div'); d.className = 'page-dim'; el.appendChild(d); }
      void d.offsetWidth;
      d.classList.add('on');
    } else if (d){
      d.classList.remove('on');
      setTimeout(() => { if (!d.classList.contains('on') && d.parentNode) d.parentNode.removeChild(d); }, duration('--dur-slide') + 80);
    }
  }
  function pagePush(newEl, oldEl){
    if (!newEl || !oldEl) return;
    ensurePos(newEl); ensurePos(oldEl);
    clearAnims(newEl); clearAnims(oldEl);
    const em = cssVar('--ease-move') || 'cubic-bezier(.3,0,.1,1)', d = duration('--dur-slide');
    newEl.animate([{ transform:'translateX(100%)' }, { transform:'translateX(0)' }], { duration:d, easing:em, fill:'both' });
    oldEl.animate([{ transform:'translateX(0)' }, { transform:'translateX(-25%)' }], { duration:d, easing:em, fill:'both' });
    dimOn(oldEl, true);
  }
  function pagePop(newEl, oldEl){
    if (!newEl || !oldEl) return;
    ensurePos(newEl); ensurePos(oldEl);
    clearAnims(newEl); clearAnims(oldEl);
    const em = cssVar('--ease-move') || 'cubic-bezier(.3,0,.1,1)', d = duration('--dur-slide');
    newEl.animate([{ transform:'translateX(-25%)' }, { transform:'translateX(0)' }], { duration:d, easing:em, fill:'both' });
    oldEl.animate([{ transform:'translateX(0)' }, { transform:'translateX(100%)' }], { duration:d, easing:em, fill:'both' });
    dimOn(newEl, false);
  }

  /* ---- 点赞爆发:ZUI.burst(el, delay) ----
     给 el 加 .burst/.go 触发伪元素光圈(--dur-burst --ease-out);el 带 .burst-2/.burst-3 时 CSS 错峰 75/150ms。 */
  function burst(el, delay){
    if (!el) return;
    setTimeout(() => {
      el.classList.add('burst');
      el.classList.remove('go');
      void el.offsetWidth;
      el.classList.add('go');
      const extra = el.classList.contains('burst-3') ? 150 : el.classList.contains('burst-2') ? 75 : 0;
      setTimeout(() => el.classList.remove('go'), duration('--dur-burst') + Math.round(extra / speed()) + 50);
    }, Math.max(0, (delay || 0) / speed()));
  }

  /* ---- 循环演示:ZUI.demo(stageEl, playFn, { interval = 1600 }) ----
     注册后立即播一次,之后每 interval ÷ 速度 自动重播(setTimeout 链);
     页面隐藏暂停、恢复续播;ZUI.demo.replayAll() 全部重播;
     带 data-demo 的舞台聚焦后按 Enter 立即重播(见 keydown);
     stageEl 为 null/undefined 时 playFn 仍注册循环照常自动重播,仅不绑「聚焦 Enter 重播」,全程不抛错。 */
  const DEMOS = [];
  function armDemo(item){
    if (item.timer) clearTimeout(item.timer);
    item.timer = setTimeout(() => {
      try { if (typeof item.fn === 'function') item.fn(); } catch (e){}
      armDemo(item);
    }, item.interval / speed());
  }
  function demo(stageEl, playFn, o){
    o = o || {};
    const item = { el:stageEl || null, fn:playFn, interval:o.interval || 1600, timer:null };
    DEMOS.push(item);
    try { if (typeof playFn === 'function') playFn(); } catch (e){}
    armDemo(item);
    return item;
  }
  function demoReplay(item){
    if (!item) return;
    if (item.timer) clearTimeout(item.timer);
    try { if (typeof item.fn === 'function') item.fn(); } catch (e){}
    armDemo(item);
  }
  document.addEventListener('visibilitychange', () => {
    DEMOS.forEach(it => { if (it.timer) clearTimeout(it.timer); });
    if (!document.hidden) DEMOS.forEach(armDemo);   /* 恢复:重新等一个间隔续播 */
  });

  /* ---- 涟漪事件委托:pointerdown 把按压点写入 --rx/--ry(直径 --rd)并加 .rippling,450ms 后移除 ---- */
  document.addEventListener('pointerdown', e => {
    const el = e.target && e.target.closest && e.target.closest('.ripple');
    if (!el) return;
    try {
      const r = el.getBoundingClientRect();
      if (!r.width && !r.height) return;
      const x = e.clientX - r.left, y = e.clientY - r.top;
      el.style.setProperty('--rx', x + 'px');
      el.style.setProperty('--ry', y + 'px');
      el.style.setProperty('--rd', Math.round(Math.hypot(Math.max(x, r.width - x), Math.max(y, r.height - y)) * 2) + 'px');
      el.classList.remove('rippling');
      void el.offsetWidth;
      el.classList.add('rippling');
      setTimeout(() => el.classList.remove('rippling'), Math.round(450 / speed()));
    } catch (err){}
  }, true);

  /* ================= 尺寸适配系统(仅 ZUI.init 声明 adaptive:true 的页面启用) =================
     四个维度对齐 App 设置:分辨率 res / 界面缩放 ui / 文字大小 text / 卡片大小 card(列数偏移)。
     写入根元素:data-res / data-ui / data-text / data-card / data-wide(超宽屏标记)与
     --ds(designScale 取值)、--u(--ds ÷ 基准 ds × ui%,基准分辨率+100% 时 = 1,画面不变)、
     --ts(text%);写入画板:--bw/--bh(所选分辨率)、--cols(列数)。
     非 adaptive 页一律不写,base.css 的 :root{ --u:1; --ts:1 } fallback 使画面与历史一致。 */
  const ADAPT = {
    res: {
      landscape: ['1280x720', '1920x1080', '2560x1440', '3840x2160', '5120x1600', '1024x768'],
      portrait:  ['720x1280', '1080x1920', '1080x2340', '1080x2400', '1440x3200'],
    },
    resDefault: { landscape:'1920x1080', portrait:'1080x2400' },
    ui: [80, 90, 100, 110, 125, 150],
    text: [[90,'小'], [100,'标准'], [115,'大'], [130,'特大'], [150,'超大']],
    card: [[1,'紧凑'], [0,'标准'], [-1,'大'], [-2,'特大']],
  };
  /* UiScale.kt:designScale 移植——历史 values-WxH 七档(两维都 ≤ 屏幕取 w 最大的档),
     与 min(w/1920, h/1008) 取大;竖屏(w<h)按 720×1280 基准换算、下限 0.45 */
  const TIERS = [[577,400,.455],[800,480,.533],[1024,600,.667],[1280,672,.667],[1920,1008,1],[2560,1440,1.333],[3840,2160,2]];
  function designScale(w, h){
    if (w > 0 && w < h) return Math.max(Math.min(w / 720, h / 1280), 0.45);
    let tier = TIERS[0][2], bestW = -1;
    for (let i = 0; i < TIERS.length; i++){
      const t = TIERS[i];
      if (w >= t[0] && h >= t[1] && t[0] > bestW){ bestW = t[0]; tier = t[2]; }
    }
    return Math.max(tier, Math.min(w / 1920, h / 1008));
  }
  /* 超宽屏判定(WideScreenGrid.kt isWideScreen:宽高比 ≥ 2.8,如 5120×1600) */
  function isWideRes(w, h){ return h > 0 && w >= h * 2.8; }
  /* WideScreenGrid.kt adaptiveSpanCount 同一条公式:
     cols = max(最少列, round(baseCols ÷ (ui/100)) + cardOffset);横屏最少 2、竖屏最少 1;
     超宽屏横屏放宽到 8 列(App 默认 wide=8)。竖屏基准 2 = App 首页横屏基准 4 经映射
     (≥6→3 / ≥3→2 / 其余→1)的结果,直接参与计算(对 2 再映射会得 1,与 App 行为不符) */
  function colsFor(o){
    o = o || {};
    const k = (o.ui || 100) / 100, off = o.card || 0;
    if (o.orient === 'portrait') return Math.max(Math.round(2 / k) + off, 1);
    return Math.max(Math.round((o.wide ? 8 : 4) / k) + off, 2);
  }
  function baseOrient(){ return state.orient === 'portrait' ? 'portrait' : 'landscape'; }
  /* 适配参数(res/ui/text/card/orient)变化后的回调钩子:applyAdaptive 末尾逐个触发;
     页面经 ZUI.onAdapt(cb) 注册(如瀑布流重新配平),cb 抛错只吞掉不影响其他回调 */
  const ADAPT_CBS = [];
  function onAdapt(cb){
    if (typeof cb === 'function' && ADAPT_CBS.indexOf(cb) < 0) ADAPT_CBS.push(cb);
  }
  /* 归一化(res 不属于当前方向列表 → 落该方向默认)并写根元素变量与各画板 --bw/--bh/--cols */
  function applyAdaptive(){
    if (!opts.adaptive) return;
    if (ADAPT.res[baseOrient()].indexOf(state.res) < 0) state.res = ADAPT.resDefault[baseOrient()];
    const wh = state.res.split('x'), w = +wh[0], h = +wh[1];
    const base = baseOrient() === 'landscape' ? [1920, 1080] : [1080, 2400];
    const ds = designScale(w, h);
    const u = ds / designScale(base[0], base[1]) * (state.ui / 100);
    html.dataset.res = state.res;
    html.dataset.ui = String(state.ui);
    html.dataset.text = String(state.text);
    html.dataset.card = String(state.card);
    html.dataset.wide = isWideRes(w, h) ? '1' : '0';
    html.style.setProperty('--ds', ds.toFixed(4));
    html.style.setProperty('--u', u.toFixed(4));
    html.style.setProperty('--ts', (state.text / 100).toFixed(4));
    document.querySelectorAll('section.board').forEach(b => {
      const o = b.dataset.orient === 'portrait' ? 'portrait' : 'landscape';
      const use = o === baseOrient() ? state.res : ADAPT.resDefault[o];   /* 非当前方向画板不可见,按该方向默认给 */
      const uw = use.split('x');
      b.style.setProperty('--bw', uw[0] + 'px');
      b.style.setProperty('--bh', uw[1] + 'px');
      b.style.setProperty('--cols', String(colsFor({ orient:o, ui:state.ui, card:state.card, wide:isWideRes(+uw[0], +uw[1]) })));
    });
    ADAPT_CBS.forEach(cb => { try { cb(); } catch (e){} });
    /* 运行期切档(res/ui/text/card)后重定位页签/侧栏指示器:--u/--ts/--cols 改写要等下一帧布局,
       下一帧校正一次,再下一帧兜底校正一次(文字档切换引发字体换行二次布局);
       refresh/update 走无过渡校正,本路径与 window resize 互斥触发,不会叠加抖动 */
    requestAnimationFrame(() => { repositionAll(); requestAnimationFrame(repositionAll); });
  }
  function resGrpHTML(){
    return grp('分辨率', ADAPT.res[baseOrient()].map(r => ({ v:r, label:r.replace('x', '×') })), 'res');
  }
  function syncResGrp(){
    const w = document.querySelector('#chrome [data-grp="res"]');
    if (w) w.innerHTML = resGrpHTML();   /* 分辨率组随方向重建 */
  }
  /* hash 写回:主 5 段 + ~ 附加段(仅非默认项;embed 生效时始终保留) */
  function hashStr(){
    let s = '#' + state.page + '-' + state.st + '-' + state.orient + '-' + state.theme + '-' + state.accent;
    const seg = [];
    if (opts.adaptive){
      if (state.res !== ADAPT.resDefault[baseOrient()]) seg.push('r=' + state.res);
      if (state.ui !== 100) seg.push('u=' + state.ui);
      if (state.text !== 100) seg.push('t=' + state.text);
      if (state.card !== 0) seg.push('c=' + state.card);
    }
    if (state.embed) seg.push('embed=1');
    return seg.length ? s + '~' + seg.join('~') : s;
  }

  /* ================= 工具条(ZUI.init 渲染;原生 button + aria-pressed) ================= */
  /* 当前 page 的有效状态组:page 自带 states(每页各自的状态组)用之,否则沿用全局 opts.states(向后兼容) */
  function statesOf(pageId){
    for (let i = 0; i < opts.pages.length; i++){
      const p = opts.pages[i];
      if (p.id === pageId) return (p.states && p.states.length) ? p.states : opts.states;
    }
    return opts.states;
  }
  function stGrpHTML(){
    return grp('状态', statesOf(state.page).map(s => ({ v:s.id, label:s.label })), 'st');
  }
  function syncStGrp(){
    const w = document.querySelector('#chrome [data-grp="st"]');
    if (w) w.innerHTML = stGrpHTML();   /* 状态组随当前 page 重建 */
  }
  function grp(label, items, key){
    const btns = items.map(it =>
      `<button data-k="${key}" data-v="${it.v}" aria-pressed="false">${it.label}</button>`).join('');
    return `<span class="grp"><i>${label}</i>${btns}</span>`;
  }
  function buildChrome(){
    const c = document.createElement('div');
    c.id = 'chrome';
    const adaptGrps = opts.adaptive
      ? `<span data-grp="res">${resGrpHTML()}</span>` +
        grp('界面', ADAPT.ui.map(v => ({ v:String(v), label:v + '%' })), 'ui') +
        grp('文字', ADAPT.text.map(t => ({ v:String(t[0]), label:t[1] })), 'text') +
        grp('卡片', ADAPT.card.map(x => ({ v:String(x[0]), label:x[1] })), 'card')
      : '';
    c.innerHTML =
      `<span class="name">${opts.title}</span>` +
      (opts.note ? `<span class="pos">${opts.note}</span>` : '') +
      `<span class="gap"></span>` +
      grp('页面', opts.pages.map(p => ({ v:p.id, label:p.label })), 'page') +
      `<span data-grp="st">${stGrpHTML()}</span>` +
      grp('方向', [{ v:'landscape', label:'横屏' }, { v:'portrait', label:'竖屏' }], 'orient') +
      adaptGrps +
      grp('主题', [{ v:'dark', label:'黑' }, { v:'light', label:'白' }], 'theme') +
      grp('强调色', [{ v:'violet', label:'紫' }, { v:'pink', label:'粉' }, { v:'blue', label:'蓝' }], 'accent') +
      grp('缩放', [{ v:'fit', label:'适配' }, { v:'1', label:'1:1' }], 'zoom') +
      grp('速度', [{ v:'1', label:'1×' }, { v:'0.5', label:'0.5×' }, { v:'0.25', label:'0.25×' }, { v:'0.1', label:'0.1×' }], 'speed') +
      `<span class="hint" id="zoominfo"></span>` +
      `<span class="hint">[1-9] 页面 · Shift+[1-9] 或 [ ] 状态 · [L]/[P] 方向 · [T] 主题 · 方向键=焦点 · Enter=按下</span>`;
    document.body.insertBefore(c, document.body.firstChild);
    c.addEventListener('click', e => {
      const b = e.target.closest('button[data-k]');
      if (!b) return;
      const k = b.dataset.k, v = b.dataset.v;
      if (k === 'page' || k === 'st' || k === 'orient' || k === 'theme' || k === 'zoom' || k === 'speed') state[k] = v;
      else if (k === 'accent'){ state.accent = v; accentTouched = true; }
      else if (k === 'res') state.res = v;
      else if (k === 'ui' || k === 'text' || k === 'card') state[k] = +v;
      apply();
    });
  }
  function syncChrome(){
    document.querySelectorAll('#chrome button[data-k]').forEach(b => {
      const on = String(state[b.dataset.k]) === b.dataset.v;
      b.classList.toggle('on', on);
      b.setAttribute('aria-pressed', on ? 'true' : 'false');
    });
  }

  /* ================= hash 路由 =================
     5 段 #<page>-<state>-<orient>-<theme>-<accent>,从右往左取固定段,
     page 段允许含 -(如 states-empty);兼容旧 4 段无 state 写法。 */
  function parseHash(){
    /* 先按第一个 ~ 切开:主段(5 段路由)照旧,~ 后为可选键值附加段(r/u/t/c/embed);
       非法值一律忽略走默认;res 的方向归属校验在 applyAdaptive 归一化(切方向落默认) */
    const raw = (location.hash || '').replace(/^#/, '');
    const ti = raw.indexOf('~');
    const main = ti >= 0 ? raw.slice(0, ti) : raw;
    if (ti >= 0){
      raw.slice(ti + 1).split('~').forEach(p => {
        const eq = p.indexOf('=');
        if (eq <= 0) return;
        const key = p.slice(0, eq), val = p.slice(eq + 1);
        if (key === 'embed') state.embed = val === '1';
        else if (opts.adaptive){
          if (key === 'r' && /^\d+x\d+$/.test(val)) state.res = val;
          else if (key === 'u' && ADAPT.ui.indexOf(+val) >= 0) state.ui = +val;
          else if (key === 't' && ADAPT.text.some(t => t[0] === +val)) state.text = +val;
          else if (key === 'c' && ADAPT.card.some(x => x[0] === +val)) state.card = +val;
        }
      });
    }
    const parts = main.split('-').filter(Boolean);
    const n = parts.length;
    const ok = n >= 4
      && ['landscape','portrait'].includes(parts[n-3])
      && ['dark','light'].includes(parts[n-2])
      && ['violet','pink','blue'].includes(parts[n-1]);
    if (ok){
      state.orient = parts[n-3]; state.theme = parts[n-2]; state.accent = parts[n-1];
      if (n >= 5){ state.st = parts[n-4]; state.page = parts.slice(0, n-4).join('-'); }
      else       { state.st = 'content'; state.page = parts.slice(0, n-3).join('-'); }
    }
    if (!opts.pages.some(p => p.id === state.page)) state.page = opts.pages[0].id;
    const sts = statesOf(state.page);
    if (!sts.some(s => s.id === state.st)) state.st = sts[0].id;   /* 不属于本页的 state 落到该页第一个 */
    accentTouched = state.theme === 'dark' ? state.accent !== 'violet' : state.accent !== 'pink';
  }

  /* Theme.kt:136:on-accent 按 accent 亮度选深/浅字,运行时求值,不手写第二套 */
  function luminance(hex){
    const n = parseInt(hex.slice(1), 16);
    const f = v => { v /= 255; return v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4); };
    return 0.2126 * f(n >> 16 & 255) + 0.7152 * f(n >> 8 & 255) + 0.0721 * f(n & 255);
  }
  const ACCENT_HEX = { violet:'#bb86fc', pink:'#FB7299', blue:'#0080FF' };

  /* ================= 状态切换进场:.state-view 内容区一次进场 =================
     apply() 换显 .state-view.on 时加 .st-enter(opacity 0→1 + translateY 10px→0 +
     scale .975→1,220ms --ease-out);目标或来源为 loading 用 .st-enter--slow 260ms
     (骨架→内容展开型溶解同款);animationend + 超时兜底移除类,结束态必为完全可见;
     prefers-reduced-motion 不播(CSS 侧另有 animation:none 兜底)。
     外壳(导航栏/页签行)在 .state-view 外不参与;直达 hash 首帧(首次 apply)同样播一次。 */
  let lastView = null;
  function enterView(v, fromState){
    if (!v) return;
    try { if (window.matchMedia && matchMedia('(prefers-reduced-motion: reduce)').matches) return; } catch (e){}
    v.classList.remove('st-enter', 'st-enter--slow');
    void v.offsetWidth;
    if (v.dataset.state === 'loading' || fromState === 'loading') v.classList.add('st-enter--slow');
    v.classList.add('st-enter');
    const done = () => {
      v.classList.remove('st-enter', 'st-enter--slow');
      v.removeEventListener('animationend', done);
    };
    v.addEventListener('animationend', done);
    setTimeout(done, Math.round(340 / speed()));   /* 兜底:动画被禁/事件丢失时也移除类,不残留 opacity 0 */
  }
  function apply(){
    const prevSt = lastView ? lastView.dataset.state : null;   /* 来源态(进场慢档判定用) */
    const sts = statesOf(state.page);
    if (!sts.some(s => s.id === state.st)) state.st = sts[0].id;   /* 切 page 后当前 state 不属于新页 → 落新页第一个 */
    if (!accentTouched) state.accent = state.theme === 'light' ? 'pink' : 'violet';   /* 浅色默认粉(规格) */
    html.dataset.theme = state.theme;
    html.dataset.accent = state.accent;
    html.dataset.orient = state.orient;
    html.style.setProperty('--speed', String(speed()));   /* 全局演示速度:--dur-* 与 --spring-*-dur 的 calc 除数 */
    html.style.setProperty('--on-accent', luminance(ACCENT_HEX[state.accent]) > 0.55 ? 'rgba(0,0,0,.9)' : '#ffffff');
    document.querySelectorAll('section.board').forEach(b => {
      const on = b.dataset.page === state.page && b.dataset.orient === state.orient;
      b.classList.toggle('on', on);
      if (!on) return;
      const views = b.querySelectorAll('.state-view[data-state]');
      let hit = null;
      views.forEach(v => { if (v.dataset.state === state.st) hit = v; });
      if (!hit) views.forEach(v => { if (v.dataset.state === 'content') hit = v; });   /* 回落 content */
      views.forEach(v => v.classList.toggle('on', v === hit));
      if (hit && hit !== lastView){ enterView(hit, prevSt); lastView = hit; }
    });
    syncStGrp();
    syncResGrp();
    syncChrome();
    applyAdaptive();
    history.replaceState(null, '', hashStr());
    fit();
    defaultFocus();
  }

  /* ================= 缩放:fit = min(可用/画板) 占位同步;1:1 允许滚动;embed 贴左上 1:1 =================
     adaptive 页画板尺寸来自 base.js 写入的 --bw/--bh;非 adaptive 页回落 CSS 基准尺寸
     (.board.l/.p 的 var(--bw,1920px) 等,布局宽即基准),不再读页面 data-w/data-h 属性 */
  function fit(){
    const st = document.querySelector('section.board.on');
    if (!st) return;
    const cs = getComputedStyle(st);
    const bw = parseFloat(cs.getPropertyValue('--bw')) || st.offsetWidth;
    const bh = parseFloat(cs.getPropertyValue('--bh')) || st.offsetHeight;
    const availW = wrap.clientWidth - 28, availH = wrap.clientHeight - 28;
    document.querySelectorAll('.holder').forEach(h => { h.style.width = '0px'; h.style.height = '0px'; });
    const holder = st.parentNode;
    let z;
    if (state.embed){                       /* 嵌入模式:1:1 贴左上角真实像素 */
      wrap.classList.add('free');
      document.body.classList.add('embed');
      z = 1;
    } else {
      document.body.classList.remove('embed');
      if (state.zoom === '1'){
        wrap.classList.add('free');
        z = 1;
      } else {
        wrap.classList.remove('free');
        z = Math.min(availW / bw, availH / bh, 1);
      }
    }
    st.style.setProperty('--zoom', String(z.toFixed ? z.toFixed(4) : z));
    holder.style.width = Math.round(bw * z) + 'px';
    holder.style.height = Math.round(bh * z) + 'px';
    const zi = document.getElementById('zoominfo');
    if (zi) zi.textContent = opts.adaptive ? (state.res + ' · ' + Math.round(z * 100) + '%') : '';
  }

  /* ================= 方向键焦点(几何打分;无焦点兜底;Enter→按下态) ================= */
  /* 落焦滚入:沿祖先链找最近的可滚容器按需平滑滚入,只滚该容器本身,不波及画板外;
     容器「可滚」不看 overflow 取值——hidden 且内容溢出(如首页 overflow:hidden 内容区)同样滚
     (JS 改 scrollTop 对 hidden 容器同样生效);rect 差 ÷ 画板缩放系数换算回布局像素;
     16px 布局像素安全余量:聚焦态 scale 1.05 向外膨胀约 7px + 描边(offset 2 + 3px),
     保证贴边聚焦卡的描边/glow 完整落在容器裁切范围内 */
  function keepInView(el){
    let p = el.parentElement;
    while (p && p !== document.body){
      const cs = getComputedStyle(p);
      const canY = /(auto|scroll|hidden)/.test(cs.overflowY) && p.scrollHeight > p.clientHeight + 1;
      const canX = /(auto|scroll|hidden)/.test(cs.overflowX) && p.scrollWidth > p.clientWidth + 1;
      if (canY || canX){
        const z = boardZoom(p);
        const pr = p.getBoundingClientRect(), er = el.getBoundingClientRect();
        /* 聚焦 scale 1.05 过渡(110ms)未播完时 rect 还是小尺寸:按终值预补偿外扩量的一半
           (高/宽各 5% ÷ 2),保证滚动落位(动画播完)后 16px 余量不被膨胀吃掉 */
        const isF = el.classList && el.classList.contains('f');
        const gy = isF ? er.height * .025 / z : 0, gx = isF ? er.width * .025 / z : 0;
        let tx = p.scrollLeft, ty = p.scrollTop;
        if (canY && er.top < pr.top + 4)            ty = p.scrollTop + (er.top - pr.top) / z - 16 - gy;
        else if (canY && er.bottom > pr.bottom - 4) ty = p.scrollTop + (er.bottom - pr.bottom) / z + 16 + gy;
        if (canX && er.left < pr.left + 4)          tx = p.scrollLeft + (er.left - pr.left) / z - 16 - gx;
        else if (canX && er.right > pr.right - 4)   tx = p.scrollLeft + (er.right - pr.right) / z + 16 + gx;
        if (tx !== p.scrollLeft || ty !== p.scrollTop) smoothScroll(p, tx, ty, Math.round(200 / speed()));   /* 统一 200ms --ease-out */
        return;
      }
      p = p.parentElement;
    }
  }
  const GAP = 14;
  function moveFocus(dir){
    const cur = document.activeElement;
    const a = cur.getBoundingClientRect();
    const cx = a.left + a.width / 2, cy = a.top + a.height / 2;
    let best = null, bestScore = Infinity;
    let fallback = null, fallbackScore = Infinity;   /* 上/下无可行候选时的放宽兜底 */
    document.querySelectorAll('section.board.on .f').forEach(el => {
      if (el === cur) return;
      const b = el.getBoundingClientRect();
      const bx = b.left + b.width / 2, by = b.top + b.height / 2;
      const dx = bx - cx, dy = by - cy;
      let primary, cross;
      if (dir === 'left')      { if (dx >= -GAP) return; primary = -dx; cross = Math.abs(dy); }
      else if (dir === 'right'){ if (dx <=  GAP) return; primary =  dx; cross = Math.abs(dy); }
      else if (dir === 'up')   { if (dy >= -GAP) return; primary = -dy; cross = Math.abs(dx); }
      else                     { if (dy <=  GAP) return; primary =  dy; cross = Math.abs(dx); }
      const overlap = dir === 'left' || dir === 'right'
        ? Math.max(0, Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top))
        : Math.max(0, Math.min(a.right, b.right) - Math.max(a.left, b.left));
      const score = primary - Math.min(overlap, 200) * .5 + cross * .9;
      if (score < fallbackScore){ fallbackScore = score; fallback = el; }
      /* 上/下移动:候选须与当前元素有水平投影重叠(重叠量 > 0),避免纵向跨栏误跳左侧导航;
         该方向完全不存在重叠候选时,才放宽为全部候选。左/右移动不加约束(允许进出导航栏) */
      if ((dir === 'up' || dir === 'down') && overlap <= 0) return;
      if (score < bestScore) { bestScore = score; best = el; }
    });
    if (!best && (dir === 'up' || dir === 'down')){ best = fallback; }
    /* 向上回到页签行:优先落页签行内选中项(带选中态类或 aria-selected="true"),
       页签行无选中项才维持几何结果;只影响「向上进入页签行」,其它方向不变 */
    if (dir === 'up' && best){
      const row = best.closest('.tabs, [role="tablist"]');
      if (row){
        const sel = row.querySelector('[aria-selected="true"], .sel, .selected');
        if (sel) best = sel;
      }
    }
    /* 向左进入导航栏:优先落导航栏内选中项(.sel,如侧栏「首页」),与向上进页签行对称;
       导航栏内无选中项才维持几何结果;只影响「向左进入导航栏」,其它方向不变(竖屏不落焦不受影响) */
    if (dir === 'left' && best){
      const rail = best.closest('.rail');
      if (rail){
        const sel = rail.querySelector('.sel');
        if (sel) best = sel;
      }
    }
    if (best){
      try { best.focus({ preventScroll:true }); } catch (e){ best.focus(); }   /* 带入滚动统一交给 keepInView 平滑滚,不走浏览器默认即时滚动 */
      keepInView(best);
    }
  }
  /* 焦点重置:page/state/orient 变化时清除旧 .focused,对当前可见 .state-view 内
     带 [data-autofocus] 的元素落焦,无标记则落第一个 .f;仅横屏(竖屏为触屏形态) */
  let prevNav = { page:null, st:null, orient:null };
  function defaultFocus(){
    const navChanged = prevNav.page !== state.page || prevNav.st !== state.st || prevNav.orient !== state.orient;
    prevNav = { page:state.page, st:state.st, orient:state.orient };
    if (!navChanged) return;
    document.querySelectorAll('.f.focused').forEach(el => el.classList.remove('focused'));
    if (state.orient !== 'landscape') return;
    const board = document.querySelector('section.board.on');
    if (!board) return;
    const view = board.querySelector('.state-view.on') || board;
    /* 依次:可见 state-view 内标记 → 画板内(含外壳页签/导航)标记 → 视图首 .f → 画板首 .f */
    const el = view.querySelector('[data-autofocus]')
      || board.querySelector('[data-autofocus]')
      || view.querySelector('.f')
      || board.querySelector('.f');
    if (!el) return;
    el.classList.add('focused');
    try { el.focus({ preventScroll:true }); } catch (e){}
    keepInView(el);
  }
  document.addEventListener('keydown', e => {
    if (e.ctrlKey || e.altKey || e.metaKey) return;
    /* data-demo 演示舞台:聚焦后 Enter 立即重播 */
    if (e.key === 'Enter' && document.activeElement && document.activeElement.closest){
      const stage = document.activeElement.closest('[data-demo]');
      if (stage){
        const item = DEMOS.find(d => d.el === stage) || DEMOS.find(d => d.el && d.el.contains(stage));
        if (item){ e.preventDefault(); demoReplay(item); return; }
      }
    }
    /* 数字键:页面 / 状态(e.code 保证各键盘布局一致) */
    if (e.code && e.code.indexOf('Digit') === 0){
      const idx = +e.code.slice(5) - 1;
      if (idx >= 0){
        const sts = statesOf(state.page);
        if (e.shiftKey){ if (sts[idx]) state.st = sts[idx].id; }
        else if (opts.pages[idx]) state.page = opts.pages[idx].id;
        if (sts[idx] || opts.pages[idx]){ apply(); return; }
      }
    }
    if (e.key === '[' || e.key === ']'){        /* 状态前后切换(循环,按当前页状态组) */
      const sts = statesOf(state.page);
      const i = sts.findIndex(s => s.id === state.st);
      const n = sts.length;
      if (n > 0){ state.st = sts[((i < 0 ? 0 : i) + (e.key === ']' ? 1 : n - 1)) % n].id; apply(); return; }
    }
    if (e.key === 'l' || e.key === 'L'){ state.orient = 'landscape'; apply(); return; }
    if (e.key === 'p' || e.key === 'P'){ state.orient = 'portrait'; apply(); return; }
    if (e.key === 't' || e.key === 'T'){ state.theme = state.theme === 'dark' ? 'light' : 'dark'; apply(); return; }
    const map = { ArrowLeft:'left', ArrowRight:'right', ArrowUp:'up', ArrowDown:'down' };
    if (!map[e.key] && e.key !== 'Enter') return;
    if (state.orient !== 'landscape') return;   /* 竖屏触屏形态:方向键不接管 */
    /* 焦点在 chrome 的按钮/输入控件上时不拦截 */
    let cur = document.activeElement;
    if (cur && cur.closest && cur.closest('#chrome')) return;
    if (!cur || !cur.closest || !cur.closest('section.board')) return;
    if (!cur.classList.contains('f')){          /* 无焦点兜底:落第一个 .f */
      cur = document.querySelector('section.board.on .f');
      if (!cur) return;
      cur.focus();
    }
    if (map[e.key]){ e.preventDefault(); moveFocus(map[e.key]); }
    if (e.key === 'Enter'){
      cur.classList.add('pressed');
      const off = () => cur.classList.remove('pressed');
      cur.addEventListener('keyup', off, { once:true });
      setTimeout(off, 220);
    }
  });
  window.addEventListener('resize', fit);
  window.addEventListener('resize', repositionAll);   /* 页签/导航指示器跟随重定位 */
  if (document.fonts && document.fonts.ready) document.fonts.ready.then(repositionAll);

  /* ================= 对外 API ================= */
  window.ZUI = {
    icon: ic,
    iconF: icf,
    init(o){
      opts = Object.assign({ title:'', note:'', pages:[], states:[{ id:'content', label:'内容' }], adaptive:false }, o);
      if (!opts.pages.length) opts.pages = [{ id:'page', label:'页面' }];
      if (!opts.states.length) opts.states = [{ id:'content', label:'内容' }];
      wrap = document.getElementById('wrap');
      /* 每块画板包一层占位元素:布局上占「缩放后尺寸」,窄视口居中不把画板推出可视区 */
      document.querySelectorAll('section.board').forEach(st => {
        const h = document.createElement('div');
        h.className = 'holder';
        st.parentNode.insertBefore(h, st);
        h.appendChild(st);
      });
      installSprings();
      buildChrome();
      parseHash();
      apply();
    },
    /* 动效系统 */
    spring: spring,
    duration: duration,
    speed: speed,
    scrollTo: scrollToEl,
    tabs: tabsInit,
    navInd: navInd,
    swap: swap,
    stagger: stagger,
    flip: flip,
    pagePush: pagePush,
    pagePop: pagePop,
    burst: burst,
    demo: demo,
    /* 尺寸适配(App UiScale.kt / WideScreenGrid.kt 公式移植;ADAPT = 档位常量) */
    designScale: designScale,
    colsFor: colsFor,
    adapt: ADAPT,
    onAdapt: onAdapt,
  };
  ZUI.tabs.select = function(tabsEl, i){
    const c = tabsInit(tabsEl);
    if (c && typeof c.select === 'function') c.select(i);
  };
  ZUI.demo.replayAll = function(){ DEMOS.forEach(demoReplay); };
})();
