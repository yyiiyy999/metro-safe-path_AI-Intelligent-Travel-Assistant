
/* ============================================================
   动态渲染增强层 —— 完全独立，不触碰主程序任何逻辑
   滚动渐入 / 数字滚动 / 骨架屏 / 滚动进度 / 涟漪 / 数据条动画
   ============================================================ */
(function(){
  "use strict";
  var reduce = window.matchMedia && matchMedia('(prefers-reduced-motion: reduce)').matches;

  /* ---------- 1. 滚动进度条 ---------- */
  function initProgress(){
    var bar = document.createElement('div');
    bar.id = 'scrollProgress';
    document.body.appendChild(bar);
    var ticking = false;
    function update(){
      var h = document.documentElement.scrollHeight - window.innerHeight;
      var p = h > 0 ? (window.scrollY / h) * 100 : 0;
      bar.style.width = Math.max(0, Math.min(100, p)) + '%';
      ticking = false;
    }
    window.addEventListener('scroll', function(){
      if(!ticking){ ticking = true; requestAnimationFrame(update); }
    }, {passive:true});
    window.addEventListener('resize', update, {passive:true});
    update();
  }

  /* ---------- 2. 滚动渐入 ---------- */
  function initReveal(){
    if(reduce || !('IntersectionObserver' in window)) return;
    var SEL = '.quick a, .me-card, .sect, .card, .opt-row, .result-grid > *, .around-grid > *, .tips-card, .notice-bar, .acct, .answer, .panel';
    var io = new IntersectionObserver(function(entries){
      entries.forEach(function(e){
        if(e.isIntersecting){
          var el = e.target;
          var sibs = Array.prototype.slice.call(el.parentNode ? el.parentNode.children : []);
          var idx = Math.max(0, sibs.indexOf(el));
          el.style.transitionDelay = Math.min(idx, 6) * 55 + 'ms';
          el.classList.add('rv-in');
          io.unobserve(el);
        }
      });
    }, {threshold:0.08, rootMargin:'0px 0px -30px 0px'});
    function scan(){
      document.querySelectorAll(SEL).forEach(function(el){
        if(!el.classList.contains('rv') && !el.classList.contains('rv-in')){
          el.classList.add('rv');
          io.observe(el);
        }
      });
    }
    scan();
    window.__fxScanReveal = scan;
  }

  /* ---------- 3. 数字滚动 ---------- */
  function parseNum(text){
    // 只处理"纯数字 / 数字+单位符号"的短文本，避免动车次号 L20239、时刻 23:32
    var m = String(text).trim().match(/^([¥￥]?)(\d[\d,]*)(.*)$/);
    if(!m) return null;
    if(/:/.test(text) || /[A-Za-z]/.test(text)) return null;   // 时刻/车次跳过
    return {prefix:m[1], num:parseFloat(m[2].replace(/,/g,'')), suffix:m[3]};
  }
  function rollNumber(el){
    if(reduce || el.dataset.fxRolled === '1') return;
    var info = parseNum(el.textContent);
    if(!info || !isFinite(info.num) || info.num <= 0) return;
    var target = info.num, dur = 900, start = performance.now(), comma = /,/.test(el.textContent);
    el.dataset.fxRolled = '1';
    el.classList.add('num-rolling');
    function fmt(n){
      var v = Math.round(n);
      return info.prefix + (comma ? v.toLocaleString('zh-CN') : String(v)) + info.suffix;
    }
    function frame(now){
      var t = Math.min(1, (now - start) / dur);
      var ease = 1 - Math.pow(1 - t, 3);
      el.textContent = fmt(target * ease);
      if(t < 1) requestAnimationFrame(frame);
      else { el.textContent = el.textContent; /* 保持最终值 */ el.classList.remove('num-rolling'); }
    }
    requestAnimationFrame(frame);
  }
  function initNumbers(){
    if(reduce || !('IntersectionObserver' in window)) return;
    var SEL = '.meta b, .tm b, .fact b, .fare-val, .opt-metrics b, .seg-times b, .leave-timer, .bigdep, .bignum';
    var io = new IntersectionObserver(function(entries){
      entries.forEach(function(e){
        if(e.isIntersecting){ rollNumber(e.target); io.unobserve(e.target); }
      });
    }, {threshold:0.5});
    function scan(){
      document.querySelectorAll(SEL).forEach(function(el){
        if(el.dataset.fxRolled !== '1' && el.dataset.fxObserve !== '1'){
          el.dataset.fxObserve = '1';
          io.observe(el);
        }
      });
    }
    scan();
    window.__fxScanNumbers = scan;
  }

  /* ---------- 4. 骨架屏 ---------- */
  function skeletonHTML(){
    return '<div class="skeleton-cover">'
      + '<div class="sk-line w45"></div><div class="sk-line tall"></div>'
      + '<div class="sk-line w85"></div><div class="sk-line w70"></div></div>';
  }
  function initSkeleton(){
    // 按钮状态 -> 对应结果区（主程序查询时按钮 disabled + 文字变规划中…）
    var pairs = [
      ['#searchBtn','#planResult'],
      ['#latestBtn','#lastResult'],
      ['#aroundBtn','#aroundBody'],
      ['#askBtn','#askResult'],
      ['#chatSend','#chatBody']
    ];
    pairs.forEach(function(pair){
      var btn = document.querySelector(pair[0]), box = document.querySelector(pair[1]);
      if(!btn || !box) return;
      var mo = new MutationObserver(function(){
        var loading = btn.disabled === true;
        if(loading){
          if(!box.querySelector('.skeleton-cover')){
            box.classList.add('skeleton-wrap');
            var cover = document.createElement('div');
            cover.className = 'skeleton-cover';
            cover.innerHTML = skeletonHTML().replace(/^<div class="skeleton-cover">|<\/div>$/g,'');
            box.appendChild(cover);
          }
        }else{
          var c = box.querySelector('.skeleton-cover');
          if(c){
            c.remove();
            box.classList.remove('skeleton-wrap');
            box.classList.remove('fx-fade'); void box.offsetWidth; box.classList.add('fx-fade');
            setTimeout(scanDynamic, 30);
          }
        }
      });
      mo.observe(btn, {attributes:true, attributeFilter:['disabled']});
    });
  }
  function scanDynamic(){
    if(window.__fxScanReveal) window.__fxScanReveal();
    if(window.__fxScanNumbers) window.__fxScanNumbers();
    initDataBars();
  }

  /* ---------- 5. 按钮涟漪 ---------- */
  function initRipple(){
    document.addEventListener('pointerdown', function(e){
      var t = e.target.closest('.btn, .mode-btn, .pref, .chip, .auth-tab, .btn-line, .theme-btn, .login-btn');
      if(!t) return;
      if(getComputedStyle(t).position === 'static') t.style.position = 'relative';
      t.classList.add('ripple-host');
      var r = t.getBoundingClientRect();
      var d = Math.max(r.width, r.height);
      var span = document.createElement('span');
      span.className = 'ripple';
      span.style.width = span.style.height = d + 'px';
      span.style.left = (e.clientX - r.left - d/2) + 'px';
      span.style.top = (e.clientY - r.top - d/2) + 'px';
      t.appendChild(span);
      setTimeout(function(){ span.remove(); }, 620);
    }, {passive:true});
  }

  /* ---------- 6. 数据条动画 ---------- */
  function initDataBars(){
    if(reduce) return;
    document.querySelectorAll('.prob .bar i').forEach(function(el){
      if(el.dataset.fxBar !== '1'){ el.dataset.fxBar = '1'; el.classList.add('bar-anim'); }
    });
    document.querySelectorAll('.crowd-bar i').forEach(function(el, i){
      if(el.dataset.fxBar !== '1'){
        el.dataset.fxBar = '1';
        el.style.animationDelay = Math.min(i, 14) * 40 + 'ms';
        el.classList.add('crowd-anim');
      }
    });
  }

  /* ---------- 启动 ---------- */
  function boot(){
    try{ initProgress(); }catch(e){}
    try{ initReveal(); }catch(e){}
    try{ initNumbers(); }catch(e){}
    try{ initSkeleton(); }catch(e){}
    try{ initRipple(); }catch(e){}
    try{ initDataBars(); }catch(e){}
    // 结果区内容变化后扫描数据条/数字（动态生成的内容）
    try{
      ['#planResult','#lastResult','#aroundBody','#askResult'].forEach(function(sel){
        var box=document.querySelector(sel); if(!box) return;
        var mo=new MutationObserver(function(){ setTimeout(function(){ initDataBars(); if(window.__fxScanNumbers) window.__fxScanNumbers(); },40); });
        mo.observe(box,{childList:true,subtree:true});
      });
    }catch(e){}
    // 视图切换后重新扫描（监听 view 显示变化）
    try{
      var mo = new MutationObserver(function(){ setTimeout(scanDynamic, 60); });
      document.querySelectorAll('.view').forEach(function(v){
        mo.observe(v, {attributes:true, attributeFilter:['class']});
      });
    }catch(e){}
  }
  if(document.readyState === 'loading') document.addEventListener('DOMContentLoaded', boot);
  else boot();
})();

