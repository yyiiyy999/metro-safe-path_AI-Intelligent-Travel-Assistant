
(function(){
  "use strict";
  const $ = (s, el=document) => el.querySelector(s);
  const $$ = (s, el=document) => Array.from(el.querySelectorAll(s));
  const esc = (v) => String(v==null?'':v).replace(/[&<>"']/g, c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
  const num = (v) => (v==null||isNaN(v)) ? '—' : Number(v).toLocaleString('zh-CN');
  const pct = (v,d=1) => (v==null||isNaN(v)) ? '—' : (Number(v)*100).toFixed(d)+'%';
  let stationLines = {}, lineById = {}, stationsLoaded = false;
  let ALL_STATIONS = [];
  /* 站名容错：去掉常见后缀/别名，把"春熙路地铁站""春熙路站"映射到标准站名"春熙路" */
  const STATION_ALIAS = {
    '春熙路地铁站':'春熙路','天府广场地铁站':'天府广场','火车北站地铁站':'火车北站',
    '犀浦地铁站':'犀浦','双流机场':'双流机场1航站楼','机场':'双流机场1航站楼',
    '省体育馆':'省体育馆','骡马市':'骡马市'
  };
  function canonicalStation(raw){
    let s=String(raw||'').replace(/[\u3000\s]/g,'').trim();
    if(!s) return String(raw||'').trim();
    if(STATION_ALIAS[s]) return STATION_ALIAS[s];
    if(ALL_STATIONS.indexOf(s)>=0) return s;
    // 去后缀再精确匹配
    const stripped=s.replace(/(地铁站|轻轨站|站|地铁)$/,'');
    if(stripped && stripped!==s){
      if(STATION_ALIAS[stripped]) return STATION_ALIAS[stripped];
      if(ALL_STATIONS.indexOf(stripped)>=0) return stripped;
    }
    // 别名或去后缀后作为子串唯一命中
    const key=STATION_ALIAS[s]||STATION_ALIAS[stripped]||stripped||s;
    const hits=ALL_STATIONS.filter(n=>n.indexOf(key)>=0 || key.indexOf(n)>=0);
    if(hits.length===1) return hits[0];
    return String(raw||'').trim(); // 无法确定则原样交后端判定
  }
  /* ===== 弱网/离线兜底：缓存站点表与最近查询结果，断网显示可用信息而非白屏 ===== */
  const OFFLINE = {
    keyStations:'zhishao.offline.stations',
    keyQuery:'zhishao.offline.lastQuery',
    saveStations(){ try{ localStorage.setItem(this.keyStations, JSON.stringify(ALL_STATIONS)); }catch(e){} },
    loadStations(){ try{ return JSON.parse(localStorage.getItem(this.keyStations)||'[]'); }catch(e){ return []; } },
    saveQuery(p, html){
      try{ localStorage.setItem(this.keyQuery, JSON.stringify({p, html, at:Date.now()})); }catch(e){}
    },
    loadQuery(){ try{ return JSON.parse(localStorage.getItem(this.keyQuery)||'null'); }catch(e){ return null; } },
    online(){ return navigator.onLine !== false; },
    banner(){
      let b=$('#offlineBanner');
      if(!b){
        b=document.createElement('div'); b.id='offlineBanner';
        b.style.cssText='display:none;position:sticky;top:0;z-index:90;background:#fff7ed;color:#9a3412;border-bottom:1px solid #fed7aa;padding:8px 16px;font-size:calc(13px * var(--fs-scale));text-align:center';
        document.body.insertBefore(b, document.body.firstChild);
      }
      return b;
    },
    show(){
      const b=this.banner();
      b.textContent = this.online() ? '' : '当前离线：显示的是上次缓存的结果，联网后可刷新';
      b.style.display = this.online() ? 'none' : 'block';
    }
  };
  function initOffline(){
    OFFLINE.show();
    window.addEventListener('online', ()=>OFFLINE.show());
    window.addEventListener('offline', ()=>OFFLINE.show());
    // 有缓存站点表但接口还没回来时先用缓存填充下拉
    const cached=OFFLINE.loadStations();
    if(cached.length && !ALL_STATIONS.length){ ALL_STATIONS=cached.slice(); }
  }
  function setupStationPicker(names){
    ALL_STATIONS = names.slice();
    OFFLINE.saveStations();
    [['pick-from','from'],['pick-to','to'],['pick-around','aroundStation']].forEach(([wrapId,inputId])=>{
      const wrap=document.getElementById(wrapId), input=document.getElementById(inputId), list=wrap.querySelector('.pick-list');
      if(!wrap||!input||!list) return;
      const render=(kw)=>{
        const q=(kw||'').trim();
        const arr=q ? ALL_STATIONS.filter(n=>n.indexOf(q)>=0) : ALL_STATIONS;
        list.innerHTML='<div class="pick-tip">'+(q?'匹配 '+arr.length+' 站':'共 '+ALL_STATIONS.length+' 站 · 滚动选择或输入筛选')+'</div>'
          + (arr.length? arr.map(n=>`<div class="${n===input.value?'on':''}">${esc(n)}</div>`).join('') : '<div class="pick-tip">无匹配站点</div>');
      };
      input.addEventListener('focus',()=>{ render(input.value); wrap.classList.add('open'); });
      input.addEventListener('input',()=>{ render(input.value); wrap.classList.add('open'); });
      input.addEventListener('blur',()=>{ setTimeout(()=>wrap.classList.remove('open'), 150); });
      list.addEventListener('mousedown', e=>{
        const it=e.target.closest('div'); if(!it || it.classList.contains('pick-tip')) return;
        e.preventDefault(); input.value=it.textContent; wrap.classList.remove('open');
        input.dispatchEvent(new Event('change',{bubbles:true}));
      });
    });
  }
  let currentStops = [], currentPlan = null;

  /* ================= 账号状态 ================= */
  let AUTH_USER = null;   // 当前登录用户；null=未登录
  function authToken(){ try{ return localStorage.getItem('zhishao.token')||''; }catch(e){ return ''; } }
  function setToken(t){ try{ if(t) localStorage.setItem('zhishao.token', t); else localStorage.removeItem('zhishao.token'); }catch(e){} }
  function authHeaders(){
    const h = {'Accept':'application/json'};
    const t = authToken(); if(t) h['X-Auth-Token'] = t;
    return h;
  }
  function isLogged(){ return !!(AUTH_USER && AUTH_USER.id); }

  /* ---- 头像：选择 → canvas 压缩为 160×160 JPEG data URL ---- */
  let PENDING_AVATAR = null;   // 注册弹窗暂存
  function compressAvatar(file, cb){
    if(!file || !/^image\//.test(file.type)) return cb(new Error('请选择图片文件'));
    if(file.size > 8*1024*1024) return cb(new Error('图片过大，请选择 8MB 以内'));
    const reader=new FileReader();
    reader.onerror=()=>cb(new Error('读取图片失败'));
    reader.onload=()=>{
      const img=new Image();
      img.onerror=()=>cb(new Error('图片解析失败'));
      img.onload=()=>{
        try{
          const S=160, c=document.createElement('canvas'); c.width=S; c.height=S;
          const ctx=c.getContext('2d');
          // 居中裁剪为正方形
          const side=Math.min(img.width,img.height);
          const sx=(img.width-side)/2, sy=(img.height-side)/2;
          ctx.drawImage(img,sx,sy,side,side,0,0,S,S);
          cb(null, c.toDataURL('image/jpeg',0.78));
        }catch(e){ cb(e); }
      };
      img.src=reader.result;
    };
    reader.readAsDataURL(file);
  }
  function showAvatarPreview(dataUrl){
    const pv=$('#avPreview'); if(!pv) return;
    pv.innerHTML = dataUrl ? `<img src="${dataUrl}" alt="头像预览"/>` : '+';
    const tip=$('#avTip'); if(tip) tip.textContent = dataUrl ? '已选择，注册后生效（点击可更换）' : '点击选择图片，自动压缩后随账号保存';
  }
  /** 上传头像到服务器（已登录时更换用） */
  async function uploadAvatar(dataUrl){
    const r=await fetch('/api/account/avatar',{method:'POST',headers:Object.assign(authHeaders(),{'Content-Type':'application/json'}),body:JSON.stringify({avatar:dataUrl})});
    const j=await r.json().catch(()=>({}));
    if(!r.ok || (j.code!=null && j.code!==0)) throw new Error(j.msg||('上传失败 HTTP '+r.status));
    return j.data;
  }
  /** 触发选图并压缩 → 回调 dataUrl */
  function pickAvatar(cb){
    const inp=document.createElement('input'); inp.type='file'; inp.accept='image/png,image/jpeg,image/gif,image/webp';
    inp.style.display='none'; document.body.appendChild(inp);
    inp.addEventListener('change',()=>{
      const f=inp.files&&inp.files[0];
      if(!f){ inp.remove(); return; }
      compressAvatar(f,(err,dataUrl)=>{ inp.remove(); if(err) return toast(err.message); cb(dataUrl); });
    });
    inp.click();
  }

  /* ================= 基础 ================= */
  function toast(msg){
    const t = $('#toast'); t.textContent = msg; t.style.display='block';
    clearTimeout(t._h); t._h = setTimeout(()=>t.style.display='none', 3200);
  }
  async function get(url, timeoutMs=60000){
    const ctl = new AbortController();
    const to = setTimeout(()=>ctl.abort(), timeoutMs);
    try{
      const r = await fetch(url, {signal: ctl.signal, headers: authHeaders()});
      const j = await r.json().catch(()=>({}));
      if(!r.ok || (j.code!=null && j.code!==0)) throw new Error(j.msg || ('请求失败 HTTP '+r.status));
      return j.data!==undefined ? j.data : j;
    } finally { clearTimeout(to); }
  }
  async function send(method, url, timeoutMs=10000){
    const ctl = new AbortController();
    const to = setTimeout(()=>ctl.abort(), timeoutMs);
    try{
      const r = await fetch(url, {method, signal: ctl.signal, headers: authHeaders()});
      const j = await r.json().catch(()=>({}));
      if(!r.ok || (j.code!=null && j.code!==0)) throw new Error(j.msg || ('请求失败 HTTP '+r.status));
      return j.data!==undefined ? j.data : j;
    } finally { clearTimeout(to); }
  }
  const post = (url, t=10000)=>send('POST', url, t);
  const del  = (url, t=10000)=>send('DELETE', url, t);
  /* F1 修复：本地时区的 YYYY-MM-DD（不用 toISOString，避免跨日归属错误） */
  function localDateStr(d=new Date()){
    const p=n=>String(n).padStart(2,'0');
    return d.getFullYear()+'-'+p(d.getMonth()+1)+'-'+p(d.getDate());
  }
  /* F3 修复：Enter 触发前先判断输入法组合态，避免中文选词把半截拼音发出去 */
  function onEnter(el, fn){
    if(!el) return;
    el.addEventListener('keydown', e=>{
      if(e.key!=='Enter') return;
      if(e.isComposing || e.keyCode===229) return; // 候选词尚未上屏
      e.preventDefault(); fn(e);
    });
  }
  /* F12 修复：AI 对话改 POST，问题文本不进 URL/日志；后端字段名为 question */
  async function chatPost(p, t=45000){
    const body={};
    body.question = p.q != null ? p.q : p.question;
    ['from','to','date','calendar','sid'].forEach(k=>{ if(p[k]!=null) body[k]=p[k]; });
    return await postJson('/api/ai/chat', body, t);
  }
  async function postJson(url, body, t=10000){
    const ctl=new AbortController(); const to=setTimeout(()=>ctl.abort(), t);
    try{
      const r=await fetch(url,{method:'POST',signal:ctl.signal,
        headers:Object.assign({'Content-Type':'application/json'}, authHeaders()),
        body:JSON.stringify(body)});
      const j=await r.json().catch(()=>({}));
      if(!r.ok || (j.code!=null && j.code!==0)) throw new Error(j.msg||('请求失败 HTTP '+r.status));
      return j.data!==undefined ? j.data : j;
    }finally{ clearTimeout(to); }
  }
  /* 设备 ID：持久化在 localStorage，作为云端个人数据的分区键（无需登录） */
  function deviceId(){
    let id = null;
    try{ id = localStorage.getItem('zhishao.deviceId'); }catch(e){}
    if(!id){
      id = (crypto && crypto.randomUUID) ? crypto.randomUUID()
           : ('d'+Date.now().toString(36)+Math.random().toString(36).slice(2,10));
      try{ localStorage.setItem('zhishao.deviceId', id); }catch(e){}
    }
    return id;
  }
  function hash(s){ let h=0; s=String(s||''); for(let i=0;i<s.length;i++){ h=(h*31+s.charCodeAt(i))>>>0; } return h; }

  /* ================= 登录 / 注册（仅手机号） ================= */
  let AUTH_MODE = 'login';   // login | register

  async function loadCurrentUser(){
    if(!authToken()){ renderAccountBox(); return; }
    try{
      const u = await get('/api/account/me', 8000);
      AUTH_USER = u || null;
    }catch(e){ AUTH_USER = null; setToken(''); }
    renderAccountBox();
  }

  function openAuth(mode, fromFavorite){
    AUTH_MODE = mode || 'login';
    $('#authMask').dataset.fromFavorite = fromFavorite ? '1' : '';
    renderAuthDialog();
    $('#authMask').classList.remove('hidden');
    setTimeout(()=>$('#authId').focus(), 50);
  }
  function closeAuth(){ $('#authMask').classList.add('hidden'); }
  function renderAuthDialog(){
    $('#authId').placeholder = '11 位手机号';
    $('#authHint').textContent = AUTH_MODE==='register'
      ? '用手机号 + 密码注册，无需短信验证码。' : '登录后收藏路线会同步到你的账号，换设备也能查看。';
    $('#authNotice').textContent = AUTH_MODE==='register' ? '创建账号后，收藏与提醒会云端保存，多设备可用。' : '';
    $('#authNick').classList.toggle('hidden', AUTH_MODE!=='register');
    // 头像选择登录/注册都显示；切换模式保留已选图
    $('#avPick').classList.remove('hidden');
    const avTip=$('#avTip');
    if(avTip) avTip.textContent = PENDING_AVATAR ? '已选择，登录/注册后生效（点击可更换）'
      : (AUTH_MODE==='register' ? '点击选择图片，自动压缩后随账号保存' : '点击选择图片，登录后可更换头像');
    $('#authSubmit').textContent = AUTH_MODE==='register' ? '注册并登录' : '登录';
    $('#authTitle').textContent = AUTH_MODE==='register' ? '注册账号' : '登录';
    $('#authSwitch').innerHTML = AUTH_MODE==='register'
      ? '已有账号？<a id="authToLogin">去登录</a>'
      : '还没有账号？<a id="authToReg">立即注册</a>';
    const toReg = $('#authToReg'), toLogin = $('#authToLogin');
    if(toReg) toReg.addEventListener('click', ()=>{ AUTH_MODE='register'; renderAuthDialog(); });
    if(toLogin) toLogin.addEventListener('click', ()=>{ AUTH_MODE='login'; renderAuthDialog(); });
  }

  async function submitAuth(){
    const id = $('#authId').value.trim(), pwd = $('#authPwd').value;
    if(!/^1\d{10}$/.test(id)) return toast('请输入 11 位手机号');
    if(!pwd) return toast('请输入密码');
    const btn = $('#authSubmit'); btn.disabled = true; btn.textContent='请稍候…';
    try{
      const q = new URLSearchParams({provider:'phone', identifier:id, password:pwd});
      if(AUTH_MODE==='register'){
        const nick=$('#authNick').value.trim(); if(nick) q.set('nickname', nick);
        if(PENDING_AVATAR) q.set('avatar', PENDING_AVATAR);
      } else q.set('deviceId', deviceId());
      let data = await post('/api/account/'+(AUTH_MODE==='register'?'register':'login')+'?'+q.toString(), 15000);
      // 注册接口只创建账号、不返回 token；自动再登录一次拿 token，否则"注册成功已自动登录"实际是未登录态
      if(AUTH_MODE==='register' && !data.token){
        const lq=new URLSearchParams({provider:'phone', identifier:id, password:pwd, deviceId:deviceId()});
        data = await post('/api/account/login?'+lq.toString(), 15000);
      }
      AUTH_USER = {id:data.id, provider:data.provider, identifier:data.identifier, nickname:data.nickname, avatar:data.avatar};
      if(data.token) setToken(data.token);
      // 登录模式下若选了头像：登录后调接口更新（注册模式已在注册请求里带头像）
      if(AUTH_MODE!=='register' && PENDING_AVATAR){
        try{ const updated=await uploadAvatar(PENDING_AVATAR); AUTH_USER.avatar=updated; }
        catch(e){ toast('头像更新失败，可到"我的"页点击头像重试'); }
      }
      PENDING_AVATAR=null;
      closeAuth(); renderAccountBox();
      toast(AUTH_MODE==='register' ? '注册成功，已自动登录' : '登录成功');
      // 登录后刷新"我的"页数据（匿名收藏已迁移到账号）
      if($('#view-me') && !$('#view-me').classList.contains('hidden')) renderMe();
      // 若是从收藏/提醒拦截进入的，登录后补做该操作
      const fav = $('#authMask').dataset.fromFavorite;
      const od = $('#authMask').dataset.pendingFav;
      let pending = null;
      try{ pending = JSON.parse($('#authMask').dataset.pendingAction || 'null'); }catch(e){}
      $('#authMask').dataset.fromFavorite = ''; $('#authMask').dataset.pendingFav = '';
      $('#authMask').dataset.pendingAction = '';
      if(fav && od){ const [f,t]=od.split('|'); addFavorite(f,t); }
      else if(pending && pending.type==='reminder'){ addReminder(pending.time, pending.from, pending.to, true); }
    }catch(e){ toast(e.message||'操作失败'); }
    finally{ btn.disabled=false; btn.textContent = AUTH_MODE==='register'?'注册并登录':'登录'; }
  }

  async function doLogout(){
    try{ await post('/api/account/logout', 6000); }catch(e){}
    AUTH_USER = null; setToken('');
    renderAccountBox(); renderMe();
    toast('已退出登录');
  }

  function renderAccountBox(){
    const el = $('#accountBox'); if(!el) return;
    if(isLogged()){
      const av = AUTH_USER.avatar
        ? `<img class="av-avatar" id="meAvatar" src="${AUTH_USER.avatar}" alt="头像" title="点击更换头像"/>`
        : `<span class="av-avatar-ph" id="meAvatar" title="点击设置头像">${esc((AUTH_USER.nickname||'用')[0])}</span>`;
      el.innerHTML = `<div class="me-row" style="justify-content:space-between">
        <span class="me-user">${av}<span class="me-user-info"><b>${esc(AUTH_USER.nickname||'用户')}</b><br/><span class="note">手机号 · ${esc(AUTH_USER.identifier)}</span></span></span>
        <button class="btn ghost sm" id="logoutBtn">退出登录</button></div>`;
      const lb = $('#logoutBtn'); if(lb) lb.addEventListener('click', doLogout);
      const avEl = $('#meAvatar'); if(avEl) avEl.addEventListener('click',()=>{
        pickAvatar(async (dataUrl)=>{
          try{
            const updated=await uploadAvatar(dataUrl);
            AUTH_USER.avatar=updated; renderAccountBox(); toast('头像已更新');
          }catch(e){ toast(e.message||'头像更新失败'); }
        });
      });
    }else{
      el.innerHTML = `<div class="me-row" style="justify-content:space-between">
        <span class="note">未登录 · 收藏仅保存在本机，登录后云端同步</span>
        <button class="btn sm" id="meLoginBtn">登录 / 注册</button></div>`;
      const ml = $('#meLoginBtn'); if(ml) ml.addEventListener('click', ()=>openAuth('login'));
    }
    const topBtn = $('#loginBtn');
    if(topBtn){
      if(isLogged()){
        const label=(AUTH_USER.nickname||'我')[0];
        topBtn.classList.add('avatar-btn');
        topBtn.classList.remove('login-btn-text');
        topBtn.innerHTML = AUTH_USER.avatar
          ? `<img src="${AUTH_USER.avatar}" alt="头像" title="${esc(AUTH_USER.nickname||'我的账号')}"/>`
          : esc(label);
        topBtn.title = esc(AUTH_USER.nickname||'我的账号');
      }else{
        topBtn.classList.remove('avatar-btn');
        topBtn.textContent = '登录 / 注册';
        topBtn.title = '';
      }
    }
  }

  /* 收藏前拦截：未登录弹注册框 */
  function requireAuthForFavorite(from, to){
    if(isLogged()) return true;
    $('#authMask').dataset.fromFavorite = '1';
    $('#authMask').dataset.pendingFav = from+'|'+to;
    openAuth('register', true);
    toast('先登录或注册账号，才能收藏路线');
    return false;
  }

  /* ================= 视图切换 ================= */
  function showView(name){
    $$('.view').forEach(v=>v.classList.add('hidden'));
    const el = $('#view-'+name); if(el) el.classList.remove('hidden');
    $$('#tabs a').forEach(a=>a.classList.toggle('active', a.dataset.view===name));
    $$('#tabbar a').forEach(a=>a.classList.toggle('on', a.dataset.view===name));
    window.scrollTo({top:0, behavior:'smooth'});
    if(name==='me') renderMe();
    if(name==='digest') loadDigest();
  }
  $$('#tabs a').forEach(a=>a.addEventListener('click', ()=>showView(a.dataset.view)));
  $$('#tabbar a').forEach(a=>a.addEventListener('click', ()=>showView(a.dataset.view)));
  $$('[data-go]').forEach(a=>a.addEventListener('click', ()=>{
    showView(a.dataset.go);
    if(a.dataset.sub==='crowd') setTimeout(()=>$('#aroundBody').scrollIntoView({behavior:'smooth'}),150);
  }));

  /* ================= 主题 ================= */
  function applyTheme(dark){
    document.body.classList.toggle('dark', dark);
    $('#themeBtn').innerHTML = dark ? '<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round"><circle cx="12" cy="12" r="4"/><path d="M12 2v2.5M12 19.5V22M4.2 4.2l1.8 1.8M18 18l1.8 1.8M2 12h2.5M19.5 12H22M4.2 19.8L6 18M18 6l1.8-1.8"/></svg>' : '<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round"><path d="M20 14.5A8.2 8.2 0 019.5 4 8.5 8.5 0 1020 14.5z"/></svg>';
    localStorage.setItem('zhishao.theme', dark ? 'dark' : 'light');
  }
  function initTheme(){
    let t = localStorage.getItem('zhishao.theme');
    if(!t) t = (window.matchMedia && matchMedia('(prefers-color-scheme: dark)').matches) ? 'dark' : 'light';
    applyTheme(t==='dark');
  }
  $('#themeBtn').addEventListener('click', ()=>applyTheme(!document.body.classList.contains('dark')));

  /* ================= 模拟数据模块（确认后接真实接口） ================= */
  const MOCK = {
    weather:{text:'阴转小雨 11–16℃', tip:'夜间有雨，出门记得带伞，站台口地面湿滑注意脚下。'},
    notices:[
      {t:'11 月 12 日起 3 号线周一至周五延长运营 30 分钟', d:'2026-11-10', tag:'运营调整'},
      {t:'1 号线韦家碾—升仙湖段本周六 23:00 后提前收车', d:'2026-11-09', tag:'施工停运'},
      {t:'春熙路站 C 口扶梯检修，请走 D 口进出', d:'2026-11-08', tag:'设施维护'},
      {t:'成都东站夜间打车需求大，建议优先选择地铁末班车', d:'2026-11-07', tag:'出行提示'},
    ],
    tips:[
      ['换乘别掐太紧','换乘按站内步行 3–8 分钟估算，赶时间的话把「安检余量」调到 3 分钟以上更稳。'],
      ['终点站不一定是你要去的方向','同一条线有全程车和区间车，上车前先看车厢屏幕的「下一站 / 终点站」。'],
      ['回库车会照常显示在 APP 里','它们看着更晚，但不载客。智哨已经帮你把它们过滤掉了。'],
      ['错过末班车先别慌','看结果页的「赶不上怎么办」：邻近站、打车估算都在里面。'],
      ['首班车通常 6:00–6:30','凌晨到达机场/车站，可以先查首班车，别在站里干等。'],
    ],
    lines:[
      {num:'1号线', first:'06:10', last:'23:30'},
      {num:'2号线', first:'06:10', last:'23:00'},
      {num:'3号线', first:'06:15', last:'23:30'},
      {num:'4号线', first:'06:10', last:'23:00'},
      {num:'5号线', first:'06:10', last:'22:45'},
      {num:'7号线(环线)', first:'06:00', last:'23:05'},
      {num:'10号线', first:'06:00', last:'23:00'},
      {num:'18号线', first:'06:00', last:'23:30'},
    ],
    facilitySeeds:['无障碍电梯位于站厅 B 口','卫生间在付费区站台层，靠近车尾方向','客服中心在站厅非付费区中部','AED 设备挂在客服中心旁','母婴室在站厅 A 口侧','便利店位于站厅 C 口外侧'],
    pois:['便利店','药店','24h 便利店','快餐','咖啡','酒店','银行 ATM'],
    fareOf(from,to,minutes){
      // 有真实耗时就用耗时粗估（比按站名哈希猜里程可信），否则退回占位里程
      if(minutes!=null && !isNaN(minutes)){
        const fee = Math.min(8, 2 + Math.max(0, Math.ceil((Number(minutes)-6)/9)));
        return {km:null, fee, note:'按本次行程耗时粗估（起步 2 元、每约 9 分钟加 1 元，8 元封顶），实际以闸机扣费为准。'};
      }
      const h = hash(from+'>'+to);
      const km = 4 + (h % 28);
      let fee = 2;
      if(km>4) fee += Math.min(5, Math.ceil((km-4)/4));
      return {km, fee, note:'按成都地铁计价规则估算（2 元起步、按里程递增），以实际闸机扣费为准。'};
    },
    crowdOf(st){
      const h = hash(st); const base = h%5;
      return Array.from({length:18},(_,i)=>{  // 6:00–23:00
        const hour = i+6;
        let v = 30 + Math.round(45*Math.sin((hour-6)/17*Math.PI)) + ((h>>i)%3)*6 - base*3;
        if(hour>=8&&hour<=9 || hour>=18&&hour<=19) v += 22;
        if(hour>=22) v = Math.max(8, v-25);
        return Math.max(6, Math.min(100, v));
      });
    },
    nightBus(from){
      const h = hash(from);
      return {line:'夜班 N'+(1+h%8)+'0'+(h%9), wait:5+h%15, to:'市中心方向', note:'夜班公交约 20–40 分钟一班，站点通常在地铁口 200 米内。'};
    }
  };

  /* ================= 弹窗 ================= */
  function openModal(title, html){
    $('#mTitle').textContent = title; $('#mBody').innerHTML = html;
    $('#modalMask').classList.remove('hidden');
  }
  // 真实地图设置按钮（地图卡片动态生成，用事件委托绑定一次）
  document.addEventListener('click', e=>{ if(e.target && e.target.id==='mapKeyBtn'){ openMapKeySetting(); } });
  $('#mClose').addEventListener('click', ()=>$('#modalMask').classList.add('hidden'));
  $('#modalMask').addEventListener('click', e=>{ if(e.target===$('#modalMask')) $('#modalMask').classList.add('hidden'); });
  /* 账号弹窗事件 */
  $('#loginBtn').addEventListener('click', ()=>{ if(isLogged()) showView('me'); else openAuth('login'); });
  $('#authClose').addEventListener('click', closeAuth);
  $('#authMask').addEventListener('click', e=>{ if(e.target===$('#authMask')) closeAuth(); });
  $('#authSubmit').addEventListener('click', submitAuth);
  // 注册弹窗头像选择 → 压缩 → 暂存 + 预览
  const avFile=$('#avFile'); if(avFile) avFile.addEventListener('change',()=>{
    const f=avFile.files&&avFile.files[0]; if(!f) return;
    compressAvatar(f,(err,dataUrl)=>{
      avFile.value=''; if(err) return toast(err.message);
      PENDING_AVATAR=dataUrl; showAvatarPreview(dataUrl);
    });
  });
  ['authId','authPwd','authNick'].forEach(id=>onEnter($('#'+id), submitAuth));
  $('#aboutMore').addEventListener('click', ()=>openModal('技术架构与数据说明', `
    <div class="note" style="font-size:calc(13px * var(--fs-scale))">
      <b style="color:var(--ink)">真实能力（后端接口驱动）</b><br/>
      · 末班车可达性判定：逐车次校验真实停靠序列，随机森林模型过滤回库车 / 调试车<br/>
      · 跨线换乘：目标车次锁定反推，换乘接续时间取自站间换乘表<br/>
      · 最晚出门反推 + 出门倒计时 + 赶不上时的兜底方案<br/>
      · AI 问答：意图解析 + 接口编排，未配置大模型时自动降级为规则解析<br/>
      · 可信度分级：每个结论标注时刻来源（实测 / 推导 / 估算）<br/><br/>
      <b style="color:var(--ink)">车站服务接口（后端已上线）</b><br/>
      · 首末班时刻速查 / 车站线路归属 / 换乘接续时间 —— 来自官方时刻数据（REAL）<br/>
      · 票价 —— 配置高德 Key 后返回真实票价与里程（REAL）；未配置时降级为站序估算（ESTIMATED）<br/>
      · 运营公告 —— 成都轨道集团官网真实公告（可跳转官网原文）<br/>      · 失物招领指引 —— 通用流程说明<br/><br/>
      <b style="color:var(--ink)">天气与运营状态（接口实时计算）</b><br/>
      · 实时天气 —— 后端代理公共气象接口（零 Key），带缓存与降级，basis=REAL<br/>
      · 运营状态 —— 按当前时刻与运营时段真实计算，basis=SCHEDULE_RULE<br/><br/>
      <b style="color:var(--ink)">个人数据（云端持久化）</b><br/>
      · 收藏路线与出门提醒 —— 后端接口 + MySQL 保存，带本地缓存降级<br/>
      · 已登录：按手机号账号保存，换设备登录同一账号即可同步；未登录：按本机设备临时保存，登录后自动迁移到账号，清浏览器数据会丢失<br/><br/>
      <b style="color:var(--ink)">确定性推演（SIMULATED，暂无公开数据源）</b><br/>
      · 站内设施 / 出口信息 / 拥挤度 / 夜间接驳 / 周边 POI —— 后端接口下发，站内设施与出入口取自站名规则推演；接入 AFC 客流 / 地图 POI 后可无感替换<br/><br/>
      <b style="color:var(--ink)">技术栈</b>：Java 17 · Spring Boot 3.3 · MyBatis · MySQL 8 · MongoDB · RandomForest×200
    </div>`));

  /* ================= 首页 ================= */
  function renderGreet(){
    const now = new Date();
    const h = now.getHours();
    const hello = h<5?'夜深了':h<9?'早上好':h<12?'上午好':h<14?'中午好':h<18?'下午好':h<23?'晚上好':'夜深了';
    $('#greetText').textContent = hello + '，要回家还是出门？';
    const wd = '日一二三四五六'[now.getDay()];
    $('#greetDate').textContent = `${now.getFullYear()} 年 ${now.getMonth()+1} 月 ${now.getDate()} 日　星期${wd}`;
    $('#wxChip').textContent = '成都 · 天气查询中…';   // 加载态，随后用真实天气覆盖
    $('#wxChip').title = '正在获取实况天气';
    loadWeather();
    if($('#prefNight').checked && h>=23 && !document.body.classList.contains('dark')) applyTheme(true);
  }
  /* 真实天气：后端接口（零Key，带缓存/降级），按用户定位查询，失败回退成都 */
  let weatherLoaded = false;
  function paintWeather(w){
    if(!w || !w.text) return false;
    const city = w.located ? (w.city||'当前位置') : (w.city||'成都');
    // 城市名直接显示在标签上（定位到北京时显示「北京 · xxx」）
    $('#wxChip').textContent = city + ' · ' + w.text;
    $('#wxChip').title = city + ' · ' + (w.tip||'')
      + (w.tempRange?`（今日 ${w.tempRange}）`:'') + (w.stale?'\n（缓存数据）':'');
    $('#wxChip').dataset.city = city;
    if(w.basisNote) $('#wxChip').dataset.basis = w.basisNote;
    weatherLoaded = true;
    return true;
  }
  function loadWeather(){
    if(weatherLoaded) return;
    // 先尝试浏览器定位（仅 HTTPS / localhost 可用）；拿到坐标按位置查询
    let done = false;
    const finish = (w)=>{ if(!done && paintWeather(w)) done = true; };
    const fallback = async ()=>{
      try{ finish(await get('/api/weather', 10000)); }
      catch(e){ if(!done){ $('#wxChip').textContent='成都 · 天气暂不可用'; $('#wxChip').title='天气服务暂时不可用，稍后刷新重试'; } }
    };
    if(navigator.geolocation && navigator.geolocation.getCurrentPosition){
      try{
        navigator.geolocation.getCurrentPosition(async (pos)=>{
          const lat = pos.coords.latitude, lon = pos.coords.longitude;
          try{ finish(await get('/api/weather?lat='+lat+'&lon='+lon, 8000)); }
          catch(e){ await fallback(); }
        }, ()=>{ fallback(); }, {enableHighAccuracy:false, timeout:3000, maximumAge:10*60*1000});
      }catch(e){ fallback(); }
      // 定位超时/拒绝时快速兜底：3.5 秒内若还没结果，用默认城市（与"我的"页一致）
      setTimeout(()=>{ if(!done) fallback(); }, 3500);
    } else {
      fallback();
    }
  }
  let NOTICE_CACHE = null;
  async function renderNotices(){
    const txt=$('#noticeTxt'); if(!txt) return;
    txt.onclick = ()=>openNotices();
    const more=$('#noticeMore'); if(more) more.onclick = ()=>openNotices();
    try{
      const list = await get('/api/announcements', 8000);
      NOTICE_CACHE = list||[];
      const n = NOTICE_CACHE[0];
      txt.textContent = n ? `【${n.type||'公告'}】${n.title}${n.date?'（'+n.date+'）':''}` : '暂无最新运营公告';
    }catch(e){
      const n = MOCK.notices[0];
      txt.textContent = `【${n.tag}】${n.t}（${n.d}）`;
    }
  }
  async function openNotices(){
    openModal('运营公告', '<div class="note">加载中…</div>');
    let list = NOTICE_CACHE;
    if(!list){ try{ list = await get('/api/announcements', 8000); NOTICE_CACHE=list||[]; }catch(e){} }
    if(list && list.length){
      const isLive = list[0] && list[0].basis==='REAL_LIVE';
      const sorted = list.slice().sort((a,b)=>String(b.date||'').localeCompare(String(a.date||'')));
      const rows = sorted.map(n=>`
        <div class="notice-card">
          <div class="notice-meta"><span class="tag">${esc(n.type||'公告')}</span>${n.date?`<span class="date">${esc(n.date)}</span>`:''}${n.basis==='REAL_LIVE'?'<span class="badge ok" style="font-size:calc(10px * var(--fs-scale))">实时</span>':n.basis==='REAL'?'<span class="badge ok" style="font-size:calc(10px * var(--fs-scale))">官方</span>':''}</div>
          <div class="notice-title">${esc(n.title||'')}</div>
          ${n.summary?`<div class="notice-summary">${esc(n.summary)}</div>`:''}
          ${n.url?`<a class="notice-link" href="${esc(n.url)}" target="_blank" rel="noopener">查看官网原文 ›</a>`:''}
        </div>`).join('');
      const note = (list[0]&&list[0].sourceNote) || '公告来自成都轨道交通集团官网（chengdurail.com），点击「查看官网原文」核对最新发布内容。';
      openModal('运营公告', `<div class="notice-list">${rows}</div>
        <div class="note" style="margin-top:12px"><span class="badge ${isLive?'ok':'muted'}" style="font-size:calc(10px * var(--fs-scale))">${isLive?'实时抓取':'官方消息'}</span> ${esc(note)}</div>`);
    }else{
      openModal('运营公告', MOCK.notices.map(n=>`
        <div class="hot-row"><div><b>${esc(n.t)}</b><div class="note" style="margin-top:2px">${esc(n.d)} · ${esc(n.tag)}</div></div></div>`).join('')
        + '<div class="note" style="margin-top:10px"><span class="mock-flag">模拟数据</span> 官方公告服务暂不可用，显示本地缓存内容。</div>');
    }
  }
  /* ============ 失物互助频道（实名制，按地铁线路） ============ */
  const LF_STATE={ line:null, lastId:0, poll:null, myId:null };
  const LF_KIND={lost:'寻物',found:'招领',help:'互助'};
  function lfModal(title, html){
    openModal(title, html);
    const box=$('#modalMask .modal'); if(box) box.classList.add('lf-modal');
  }
  function lfStopPoll(){ if(LF_STATE.poll){ clearInterval(LF_STATE.poll); LF_STATE.poll=null; } }

  /** 失物互助主入口：未登录引导登录 → 未实名引导登记 → 频道列表 */
  function lfNeedLogin(msg){
    // 本地登录态可能失效，清掉缓存并引导重新登录
    AUTH_USER=null; setToken(''); renderAccountBox();
    lfModal('失物互助 · 需要登录', `<div class="note" style="font-size:calc(13px * var(--fs-scale));line-height:1.9">
        ${msg?esc(msg)+'<br/>':''}失物互助频道需要<b>注册并登录账号</b>后才能进入，且需完成<b>实名登记</b>才能发言——这样才能保证互助信息真实可信、彼此负责。</div>
        <div style="text-align:center;margin-top:16px"><button class="btn" id="lfLoginBtn">去登录 / 注册</button></div>`);
    const b=$('#lfLoginBtn'); if(b) b.addEventListener('click',()=>{ $('#modalMask').classList.add('hidden'); openAuth('login'); });
  }
  async function loadOfficialLostFound(){
    const box=$('#lfOffList'), badge=$('#lfOffBadge'), note=$('#lfOffNote');
    if(!box) return;
    try{
      const d=await get('/api/lf/official',10000);
      if(!d){ box.innerHTML='<div class="note">官方失物暂不可用</div>'; if(badge) badge.textContent='暂不可用'; return; }
      const items=d.items||[];
      if(badge){ badge.textContent=(d.basis==='REAL_LIVE'?'实时 · ':'快照 · ')+items.length+' 条'; badge.className='badge '+(d.basis==='REAL_LIVE'?'ok':'muted'); }
      if(!items.length){ box.innerHTML='<div class="note">官网暂无最新失物记录</div>'; }
      else{
        // 保留原来的列表样式（物品名 + 地点·时间·状态），整块可点击跳官网
        box.innerHTML=items.slice(0,20).map(it=>{
          const title=esc(String(it.title||'').replace(/^【官方】/,''));
          const place=esc(it.pickplace||''), time=esc(it.picktime||''), status=esc(it.status||'');
          return '<div class="fav-row" style="align-items:flex-start;gap:10px;padding:8px 0;border-bottom:1px solid var(--line)">'
            + '<div style="flex:1;min-width:0"><b style="font-size:calc(13px * var(--fs-scale))">'+title+'</b>'
            + '<div class="muted" style="font-size:calc(11px * var(--fs-scale))">'+place+(time?' · '+time:'')+(status?' · '+status:'')+'</div></div></div>';
        }).join('');
      }
      if(note) note.textContent=(d.basis==='REAL_LIVE'?'实时抓取':'快照')+' · '+esc(d.note||'')+'（更新于 '+esc(d.updatedAt||'')+'）';
    }catch(e){
      box.innerHTML='<div class="note">官方失物服务暂不可用，请访问官网或致电 028-61638000。</div>';
      if(badge) badge.textContent='暂不可用';
    }
    // 整张卡片可点击跳转官网（标题/列表/空白区均可触发），避免内部链接与卡片重复弹窗
    const card=$('#lfOffCard');
    if(card && !card.dataset.bound){
      card.dataset.bound='1';
      const OFF='https://www.chengdurail.com/kf_swl.jsp?urltype=tree.TreeTempUrl&wbtreeid=1791';
      card.addEventListener('click',e=>{ window.open(OFF,'_blank','noopener'); });
      card.addEventListener('keydown',e=>{ if(e.key==='Enter'||e.key===' '){ e.preventDefault(); window.open(OFF,'_blank','noopener'); } });
    }
  }
  async function openLFRoom(){
    lfModal('失物互助 · 线路频道', '<div class="note">加载频道中…</div>');
    let d;
    try{ d=await get('/api/lf/channels',10000); }
    catch(e){ lfModal('失物互助', '<div class="note">频道加载失败：'+esc(e.message||'')+'</div>'); return; }
    // 以服务端返回为准判断登录态，避免本地缓存与后端 token 不一致
    if(!d.loggedIn){ lfNeedLogin(); return; }
    if(!d.verified){ lfVerifyForm(); return; }
    renderLFChannels(d);
  }

  /** 实名登记（模拟）表单 */
  function lfVerifyForm(){
    lfModal('失物互助 · 实名登记', `<div class="lf-verify">
      <div class="note" style="font-size:calc(12.5px * var(--fs-scale));line-height:1.8;margin-bottom:14px">
        为让寻物/招领信息真实可信，发言前需完成实名登记。此处为<b>模拟实名</b>：仅校验格式，身份证号脱敏保存（前6后4），不会展示完整号码，也不做公安系统核验。</div>
      <label style="font-size:calc(13px * var(--fs-scale));font-weight:700">真实姓名</label>
      <input id="lfRealName" maxlength="20" placeholder="请输入真实姓名（2–20 位中文）" />
      <label style="font-size:calc(13px * var(--fs-scale));font-weight:700">身份证号</label>
      <input id="lfIdNo" maxlength="18" placeholder="18 位身份证号（仅校验格式，脱敏存储）" />
      <div style="display:flex;gap:8px;justify-content:flex-end;margin-top:8px">
        <button class="btn ghost sm" id="lfVerifyCancel">暂不登记</button>
        <button class="btn sm" id="lfVerifyOk">提交实名</button>
      </div>
      <div class="note" style="margin-top:12px;font-size:calc(11px * var(--fs-scale))">实名信息仅用于本互助频道的发言身份标识，可随时退出频道；请妥善保管个人信息。</div>
    </div>`);
    $('#lfVerifyCancel').addEventListener('click',()=>$('#modalMask').classList.add('hidden'));
    $('#lfVerifyOk').addEventListener('click',async()=>{
      const rn=$('#lfRealName').value.trim(), idn=$('#lfIdNo').value.trim();
      const btn=$('#lfVerifyOk'); btn.disabled=true;
      try{
        await post('/api/lf/verify?'+new URLSearchParams({realName:rn,idNo:idn}).toString(),10000);
        toast('实名登记成功（模拟）');
        const d=await get('/api/lf/channels',10000); renderLFChannels(d);
      }catch(e){
        const m=e.message||'实名失败';
        if(/登录|token|过期|401/i.test(m)){ lfNeedLogin(m); return; }
        toast(m);
      }
      finally{ btn.disabled=false; }
    });
  }

  /** 渲染线路频道网格 */
  function renderLFChannels(d){
    const cards=(d.channels||[]).map(c=>`
      <button class="lf-ch ${c.joined?'joined':''}" data-line="${esc(c.key)}">
        <div class="top"><span class="bar" style="background:${c.color}"></span>${esc(c.name)}</div>
        <div class="meta">${c.members||0} 人加入 ${c.joined?'<span class="joined-tag">· 已加入</span>':''}</div>
      </button>`).join('');
    lfModal('失物互助 · 线路频道', `<div class="note" style="font-size:calc(12.5px * var(--fs-scale));line-height:1.7;margin-bottom:12px">
      按线路进入互助频道，发布<b>寻物启事</b>或<b>失物招领</b>，帮他人也帮自己。加入后可随时退出。当前实名：<b>${esc((d.realname&&d.realname.realName)||'')}</b></div>
      <div class="lf-channels">${cards}</div>
      <div class="note" style="margin-top:12px;font-size:calc(11px * var(--fs-scale))">频道内所有发言均显示实名（脱敏），仅限已实名注册用户参与。</div>`);
    document.querySelectorAll('.lf-ch').forEach(b=>b.addEventListener('click',()=>openLFChannel(b.dataset.line,b.classList.contains('joined'))));
  }

  /** 进入某线路频道；未加入则先加入 */
  /** 进入线路频道：改为论坛帖子列表 */
  async function openLFChannel(line, joined){
    lfModal('失物互助 · '+line+'号线', '<div class="note">进入频道中…</div>');
    try{
      if(!joined) await post('/api/lf/join?'+new URLSearchParams({line}).toString(),10000);
      LF_STATE.line=line;
      const d=await get('/api/lf/posts?'+new URLSearchParams({line,kind:'all',page:1,size:30}).toString(),10000);
      renderLFForum(line,d,'all');
    }catch(e){ toast(e.message||'进入频道失败'); renderLFChannels(await get('/api/lf/channels',10000)); }
  }

  /** 论坛帖子列表页 */
  function renderLFForum(line,d,kind){
    const posts=d.posts||[];
    const rows=posts.length?posts.map(p=>`
      <div class="lf-post" data-id="${p.id}">
        ${p.cover?`<img class="thumb" src="/api/lf/media/${encodeURIComponent(p.cover)}" alt="封面"/>`:''}
        <div class="body">
          <div class="ptitle">${esc(p.title)}</div>
          <div class="pexcerpt">${esc(p.excerpt||'')}</div>
          <div class="pmeta">
            <span class="kind ${esc(p.kind)}">${LF_KIND[p.kind]||'互助'}</span>
            <span>${esc(p.realName)}</span><span>${esc(p.createdAt||'')}</span>
            <span>💬 ${p.replyCount||0}</span><span>👁 ${p.viewCount||0}</span>
            ${p.mediaCount?`<span>📎 ${p.mediaCount}</span>`:''}
          </div>
        </div>
      </div>`).join(''):'<div class="lf-empty">还没有帖子，点上方「发新帖」发布第一条寻物/招领吧</div>';
    lfModal('失物互助 · '+line+'号线', `<div class="lf-room-head">
        <span style="font-weight:800">${esc(line)}号线互助论坛 · ${d.total||0} 帖</span>
        <span><button class="btn ghost sm" id="lfBack">← 频道列表</button> <button class="btn ghost sm" id="lfLeave">退出该频道</button></span>
      </div>
      <button class="lf-newpost" id="lfNewPost">＋ 发新帖（支持图片 / 视频 / 表情）</button>
      <div class="lf-filter" id="lfFilter">
        <button data-k="all" class="${kind==='all'?'on':''}">全部</button>
        <button data-k="lost" class="${kind==='lost'?'on':''}">寻物启事</button>
        <button data-k="found" class="${kind==='found'?'on':''}">失物招领</button>
        <button data-k="help" class="${kind==='help'?'on':''}">互助消息</button>
      </div>
      <div class="lf-posts" id="lfPosts">${rows}</div>`);
    $('#lfBack').addEventListener('click',async()=>{ renderLFChannels(await get('/api/lf/channels',10000)); });
    $('#lfLeave').addEventListener('click',async()=>{
      try{ await post('/api/lf/leave?'+new URLSearchParams({line}).toString(),10000); toast('已退出该频道'); renderLFChannels(await get('/api/lf/channels',10000)); }
      catch(e){ toast(e.message||'退出失败'); }
    });
    $('#lfNewPost').addEventListener('click',()=>openLFNewPost(line));
    document.querySelectorAll('#lfFilter button').forEach(b=>b.addEventListener('click',async()=>{
      const k=b.dataset.k;
      try{ const dd=await get('/api/lf/posts?'+new URLSearchParams({line,kind:k,page:1,size:30}).toString(),10000); renderLFForum(line,dd,k); }
      catch(e){ toast(e.message||'加载失败'); }
    }));
    document.querySelectorAll('.lf-post').forEach(el=>el.addEventListener('click',()=>openLFPostDetail(el.dataset.id)));
  }

  /** 发新帖表单：标题 + 类型 + 正文(emoji) + 图片/视频附件 */
  const LF_EMOJI=['😀','😂','🥹','😍','😭','😡','👍','👎','🙏','💪','👀','🔍','🎒','📱','🔑','👕','👟','💳','📚','🚇','⚠️','❤️','✅','❓','🙌','🤝'];
  function openLFNewPost(line){
    lfModal('发新帖 · '+line+'号线', `<div class="lf-form">
      <label>帖子类型</label>
      <select id="npKind"><option value="lost">寻物启事</option><option value="found">失物招领</option><option value="help" selected>互助消息</option></select>
      <label>标题</label>
      <input type="text" id="npTitle" maxlength="120" placeholder="一句话说清楚，如：捡到黑色双肩包 / 寻蓝色保温杯" />
      <label>正文</label>
      <textarea id="npContent" maxlength="4000" placeholder="详细描述物品特征、遗失/捡到的地点和时间、联系方式…"></textarea>
      <div class="lf-emoji" id="npEmoji">${LF_EMOJI.map(e=>`<button type="button" data-e="${e}">${e}</button>`).join('')}</div>
      <label>图片 / 视频（可选，图片≤30MB/个）</label>
      <input type="file" id="npFiles" accept="image/*,video/*" multiple style="font-size:calc(12px * var(--fs-scale))" />
      <div class="lf-attach" id="npAttach"></div>
      <div style="display:flex;gap:8px;justify-content:flex-end;margin-top:14px">
        <button class="btn ghost sm" id="npCancel">取消</button>
        <button class="btn sm" id="npSubmit">发布帖子</button>
      </div>
    </div>`);
    let files=[];
    document.querySelectorAll('#npEmoji button').forEach(b=>b.addEventListener('click',()=>{
      const ta=$('#npContent'); ta.value += b.dataset.e; ta.focus();
    }));
    $('#npFiles').addEventListener('change',e=>{
      files=Array.from(e.target.files||[]);
      const box=$('#npAttach'); box.innerHTML='';
      files.forEach((f,i)=>{
        const d=document.createElement('div'); d.className='att';
        const url=URL.createObjectURL(f);
        d.innerHTML = f.type.startsWith('video/') ? `<video src="${url}" muted></video>` : `<img src="${url}" alt="预览"/>`;
        d.innerHTML += `<span class="rm" data-i="${i}">×</span>`;
        box.appendChild(d);
      });
      box.querySelectorAll('.rm').forEach(r=>r.addEventListener('click',()=>{
        files.splice(Number(r.dataset.i),1); r.closest('.att').remove();
      }));
    });
    $('#npCancel').addEventListener('click',()=>renderLFForum(line,{posts:[],total:0},'all'));
    $('#npSubmit').addEventListener('click',async()=>{
      const title=$('#npTitle').value.trim(), content=$('#npContent').value.trim(), kind=$('#npKind').value;
      if(!title) return toast('请输入标题'); if(!content) return toast('请输入正文');
      const btn=$('#npSubmit'); btn.disabled=true; btn.textContent='发布中…';
      try{
        const fd=new FormData(); fd.append('line',line); fd.append('kind',kind); fd.append('title',title); fd.append('content',content);
        files.forEach(f=>fd.append('files',f));
        const r=await fetch('/api/lf/post',{method:'POST',headers:authHeaders(),body:fd});
        const j=await r.json().catch(()=>({}));
        if(!r.ok || (j.code!=null&&j.code!==0)) throw new Error(j.msg||('发布失败 HTTP '+r.status));
        toast('发布成功');
        const d=await get('/api/lf/posts?'+new URLSearchParams({line,kind:'all',page:1,size:30}).toString(),10000);
        renderLFForum(line,d,'all');
      }catch(e){ toast(e.message||'发布失败'); }
      finally{ btn.disabled=false; btn.textContent='发布帖子'; }
    });
  }

  /** 帖子详情：正文 + 图/视频 + 回复 */
  async function openLFPostDetail(id){
    lfModal('帖子详情', '<div class="note">加载中…</div>');
    let d;
    try{ d=await get('/api/lf/post?id='+id,10000); }
    catch(e){ toast(e.message||'加载失败'); return; }
    // 官方帖子：不在本地展示完整内容，直接跳官网核对（与其他官方信息口径一致）
    if(String(d.realName||'')==='成都轨道集团'){
      $('#modalMask').classList.add('hidden');
      window.open('https://www.chengdurail.com/kf_swl.jsp?urltype=tree.TreeTempUrl&wbtreeid=1791','_blank','noopener');
      toast('已前往官网核对失物详情');
      return;
    }
    const media=d.media||[];
    const mediaHtml=media.map(m=>m.mediaType==='video'
      ? `<video src="/api/lf/media/${encodeURIComponent(m.fileName)}" controls></video>`
      : `<img src="/api/lf/media/${encodeURIComponent(m.fileName)}" alt="附件"/>`).join('');
    const replies=d.replies||[];
    const replyHtml=replies.length?replies.map(r=>`<div class="lf-reply"><div class="rh"><b>${esc(r.realName)}</b>${r.userId===d.userId?'<span class="badge" style="font-size:calc(9px * var(--fs-scale))">我</span>':''}<span class="time">${esc(r.createdAt||'')}</span></div><div>${esc(r.content)}</div></div>`).join(''):'<div class="note">暂无回复，来说两句吧</div>';
    const kindName=LF_KIND[d.kind]||'互助';
    lfModal('帖子详情', `<div style="margin-bottom:6px"><span class="kind ${esc(d.kind)}" style="font-size:calc(10px * var(--fs-scale));font-weight:800;padding:2px 8px;border-radius:5px;color:#fff;background:${d.kind==='lost'?'#d64545':d.kind==='found'?'#1f9d55':'#5B5BD6'}">${kindName}</span></div>
      <div class="lf-detail-title">${esc(d.title)}</div>
      <div class="note" style="font-size:calc(11px * var(--fs-scale))">${esc(d.realName)} · ${esc(d.createdAt||'')} · 👁 ${d.viewCount||0}</div>
      <div class="lf-detail-body">${esc(d.content)}</div>
      ${mediaHtml?`<div class="lf-media-grid">${mediaHtml}</div>`:''}
      <div class="lf-replies"><b style="font-size:calc(13px * var(--fs-scale))">回复（${replies.length}）</b>${replyHtml}
        <div style="display:flex;gap:8px;margin-top:10px">
          <input type="text" id="rpContent" maxlength="1000" placeholder="写下你的回复（实名显示）" style="flex:1;padding:9px 11px;border:1.5px solid var(--line);border-radius:9px;font-size:calc(12.5px * var(--fs-scale))" />
          <button class="btn sm" id="rpSend">回复</button>
        </div>
      </div>
      <div style="margin-top:12px"><button class="btn ghost sm" id="dpBack">← 返回帖子列表</button></div>`);
    $('#dpBack').addEventListener('click',()=>{
      const line=String(d.lineKey||LF_STATE.line);
      get('/api/lf/posts?'+new URLSearchParams({line,kind:'all',page:1,size:30}).toString(),10000).then(dd=>renderLFForum(line,dd,'all'));
    });
    const send=async()=>{
      const content=$('#rpContent').value.trim(); if(!content) return toast('请输入回复内容');
      const btn=$('#rpSend'); btn.disabled=true;
      try{ await post('/api/lf/reply?'+new URLSearchParams({id,content}).toString(),10000); toast('回复成功'); openLFPostDetail(id); }
      catch(e){ toast(e.message||'回复失败'); }
      finally{ btn.disabled=false; }
    };
    $('#rpSend').addEventListener('click',send);
    onEnter($('#rpContent'), send);
  }

  function renderTips(){
    const i = new Date().getDate() % MOCK.tips.length;
    $('#tipTitle').textContent = MOCK.tips[i][0];
    $('#tipBody').textContent = MOCK.tips[i][1];
  }
  async function loadHot(){
    try{
      const hot = await get('/api/stats/hot-queries?limit=8', 8000);
      if(hot && hot.length){
        $('#hotSect').style.display='';
        $('#hotChips').innerHTML = hot.map(h=>`<span class="chip" role="button" tabindex="0" data-from="${esc(h.from)}" data-to="${esc(h.to)}">${esc(h.from)} → ${esc(h.to)} <span class="note">(${num(h.count)})</span></span>`).join('');
        bindODChips('#hotChips');
      }
    }catch(e){ /* 静默 */ }
  }
  function bindODChips(sel){
    $$(sel+' .chip').forEach(c=>{
      const act=()=>{ $('#from').value=c.dataset.from; $('#to').value=c.dataset.to;
        showView('plan'); setTimeout(search, 350); };
      c.addEventListener('click', act);
      c.addEventListener('keydown', e=>{ if(e.key==='Enter'||e.key===' '){ e.preventDefault(); act(); } });
    });
  }
  function pushRecent(from,to){
    try{
      let arr = JSON.parse(localStorage.getItem('zhishao.recents')||'[]');
      arr = arr.filter(x=>!(x.from===from&&x.to===to));
      arr.unshift({from,to,ts:Date.now()});
      localStorage.setItem('zhishao.recents', JSON.stringify(arr.slice(0,6)));
    }catch(e){}
    renderRecents();
  }
  function renderRecents(){
    let arr=[]; try{ arr=JSON.parse(localStorage.getItem('zhishao.recents')||'[]'); }catch(e){}
    if(arr.length){
      $('#recentSect').style.display='';
      $('#recentChips').innerHTML = arr.map(x=>`<span class="chip" role="button" tabindex="0" data-from="${esc(x.from)}" data-to="${esc(x.to)}">${esc(x.from)} → ${esc(x.to)}</span>`).join('');
      bindODChips('#recentChips');
    }
  }
  $('#recentClear').addEventListener('click', ()=>{ localStorage.removeItem('zhishao.recents'); renderRecents(); });

  /* ---- 票价：先选站点再查（不套用历史/默认站点）---- */
  function fareStationInput(id,label,placeholder){
    return `<div class="field station-pick" id="${id}" style="margin-bottom:12px">
      <label>${label}</label>
      <input id="${id}-input" placeholder="${placeholder}" autocomplete="off" style="width:100%;height:42px;border:1.5px solid var(--line);border-radius:10px;padding:0 12px;background:var(--card);color:var(--ink);font-size:calc(13.5px * var(--fs-scale));outline:none"/>
      <div class="pick-list"></div>
    </div>`;
  }
  function bindFarePicker(wrapId,inputId){
    const wrap=document.getElementById(wrapId), input=document.getElementById(inputId), list=wrap&&wrap.querySelector('.pick-list');
    if(!wrap||!input||!list) return;
    const render=(kw)=>{
      const q=(kw||'').trim();
      const arr=q ? ALL_STATIONS.filter(n=>n.indexOf(q)>=0) : ALL_STATIONS.slice(0,40);
      list.innerHTML='<div class="pick-tip">'+(q?'匹配 '+arr.length+' 站':'输入关键字筛选站点（共 '+ALL_STATIONS.length+' 站）')+'</div>'
        + (arr.length? arr.map(n=>`<div>${esc(n)}</div>`).join('') : '<div class="pick-tip">无匹配站点</div>');
    };
    input.addEventListener('focus',()=>{render(input.value);wrap.classList.add('open')});
    input.addEventListener('input',()=>{render(input.value);wrap.classList.add('open')});
    input.addEventListener('blur',()=>setTimeout(()=>wrap.classList.remove('open'),150));
    list.addEventListener('mousedown',e=>{
      const it=e.target.closest('div'); if(!it||it.classList.contains('pick-tip'))return;
      e.preventDefault(); input.value=it.textContent; wrap.classList.remove('open');
    });
  }
  function openFarePicker(){
    openModal('票价查询 · 选择站点',
      '<div class="note" style="margin-bottom:14px">请先选择出发站和目的站，再查询票价（不会自动使用之前的查询记录）。</div>'
      + fareStationInput('fare-pick-from','出发站','如：天府广场')
      + fareStationInput('fare-pick-to','目的站','如：犀浦 / 宽窄巷子')
      + '<button class="btn" id="farePickerBtn" style="width:100%;margin-top:4px">查询票价</button>'
    );
    bindFarePicker('fare-pick-from','fare-pick-from-input');
    bindFarePicker('fare-pick-to','fare-pick-to-input');
    $('#farePickerBtn').addEventListener('click',()=>{
      const from=$('#fare-pick-from-input').value.trim(), to=$('#fare-pick-to-input').value.trim();
      if(!from||!to){ toast('请先选择出发站和目的站'); return; }
      queryFare(from,to);
    });
  }
  async function queryFare(from,to){
    openModal('票价估算', '<div class="note">查询中…</div>');
    try{
      const f = await get(`/api/fare?from=${encodeURIComponent(from)}&to=${encodeURIComponent(to)}`, 8000);
      const isReal = f.basis==='REAL';
      const badge = isReal
        ? '<span class="badge ok" style="font-size:calc(10px * var(--fs-scale))">真实票价 · 高德</span>'
        : '<span class="badge" style="font-size:calc(10px * var(--fs-scale))">估算</span>';
      const fallbackNote = f.estimatedFallback
        ? `<div class="note" style="margin-top:6px">站序估算对照：${f.estimatedFallback.fee} 元 · 约 ${f.estimatedFallback.km} km</div>` : '';
      openModal(isReal?'票价查询':'票价估算', `<div style="margin-bottom:8px">${badge}</div>
        <div style="font-size:calc(26px * var(--fs-scale));font-weight:800;margin:6px 0">${f.fee} 元
        <span style="font-size:calc(13px * var(--fs-scale));color:var(--muted);font-weight:500">约 ${f.km} km · ${f.stations} 站${f.viaStation?` · 经 ${esc(f.viaStation)} 换乘`:''}${f.durationMin?` · 约 ${f.durationMin} 分钟`:''}</span></div>
        <div class="note">${esc(f.note)}</div>
        ${fallbackNote}
        <div class="note" style="margin-top:6px">查询区间：${esc(from)} → ${esc(to)}。如需改站点，请重新点票价查询。</div>`);
    }catch(e){
      const f = MOCK.fareOf(from,to);
      openModal('票价估算', `<div style="font-size:calc(26px * var(--fs-scale));font-weight:800;margin:6px 0">${f.fee} 元 <span style="font-size:calc(13px * var(--fs-scale));color:var(--muted);font-weight:500">约 ${f.km} km</span></div>
        <div class="note">${esc(e.message||'')} ${esc(f.note)}</div>`);
    }
  }

  /* 快捷宫格动作（首末班/票价/失物已接后端接口，失败时降级本地模拟） */
  $$('#quickGrid [data-act]').forEach(a=>a.addEventListener('click', async ()=>{
    const act = a.dataset.act;
    let rec = null; try{ rec = (JSON.parse(localStorage.getItem('zhishao.recents')||'[]'))[0] || null; }catch(e){}
    if(act==='firstlast'){
      // 默认展示全网首末班时刻表（17 线 / 37 方向）；弹窗内可切回按站查询
      openFirstLastAll();
    }else if(act==='fare'){
      const curFrom=$('#from').value.trim(), curTo=$('#to').value.trim();
      if(!curFrom || !curTo){
        // 没填起终点：弹窗内先选站点，不套用历史/默认，选好后再查
        openFarePicker();
      }else{
        queryFare(curFrom,curTo);
      }
    }else if(act==='lost'){
      openModal('失物招领', '<div class="note">加载中…</div>');
      try{
        const d = await get('/api/lostfound', 8000);
        openModal('失物招领', `<div class="note" style="font-size:calc(13px * var(--fs-scale))">
          <b style="color:var(--ink)">在地铁丢了东西？按这四步走：</b><br/><br/>
          ${d.steps.map((s,i)=>`${i+1}. ${esc(s)}`).join('<br/>')}<br/><br/>
          <b style="color:var(--ink)">小贴士</b>：安检口、车厢连接处、座位缝隙是高频遗失点；深夜乘车下车前回头看一眼座位。</div>
          <div class="card lf-off-card" id="lfOffCard" style="margin-top:12px;padding:14px 16px" title="点击查看官网失物招领详情">
            <div style="display:flex;align-items:center;justify-content:space-between;gap:10px;flex-wrap:wrap">
              <h3 style="margin:0;font-size:calc(14px * var(--fs-scale))">官方实时失物 <span class="note" style="font-size:calc(11px * var(--fs-scale))">成都轨道集团官网 · 点击前往官网核对</span></h3>
              <span id="lfOffBadge" class="badge muted" style="font-size:calc(10px * var(--fs-scale))">加载中…</span>
            </div>
            <div id="lfOffList" style="margin-top:10px;max-height:300px;overflow:auto" aria-live="polite" role="status">正在获取官网最新失物…</div>
            <div id="lfOffNote" class="note" style="margin-top:8px;font-size:calc(11px * var(--fs-scale))"></div>
          </div>
          <div class="note" style="margin-top:8px">${esc(d.note||'')}</div>
          <button class="lf-enter" id="lfEnterBtn">🔎 进入线路失物互助频道（实名）</button>
          <div class="note" style="margin-top:8px;font-size:calc(11px * var(--fs-scale))">互助频道按线路划分，注册并实名后可发布寻物启事 / 失物招领，与其他乘客互相帮助。</div>`);
        const lb=$('#lfEnterBtn'); if(lb) lb.addEventListener('click',()=>{ $('#modalMask').classList.add('hidden'); openLFRoom(); });
        loadOfficialLostFound();
      }catch(e){
        openModal('失物招领', '<div class="note">指引加载失败，请稍后重试或直接联系车站客服中心。</div>');
      }
    }else if(act==='notice'){
      openNotices();
    }
  }));

  /* ================= 周边服务 ================= */
  let svcMap=null, svcMarks={}, svcCircle=null;
  let realFacilityPoints=null, realPointsLoading=null;
  const amapGeoCache={}, amapPoiCache={};
  function amapGeo(st){
    if(amapGeoCache[st]!==undefined) return Promise.resolve(amapGeoCache[st]);
    return get('/api/place/geocode?name='+encodeURIComponent(st), 8000).then(d=>{
      const ll = (d&&d.lng!=null&&d.lat!=null) ? [d.lng,d.lat] : null;
      amapGeoCache[st]=ll; return ll;
    }).catch(()=>{ amapGeoCache[st]=null; return null; });
  }
  function amapPoi(kw){
    if(amapPoiCache[kw]!==undefined) return Promise.resolve(amapPoiCache[kw]);
    return get('/api/place/search?keyword='+encodeURIComponent(kw)+'&limit=5', 8000).then(d=>{
      const list=(d&&d.list)||[]; amapPoiCache[kw]=list; return list;
    }).catch(()=>{ amapPoiCache[kw]=[]; return []; });
  }
  function loadRealFacilityPoints(){
    if(realFacilityPoints) return Promise.resolve(realFacilityPoints);
    if(realPointsLoading) return realPointsLoading;
    realPointsLoading = get('/api/facility-points', 8000).then(d=>{ realFacilityPoints = d||{}; return realFacilityPoints; })
      .catch(()=>{ realFacilityPoints={}; return realFacilityPoints; });
    return realPointsLoading;
  }
  function realPointFor(st, name){
    const all = realFacilityPoints || {};
    const list = all[st] || [];
    for(const p of list){
      const f = p.facility||'';
      if(f===name || (f.indexOf('卫生间')===0 && name.indexOf('卫生间')===0)
         || (/充电/.test(f) && /充电/.test(name))) return p;
    }
    return null;
  }
  function facRows(facs, st){
    const list = facs.slice();
    if(!list.some(f=>/充电/.test(f))) list.push('手机充电宝充电桩（站厅 A 口侧）');
    const tag = '<span class="badge" style="font-size:calc(10px * var(--fs-scale));margin-left:6px">站内</span>';
    return list.map(f=>{
      if(/^卫生间/.test(f)){
        return `<div class="fac-row svc-row" data-svc="卫生间（地铁站内）" data-st="${esc(st)}"><span><span class="svc-pin">📍</span>卫生间 <span class="badge ok" style="font-size:calc(10px * var(--fs-scale))">地铁站内</span></span></div>`+
               `<div class="fac-row svc-row" data-svc="卫生间（地铁站外）" data-st="${esc(st)}"><span><span class="svc-pin">📍</span>卫生间 <span class="badge" style="font-size:calc(10px * var(--fs-scale))">地铁站外</span></span></div>`;
      }
      return `<div class="fac-row svc-row" data-svc="${esc(f)}" data-st="${esc(st)}"><span><span class="svc-pin">📍</span>${esc(f)}${tag}</span></div>`;
    }).join('');
  }
  async function renderAround(st){
    if(svcMap){ try{ svcMap.destroy(); }catch(e){} svcMap=null; }
    svcMarks={}; svcCircle=null;
    let info = null;
    try{ info = await get('/api/station/info?name='+encodeURIComponent(st), 10000); }catch(e){ /* 降级本地模拟 */ }
    if(info && info.lines && info.lines.length){ renderAroundApi(st, info); }
    else{ renderAroundMock(st); }
    loadGroundPoi(st);
  }
  /* 站外地面 POI：便利店 / 公共厕所 / 超市，高德真实数据，异步插入页面 */
  const GROUND_POI_TYPES = [
    {kw:'便利店', label:'便利店', style:'商', color:'#7c3aed'},
    {kw:'公共厕所', label:'公共厕所', style:'厕', color:'#0e7490'},
    {kw:'超市', label:'超市', style:'超', color:'#059669'},
  ];
  async function loadGroundPoi(st){
    const box = document.getElementById('groundPoiBox');
    if(!box) return;
    box.innerHTML='<div class="note">正在查询站外真实 POI…</div>';
    const center = (typeof STATION_COORDS!=='undefined' && STATION_COORDS[st]) ? amapPos(st)
      : await amapGeo(st) || amapPos(st);
    const groups = await Promise.all(GROUND_POI_TYPES.map(t=>amapPoi(st+t.kw)));
    const items=[];
    GROUND_POI_TYPES.forEach((t,i)=>{
      (groups[i]||[]).forEach(p=>{
        const d=llDistance([p.lng,p.lat], center);
        if(d<=1500) items.push({...p, label:t.label, style:t.style, color:t.color, dist:d});
      });
    });
    items.sort((a,b)=>a.dist-b.dist);
    if(!items.length){ box.innerHTML='<div class="note">该站周边 1.5 公里内未查到可用的地面商铺/公共设施 POI。</div>'; return; }
    box.innerHTML = '<div style="display:flex;flex-wrap:wrap;gap:8px">'+items.slice(0,12).map((p,i)=>
      `<div class="svc-row" data-ground="${i}" style="border:1px solid var(--line);border-radius:9px;padding:8px 10px;font-size:calc(12px * var(--fs-scale));min-width:150px;max-width:230px">
        <b style="color:${p.color}">● ${esc(p.label)}</b> <span class="badge" style="font-size:calc(10px * var(--fs-scale))">站外</span>
        <div style="margin-top:3px">${esc(p.name)}</div>
        <div class="note" style="margin-top:2px">${esc(p.address||'')} · 约 ${p.dist|0} 米</div>
      </div>`).join('')+'</div>';
    box._items = items.slice(0,12);
  }
  /* 接口版：线路/首末班/换乘来自 REAL 数据；出口/设施/拥挤度/接驳/POI 为后端 SIMULATED 推演 */
  function renderAroundApi(st, info){
    const firstLastRows = (info.firstLast||[]).map(l=>`
      <tr><td style="padding:6px 4px;border-bottom:1px solid var(--line)"><b>${esc(l.lineNum)}</b></td>
      <td style="padding:6px 4px;border-bottom:1px solid var(--line)">开往 ${esc(l.headsign)}</td>
      <td style="padding:6px 4px;border-bottom:1px solid var(--line)">首 <b>${esc(l.firstDep)}</b></td>
      <td style="padding:6px 4px;border-bottom:1px solid var(--line)">末 <b>${esc(l.lastDep)}</b></td></tr>`).join('');
    const crowd = info.crowd || {};
    const hours = crowd.hours || [];
    const hourNow = new Date().getHours();
    const nowIdx = (hourNow>=6&&hourNow<=23) ? hourNow-6 : -1;
    const cur = crowd.current;
    const level = crowd.currentLevel || '—';
    const levelCls = cur!=null&&cur>70?'risk':cur!=null&&cur>40?'warn':'ok';
    const exits = info.exits || [];
    const facs = info.facilities || [];
    const nls = info.nightLinks || [];
    const pois = info.poi || [];
    const lineChips = (info.lines||[]).map(l=>
      `<span class="badge ${l.color?'':'line'}" ${l.color?`style="background:${esc(l.color)}"`:''}>${esc(l.lineNum)}</span>`).join(' ');
    const tr = info.transfer
      ? `换乘站 · 站内换乘最少 ${esc(info.transfer.minTransferMin)} 分钟`
      : '非换乘站 · 无需站内换乘';
    $('#aroundBody').innerHTML = `
      <div class="v-head"><h1 style="font-size:calc(18px * var(--fs-scale))">${esc(st)}站 ${lineChips}</h1><p>${esc(tr)}</p></div>
      <div class="around-grid">
        <div class="card pad">
          <b style="font-size:calc(14.5px * var(--fs-scale))">当前拥挤度</b>
          ${cur!=null?`<div style="margin-top:8px"><span class="badge ${levelCls}">${esc(level)} · ${cur}%</span> <span class="note">模拟推演</span></div>`:''}
          <div class="crowd-bar">${hours.map((v,i)=>`<i class="${v>70?'hot':''} ${i===nowIdx?'now':''}" style="height:${Math.max(6,v)}%" title="${i+6}:00 ${v}%"></i>`).join('')}</div>
          <div class="crowd-x">${hours.map((_,i)=>`<span>${i%3===0?(i+6):''}</span>`).join('')}</div>
          <div class="note" style="margin-top:8px">竖条为 6:00–23:00 每小时客流模拟；高亮为当前时段。接入真实客流数据后自动替换。</div>
        </div>
        <div class="card pad">
          <b style="font-size:calc(14.5px * var(--fs-scale))">出口信息</b>
          <div class="exit-grid" style="margin-top:10px">${exits.map(e=>`<div class="exit-cell"><b>${esc(e.name)} 口</b><br/>${esc(e.text)}</div>`).join('')}</div>
          <div class="note" style="margin-top:8px">出站后认准出口编号，减少夜间绕路。</div>
        </div>
        <div class="card pad">
          <b style="font-size:calc(14.5px * var(--fs-scale))">♿ 站内设施</b>
          <div style="margin-top:6px">${facRows(facs, st)}
            <div class="fac-row svc-row" data-svc="服务时间" data-st="${esc(st)}"><span class="k">服务时间</span><span>与首末班车同步</span></div></div>
          <div class="note" style="margin-top:8px">站内设施位于付费区/站厅内，高德地图不收录此类室内点位，地图上按车站中心做位置示意。</div>
        </div>
        <div class="card pad">
          <b style="font-size:calc(14.5px * var(--fs-scale))">夜间接驳</b>
          <div style="margin-top:6px">${nls.map(n=>`<div class="fac-row svc-row" data-svc="${esc(n.type)}" data-st="${esc(st)}"><span class="k"><span class="svc-pin">📍</span>${esc(n.type)}</span><span>${esc(n.title?n.title+' · ':'')}${esc(n.text)}</span></div>`).join('')}</div>
          <a class="map-link" target="_blank" rel="noopener" href="https://uri.amap.com/search?keyword=${encodeURIComponent('成都地铁 '+st)}">在高德地图查看本站位置</a>
        </div>
        <div class="card pad" style="grid-column:1/-1">
          <b style="font-size:calc(14.5px * var(--fs-scale))">本站首末班（真实时刻表）</b>
          <table style="width:100%;border-collapse:collapse;font-size:calc(12.5px * var(--fs-scale));margin-top:8px">${firstLastRows||'<tr><td class="note">该站暂无载客车次时刻</td></tr>'}</table>
          <div class="note" style="margin-top:6px"><span class="badge ok" style="font-size:calc(10px * var(--fs-scale))">REAL</span> 按当日运行图口径聚合（仅载客车次）。各方向末班时间不同，赶时间请以「末班车安全」页判定为准。</div>
        </div>
        <div class="card pad" style="grid-column:1/-1" id="groundPoiBox">
          <div class="note">正在查询站外真实 POI…</div>
        </div>
        <div class="card pad" style="grid-column:1/-1">
          <b style="font-size:calc(14.5px * var(--fs-scale))">周边去处</b>
          <div class="result-grid" style="margin-top:10px">
            ${pois.map(p=>`<div class="poi-card"><b>${esc(p.cat)}</b><div class="note">约 ${p.distM} 米</div>
              <a class="map-link" target="_blank" rel="noopener" href="https://uri.amap.com/search?keyword=${encodeURIComponent('成都 '+st+p.cat)}">导航前往 ›</a></div>`).join('')}
          </div>
        </div>
      </div>
      <div class="card pad" id="svcMapBox" style="margin-top:14px">
        <b style="font-size:calc(14.5px * var(--fs-scale))">服务地图</b>
        <div class="note">点击上方带 📍 的服务名称即可在地图上标注。优先使用高德真实 POI 坐标，标注「高德真实 POI」；无匹配 POI 时显示「位置示意」。站点中心位置来自高德地理编码。</div>
        <div id="svcMapHolder" style="width:100%;height:340px;border-radius:10px;overflow:hidden;background:var(--bg)"></div>
      </div>
      <div class="note" style="margin-top:12px"><span class="mock-flag">数据分级</span> ${esc(info.basisNote||'')};高德地图链接为真实可用。</div>`;
    $('#aroundBody').scrollIntoView({behavior:'smooth', block:'start'});
  }
  function renderAroundMock(st){
    if(!st) return;
    const h = hash(st);
    const facs = MOCK.facilitySeeds.filter((_,i)=>((h>>i)&1)===1).slice(0,4);
    if(!facs.length) facs.push(MOCK.facilitySeeds[0], MOCK.facilitySeeds[1]);
    const exitDesc = ['紧邻公交枢纽','商圈主入口方向','临近写字楼群','住宅区方向','有无障碍电梯','夜间照明偏暗，注意安全','靠近出租车候客点','临近过街天桥'];
    const exits = ['A','B','C','D'].slice(0, 3+h%2).map(x=>{
      const k = h + x.charCodeAt(0);
      return {name:x, text:`${exitDesc[k%exitDesc.length]} · ${(k>>2)%2===0?'步行 1 分钟到路口':'步行 3 分钟到路口'}`};
    });
    const crowd = MOCK.crowdOf(st);
    const nowHour = new Date().getHours();
    const nowIdx = Math.max(0, Math.min(17, nowHour-6));
    const cur = crowd[nowIdx];
    const level = cur>70?'拥挤':cur>40?'适中':'空闲';
    const levelCls = cur>70?'risk':cur>40?'warn':'ok';
    const pois = MOCK.pois.slice(0,4).map((p,i)=>({name:p, dist:120+((h>>i)+i*77)%600}));
    const nb = MOCK.nightBus(st);
    $('#aroundBody').innerHTML = `
      <div class="v-head"><h1 style="font-size:calc(18px * var(--fs-scale))">${esc(st)}站</h1><p>站内设施与周边服务速览</p></div>
      <div class="around-grid">
        <div class="card pad">
          <b style="font-size:calc(14.5px * var(--fs-scale))">当前拥挤度</b>
          <div style="margin-top:8px"><span class="badge ${levelCls}">${level} · ${cur}%</span> <span class="note">按历史客流模拟</span></div>
          <div class="crowd-bar">${crowd.map((v,i)=>`<i class="${v>70?'hot':''} ${i===nowIdx?'now':''}" style="height:${Math.max(6,v)}%" title="${i+6}:00 ${v}%"></i>`).join('')}</div>
          <div class="crowd-x">${crowd.map((_,i)=>`<span>${i%3===0?(i+6):''}</span>`).join('')}</div>
          <div class="note" style="margin-top:8px">竖条为 6:00–23:00 每小时客流模拟，高亮为当前时段；夜间末班车前后站台通常较空，但周边打车需求大。</div>
        </div>
        <div class="card pad">
          <b style="font-size:calc(14.5px * var(--fs-scale))">出口信息</b>
          <div class="exit-grid" style="margin-top:10px">${exits.map(e=>`<div class="exit-cell"><b>${esc(e.name)} 口</b><br/>${esc(e.text)}</div>`).join('')}</div>
          <div class="note" style="margin-top:8px">出站后认准出口编号，减少夜间绕路。</div>
        </div>
        <div class="card pad">
          <b style="font-size:calc(14.5px * var(--fs-scale))">♿ 站内设施</b>
          <div style="margin-top:6px">${facRows(facs, st)}
            <div class="fac-row svc-row" data-svc="服务时间" data-st="${esc(st)}"><span class="k">服务时间</span><span>与首末班车同步</span></div></div>
          <div class="note" style="margin-top:8px">站内设施位于付费区/站厅内，高德地图不收录此类室内点位，地图上按车站中心做位置示意。</div>
        </div>
        <div class="card pad">
          <b style="font-size:calc(14.5px * var(--fs-scale))">夜间接驳</b>
          <div style="margin-top:6px">
            <div class="fac-row svc-row" data-svc="夜班公交" data-st="${esc(st)}"><span class="k"><span class="svc-pin">📍</span>夜班公交</span><span>${esc(nb.line)} · 约 ${nb.wait} 分钟一班</span></div>
            <div class="fac-row svc-row" data-svc="共享单车" data-st="${esc(st)}"><span class="k"><span class="svc-pin">📍</span>共享单车</span><span>站口约 ${(h%40)+10} 辆可用</span></div>
            <div class="fac-row svc-row" data-svc="出租车上客" data-st="${esc(st)}"><span class="k"><span class="svc-pin">📍</span>出租车上客</span><span>${['A 口外','B 口外','C 口外'][h%3]} · 高峰需排队</span></div>
          </div>
          <a class="map-link" target="_blank" rel="noopener" href="https://uri.amap.com/search?keyword=${encodeURIComponent('成都地铁 '+st)}">在高德地图查看本站位置</a>
        </div>
        <div class="card pad" style="grid-column:1/-1" id="groundPoiBox">
          <div class="note">正在查询站外真实 POI…</div>
        </div>
        <div class="card pad" style="grid-column:1/-1">
          <b style="font-size:calc(14.5px * var(--fs-scale))">周边去处</b>
          <div class="result-grid" style="margin-top:10px">
            ${pois.map(p=>`<div class="poi-card"><b>${esc(p.name)}</b><div class="note">约 ${p.dist} 米</div>
              <a class="map-link" target="_blank" rel="noopener" href="https://uri.amap.com/search?keyword=${encodeURIComponent(st+p.name)}">导航前往 ›</a></div>`).join('')}
          </div>
        </div>
      </div>
      <div class="card pad" id="svcMapBox" style="margin-top:14px">
        <b style="font-size:calc(14.5px * var(--fs-scale))">服务地图</b>
        <div class="note">点击上方带 📍 的服务名称即可在地图上标注。优先使用高德真实 POI 坐标，标注「高德真实 POI」；无匹配 POI 时显示「位置示意」。站点中心位置来自高德地理编码。</div>
        <div id="svcMapHolder" style="width:100%;height:340px;border-radius:10px;overflow:hidden;background:var(--bg)"></div>
      </div>
      <div class="note" style="margin-top:12px"><span class="mock-flag">模拟数据</span> 本页设施、拥挤度、接驳信息为前端占位演示；高德地图链接为真实可用。</div>`;
    $('#aroundBody').scrollIntoView({behavior:'smooth', block:'start'});
  }
  $('#aroundBtn').addEventListener('click', ()=>{
    const st = $('#aroundStation').value.trim();
    if(!st) return toast('请输入车站名');
    if(stationsLoaded && !stationLines[st]) return toast('站名不在当前线网数据中，请从提示中选择');
    renderAround(st);
  });
  onEnter($('#aroundStation'), ()=>$('#aroundBtn').click());

  /* 点击服务名称 → 高德地图上打点（复用项目已配置的 Key 与站点坐标） */
  const SVC_STYLE = [
    [/卫生|厕所/, ['厕','#2563eb']],
    [/便利|商店|超市/, ['商','#7c3aed']],
    [/电梯|无障碍/, ['梯','#0891b2']],
    [/AED|急救/, ['AED','#dc2626']],
    [/充电/, ['充','#059669']],
    [/夜班|公交/, ['巴','#ea580c']],
    [/单车|骑行/, ['骑','#ca8a04']],
    [/出租|候客|的士/, ['租','#be185d']],
  ];
  function svcStyle(name){
    if(/卫生间|厕所/.test(name)) return ['厕', /站外/.test(name)?'#0e7490':'#2563eb'];
    for(const [re,v] of SVC_STYLE) if(re.test(name)) return v;
    return [name.slice(0,1), '#5B5BD6'];
  }
  function svcLL(name, st){
    const c = amapPos(st);
    let h=0; for(let i=0;i<name.length;i++) h=(h*31+name.charCodeAt(i))>>>0;
    let dLat=0, dLng=0;
    if(/卫生间|厕所/.test(name)){
      if(/站外/.test(name)){ dLat=-0.0022; dLng=0.0030; }
      else { dLat=0.00025; dLng=-0.00035; }
    }
    else if(/充电/.test(name)){ dLat=0.00045; dLng=0.00065; }
    else if(/夜班|公交/.test(name)){ dLat=0.0032; dLng=0.0036; }
    else if(/出租|候客|的士/.test(name)){ dLat=-0.0016; dLng=0.0024; }
    else if(!/单车|骑行|服务时间/.test(name)){
      const a=(h%360)*Math.PI/180;
      dLat=Math.sin(a)*0.0011; dLng=Math.cos(a)*0.0013;
    }
    return [c[0]+dLng, c[1]+dLat]; // [lng,lat]
  }
  function ensureSvcMap(st, center){
    if(svcMap) return svcMap;
    const holder = document.getElementById('svcMapHolder');
    if(!holder) return null;
    const c = center || amapPos(st);
    svcMap = new AMap.Map(holder,{zoom:15,center:c,viewMode:'2D'});
    svcMap.add(new AMap.Marker({position:c, icon:amapIcon('站','#1e3a8a'), offset:new AMap.Pixel(-15,-15), title:st+'站', zIndex:20}));
    svcMap.add(new AMap.Text({text:st+'站', position:c, offset:new AMap.Pixel(0,-26), style:{'font-size':'12px','font-weight':'700','color':'#1e3a8a','background-color':'rgba(255,255,255,.9)','border':'none','border-radius':'4px','padding':'1px 5px'}}));
    return svcMap;
  }
  function poiTypeMatch(name, poiName){
    const p = poiName || '';
    if(/卫生间|厕所/.test(name)) return /厕所|卫生间|洗手间|公厕/.test(p);
    if(/充电/.test(name)) return /充电|换电|电池/.test(p);
    if(/便利店|商店/.test(name)) return /便利|超市|商店|小卖/.test(p);
    if(/电梯|无障碍/.test(name)) return /电梯|无障碍/.test(p);
    if(/AED|急救/.test(name)) return /AED|急救|除颤/i.test(p);
    if(/母婴/.test(name)) return /母婴|育儿/.test(p);
    if(/雨伞/.test(name)) return /雨伞/.test(p);
    if(/夜班|公交/.test(name)) return /公交|车站/.test(p);
    if(/单车|骑行/.test(name)) return /单车|自行车|骑行/.test(p);
    if(/出租|候客/.test(name)) return /出租|的士|候客/.test(p);
    return true;
  }
  function llDistance(a, b){
    const la=(a[1]+b[1])/2*Math.PI/180;
    const dx=(a[0]-b[0])*111*Math.cos(la);
    const dy=(a[1]-b[1])*111;
    return Math.sqrt(dx*dx+dy*dy)*1000;
  }
  function poiKeyword(st, name){
    const kw = /卫生间|厕所/.test(name) ? '公共卫生间'
      : /充电/.test(name) ? '共享充电宝'
      : /便利店|商店/.test(name) ? '便利店'
      : /电梯|无障碍/.test(name) ? '无障碍电梯'
      : /AED|急救/.test(name) ? 'AED'
      : /母婴/.test(name) ? '母婴室'
      : /雨伞/.test(name) ? '共享雨伞'
      : /夜班|公交/.test(name) ? '公交站'
      : /单车|骑行/.test(name) ? '共享单车'
      : /出租|候客/.test(name) ? '出租车候客点' : name;
    return st + kw;
  }
  $('#aroundBody').addEventListener('click', e=>{
    // 站外真实 POI 卡片：直接用高德坐标打点
    const ground = e.target.closest('[data-ground]');
    if(ground){
      const box = document.getElementById('groundPoiBox');
      const p = box && box._items && box._items[Number(ground.dataset.ground)];
      if(!p) return;
      const st = $('#aroundStation').value.trim();
      resolveAmapKey().then(k=>k?loadAMapSDK(k):Promise.reject(new Error('未配置高德地图 Key，已使用示意标注'))).then(()=>{
        const center=(typeof STATION_COORDS!=='undefined'&&STATION_COORDS[st])?amapPos(st):null;
        const m=ensureSvcMap(st, center); if(!m) return;
        const pos=[p.lng,p.lat];
        const key='ground-'+ground.dataset.ground;
        if(svcMarks[key]){ try{m.remove(svcMarks[key]);}catch(err){} }
        const mk=new AMap.Marker({position:pos, icon:amapIcon(p.style,p.color), offset:new AMap.Pixel(-15,-15), title:p.name, zIndex:30});
        m.add(mk); svcMarks[key]=mk;
        const iw=new AMap.InfoWindow({content:'<div style="font-size:calc(12px * var(--fs-scale));line-height:1.6"><b>'+esc(p.label)+' · 站外</b><br/>'+esc(p.name)+'<br/><span style="color:#64748b">'+esc(p.address||'')+'</span><br/><span style="color:#185fa5">高德真实 POI · 约 '+(p.dist|0)+' 米</span></div>', offset:new AMap.Pixel(0,-22)});
        iw.open(m,pos); m.setCenter(pos); m.setZoom(16);
        document.querySelectorAll('#aroundBody .svc-row').forEach(x=>x.classList.toggle('active', x===ground));
      }).catch(err=>toast('地图加载失败：'+((err&&err.message)||err)));
      return;
    }
    const row = e.target.closest('[data-svc]');
    if(!row) return;
    const name = row.dataset.svc;
    const st = row.dataset.st || $('#aroundStation').value.trim();
    if(/服务时间/.test(name)){ toast('服务时间与首末班车同步，不是位置点'); return; }
    Promise.all([resolveAmapKey().then(k=>k?loadAMapSDK(k):Promise.reject(new Error('未配置高德地图 Key'))), loadRealFacilityPoints(), amapGeo(st), amapPoi(poiKeyword(st, name))])
      .then(([, points, geo, pois])=>{
      // 本地已采集的坐标优先；高德 geocode 对部分站名会解析错误（如"一品天下"偏到城南）
      const center = (typeof STATION_COORDS!=='undefined' && STATION_COORDS[st]) ? amapPos(st) : geo;
      const m = ensureSvcMap(st, center || geo);
      if(!m) return;
      const rp = realPointFor(st, name);
      const hasManual = !!(rp && typeof rp.lng==='number' && typeof rp.lat==='number');
      let pos, label, basis;
      if(hasManual){
        pos=[rp.lng,rp.lat]; label=rp.name||name;
        basis='<span style="color:#0f6e56">真实坐标 · 室内点位数据</span>';
      } else if(pois.length){
        // 只采用站点附近 1.5km 内的 POI，避免把远处商户当成站内设施
        // 名称必须与设施类型匹配，避免把商场/商户当成站内设施
        const ref = center || amapPos(st);
        const matched = pois.filter(p=>poiTypeMatch(name, p.name));
        const near = matched.filter(p=>llDistance([p.lng,p.lat], ref)<=1500);
        if(near.length){
          const pick = near.find(p=>p.name && p.name.indexOf(st)>=0) || near[0];
          pos=[pick.lng,pick.lat]; label=pick.name||name;
          basis='<span style="color:#185fa5">高德真实 POI</span>'+(pick.address?'<br/><span style="color:#64748b">'+esc(pick.address)+'</span>':'')
                +'<br/><span style="color:#854f0b">（站点附近 '+(llDistance([pick.lng,pick.lat], ref)|0)+' 米，非站内精确位置）</span>';
        } else {
          pos=svcLL(name, st); label=name;
          basis='<span style="color:#854f0b">位置示意（'+(matched.length?'高德 POI 距本站过远，未采用':'高德无匹配的此类 POI')+'）</span>';
        }
      } else {
        pos=svcLL(name, st); label=name;
        basis='<span style="color:#854f0b">位置示意（高德暂无此类 POI）</span>';
      }
      if(svcMarks[name]){ try{ m.remove(svcMarks[name]); }catch(err){} delete svcMarks[name]; }
      const si = svcStyle(name);
      const mk = new AMap.Marker({position:pos, icon:amapIcon(si[0],si[1]), offset:new AMap.Pixel(-15,-15), title:name, zIndex:30});
      m.add(mk); svcMarks[name]=mk;
      const isBike = /单车|骑行/.test(name);
      if(isBike){
        if(svcCircle){ try{ m.remove(svcCircle); }catch(err){} }
        svcCircle = new AMap.Circle({center:pos, radius:2000, fillColor:'#eab308', fillOpacity:0.14, strokeColor:'#eab308', strokeWeight:2, strokeOpacity:0.9});
        m.add(svcCircle);
      }
      const iw = new AMap.InfoWindow({content:'<div style="font-size:calc(12px * var(--fs-scale));line-height:1.6"><b>'+esc(label)+'</b><br/>'+esc(row.textContent.trim())+'<br/>'+basis+'</div>', offset:new AMap.Pixel(0,-22)});
      iw.open(m, pos);
      m.setZoom(isBike?13:16);
      m.setCenter(pos);
      document.querySelectorAll('#aroundBody [data-svc]').forEach(x=>x.classList.toggle('active', x===row));
    }).catch(err=>toast('地图加载失败：'+((err&&err.message)||err)));
  });

  /* ================= 我的（收藏/提醒：云端持久化，本地缓存降级） ================= */
  const localFavs = ()=>{ try{ return JSON.parse(localStorage.getItem('zhishao.favs')||'[]'); }catch(e){ return []; } };
  const localRems = ()=>{ try{ return JSON.parse(localStorage.getItem('zhishao.reminders')||'[]'); }catch(e){ return []; } };
  const saveLocalFavs = a=>{ try{ localStorage.setItem('zhishao.favs', JSON.stringify(a)); }catch(e){} };
  const saveLocalRems = a=>{ try{ localStorage.setItem('zhishao.reminders', JSON.stringify(a)); }catch(e){} };

  function renderFavList(favs){
    $('#favList').innerHTML = favs.length ? favs.map((f,i)=>`
      <div class="fav-row"><span>${esc(f.from||f.from_station)} → ${esc(f.to||f.to_station)}</span>
        <span><button class="btn ghost sm" data-fav="${i}">去查询</button> <button class="x" data-del="${i}">✕</button></span></div>`).join('')
      : '<div class="note">还没有收藏。去「路线规划」查一次，结果页里点「收藏此路线」。</div>';
    $$('#favList [data-fav]').forEach(b=>b.addEventListener('click', ()=>{
      const f = favs[+b.dataset.fav]; $('#from').value=f.from||f.from_station; $('#to').value=f.to||f.to_station; showView('plan'); setTimeout(search,350);
    }));
    $$('#favList [data-del]').forEach(b=>b.addEventListener('click', ()=>removeFavorite(favs[+b.dataset.del])));
  }
  function renderRemList(rems){
    $('#remList').innerHTML = rems.length ? rems.map((r,i)=>{
      const time = r.time||r.leaveTime;
      return `<div class="rem-row"><span>${esc(r.from||r.from_station)} → ${esc(r.to||r.to_station)} · 最晚 <b>${esc(time)}</b> 出门</span>
        <span><button class="btn ghost sm" data-arrived="${i}" aria-label="到站打卡">到站打卡</button><button class="btn ghost sm" data-missed="${i}" aria-label="没赶上">没赶上</button><button class="x" data-del="${i}">✕</button></span></div>`;
    }).join('') : '<div class="note">反推出门时间后，可一键添加提醒；到点前弹系统通知，页面关闭也能提醒（浏览器需保持运行）。</div>';
    $$('#remList [data-del]').forEach(b=>b.addEventListener('click', ()=>removeReminder(rems[+b.dataset.del])));
    $$('#remList [data-arrived]').forEach(b=>b.addEventListener('click', ()=>checkinReminder(rems[+b.dataset.arrived],'caught')));
    $$('#remList [data-missed]').forEach(b=>b.addEventListener('click', ()=>checkinReminder(rems[+b.dataset.missed],'missed')));
  }
  // 到站打卡（半自动反馈）：一键回填"赶上了/没赶上"，降低摩擦、加快真实样本积累
  async function checkinReminder(r, result){
    const from = r.from||r.from_station, to = r.to||r.to_station;
    if(!from||!to) return toast('提醒缺少起终点，无法打卡');
    try{
      await postJson('/api/feedback/checkin', {deviceId:deviceId(), from, to, result}, 10000);
      toast(result==='caught'?'已记录：赶上了 ✓':'已记录：没赶上');
      removeReminder(r);
      try{ loadFbBoard(); }catch(e){}  // 刷新校准看板
    }catch(e){
      toast('打卡失败：'+(e.message||'请稍后重试'));
    }
  }
  function renderMe(){
    renderAccountBox();
    renderFavList(localFavs());   // 先渲染本地缓存，秒开
    renderRemList(localRems());
    $('#msgList').innerHTML = [
      ['','1 号线本周六末班提前收车，涉及韦家碾—升仙湖段','2026-11-09'],
      ['','你收藏的路线里，天府广场 → 犀浦今日末班 23:30 发车','今天'],
      ['','AI 问答已上线「追问」能力，试试「那十点半呢？」','功能上新'],
    ].map(([ic,t,d])=>`<div class="fav-row"><span>${ic} ${esc(t)}</span><span class="note">${esc(d)}</span></div>`).join('');
    refreshUserData();  // 异步用云端数据覆盖
    loadFbBoard();
    try{ refreshMeExtras(); }catch(e){} // C1/C2/C3/D1/D3：新增模块统一加载（内部逐个降级）
  }
  /* 预测效果看板：把回流的真实结果接回运营视角，形成预测→实际→校准闭环 */
  async function loadFbBoard(){
    const box=$('#fbBoard'); if(!box) return;
    try{
      const d=await get('/api/feedback/summary', 15000);
      if(!d || !d.total){ box.textContent='还没有真实反馈。查完车后在结果页点「赶上了／没赶上」，这里会显示效果与校准建议。'; return; }
      const rate=d.rate==null?'—':d.rate+'%';
      const buckets=(d.calibration||[]).map(b=>`<div class="fav-row"><span>${esc(b.bucket)} · ${esc(b.cnt)} 条</span><span class="note">预测 ${esc(b.avgPredicted)}% / 实际 ${esc(b.actualRate)}%</span></div>`).join('');
      box.innerHTML=`<div class="fav-row"><span>累计真实反馈</span><b>${num(d.total)} 条 · 赶上率 ${esc(rate)}</b></div>`
        + (buckets?'<div style="margin-top:8px">'+buckets+'</div>':'')
        + `<div class="note" style="margin-top:10px"><b>校准建议：</b>${esc(d.suggestion||'—')}</div>`
        + `<div class="note" style="margin-top:6px">${esc(d.basisNote||'')}</div>`;
    }catch(e){
      box.textContent='反馈看板暂不可用：'+(e.message||'请稍后重试');
    }
  }
  async function refreshUserData(){
    const dev = deviceId();
    try{ const list = await get('/api/user/favorites?deviceId='+encodeURIComponent(dev), 8000);
      const norm = (list||[]).map(x=>({id:x.id, from:x.from, to:x.to, ts:x.createdAt}));
      saveLocalFavs(norm); renderFavList(norm);
      try{ renderQuickFavs(norm); }catch(_e){} // C2：常用路线卡片同步云端收藏
    }catch(e){}
    try{ const list = await get('/api/user/reminders?deviceId='+encodeURIComponent(dev), 8000);
      const norm = (list||[]).map(x=>({id:x.id, from:x.from, to:x.to, time:x.leaveTime, firedDate:x.firedDate, _fired: x.firedDate===localDateStr()}));
      saveLocalRems(norm); renderRemList(norm);
    }catch(e){}
  }
  async function addFavorite(from,to){
    if(!requireAuthForFavorite(from, to)) return;
    const dev = deviceId();
    let favs = localFavs();
    if(favs.some(f=>(f.from||f.from_station)===from && (f.to||f.to_station)===to)) return toast('已在收藏中');
    try{
      await post(`/api/user/favorites?deviceId=${encodeURIComponent(dev)}&from=${encodeURIComponent(from)}&to=${encodeURIComponent(to)}`);
      toast('已收藏（云端同步）');
      refreshUserData();
    }catch(e){
      favs.unshift({from,to,ts:Date.now()}); saveLocalFavs(favs.slice(0,10));
      toast('已收藏到本地（云端同步暂不可用）');
      renderFavList(favs);
    }
  }
  async function removeFavorite(f){
    const dev = deviceId();
    if(f.id){ try{ await del(`/api/user/favorites/${f.id}?deviceId=${encodeURIComponent(dev)}`); }catch(e){} }
    let favs = localFavs().filter(x=>!((x.from||x.from_station)===f.from && (x.to||x.to_station)===f.to) && x.id!==f.id);
    saveLocalFavs(favs); renderFavList(favs);
  }
  /* ===== 后台提醒：注册 Service Worker，页面关闭后（浏览器仍运行）仍能拉取到点提醒 ===== */
  let SW_REG = null;
  async function initBackgroundReminder(){
    try{
      if(!('serviceWorker' in navigator)) return;
      SW_REG = await navigator.serviceWorker.register('/sw.js', {scope:'/'});
      // 把 deviceId 写入 SW 可访问的 IndexedDB，供页面关闭后使用
      const dev = deviceId();
      await swWriteDeviceId(dev);
      // 申请通知权限（系统通知是后台提醒的前提）
      if(typeof Notification==='function' && Notification.permission==='default'){
        try{ await Notification.requestPermission(); }catch(e){}
      }
      // 注册普通后台同步（支持时）
      if(SW_REG.sync && typeof SW_REG.sync.register==='function'){
        try{ await SW_REG.sync.register('zhishao-remind-sync'); }catch(e){}
      }
      // 注册周期性后台同步（Chrome 支持，需 'periodic-background-sync' 权限 + 站点参与度）
      try{
        if('periodicSync' in SW_REG && navigator.permissions){
          const st=await navigator.permissions.query({name:'periodic-background-sync'});
          if(st.state==='granted'){
            await SW_REG.periodicSync.register('zhishao-remind-poll',{minInterval:60*1000});
          }
        }
      }catch(e){}
      // 页面在前台时，定时让 SW 检查一次（作为 periodicsync 不可用时的保底）
      setInterval(()=>triggerSWCheck(), 30000);
    }catch(e){}
  }
  function triggerSWCheck(){
    try{ if(SW_REG && SW_REG.active) SW_REG.active.postMessage({type:'CHECK_DUE'}); }catch(e){}
  }
  function swWriteDeviceId(dev){
    return new Promise(resolve=>{
      try{
        const req=indexedDB.open('zhishao-sw',1);
        req.onupgradeneeded=()=>{ const db=req.result; if(!db.objectStoreNames.contains('kv')) db.createObjectStore('kv'); };
        req.onsuccess=()=>{
          const db=req.result, tx=db.transaction('kv','readwrite');
          tx.objectStore('kv').put(dev,'deviceId');
          tx.oncomplete=()=>resolve(); tx.onerror=()=>resolve();
        };
        req.onerror=()=>resolve();
      }catch(e){ resolve(); }
    });
  }
  /* 主动提醒：优先用浏览器系统通知 + 提示音；不支持/被拒时降级为 alert */
  function ensureNotifyPermission(){
    try{
      if(typeof Notification==='function' && Notification.permission==='default'){
        Notification.requestPermission().catch(()=>{});
      }
    }catch(e){}
  }
  function fireReminder(title, message){
    let shown=false;
    try{
      if(typeof Notification==='function' && Notification.permission==='granted'){
        const n=new Notification(title,{body:message,tag:'zhishao-remind',requireInteraction:false});
        n.onclick=()=>{ try{ window.focus(); }catch(e){} };
        shown=true;
      }
    }catch(e){}
    // 提示音（Web Audio，短促两声；浏览器需用户交互后才允许，失败静默）
    try{
      const AC=window.AudioContext||window.webkitAudioContext;
      if(AC){
        const ac=new AC();
        [0,0.28].forEach(delay=>{
          const o=ac.createOscillator(), g=ac.createGain();
          o.type='sine'; o.frequency.value=880;
          g.gain.setValueAtTime(0.0001, ac.currentTime+delay);
          g.gain.exponentialRampToValueAtTime(0.18, ac.currentTime+delay+0.02);
          g.gain.exponentialRampToValueAtTime(0.0001, ac.currentTime+delay+0.22);
          o.connect(g); g.connect(ac.destination);
          o.start(ac.currentTime+delay); o.stop(ac.currentTime+delay+0.24);
        });
      }
    }catch(e){}
    if(!shown) alert(title+'：'+message);
  }
  async function addReminder(time,from,to,afterAuth){
    ensureNotifyPermission();
    // 与收藏一致：未登录先弹注册/登录框，成功后自动补做
    if(!afterAuth && !isLogged()){
      $('#authMask').dataset.pendingAction = JSON.stringify({type:'reminder',time,from,to});
      openAuth('register', false);
      toast('先登录或注册账号，才能设置出门提醒');
      return;
    }
    if(!time || !/^\d{1,2}:\d{2}$/.test(time)){ toast('出门时间无效，无法添加提醒'); return; }
    const dev = deviceId();
    try{
      await post(`/api/user/reminders?deviceId=${encodeURIComponent(dev)}&from=${encodeURIComponent(from)}&to=${encodeURIComponent(to)}&leaveTime=${encodeURIComponent(time)}`);
      // 注册后台同步：即使页面关闭，Service Worker 也会在到点时拉队列弹通知
      try{
        if(SW_REG && SW_REG.sync && SW_REG.sync.register) await SW_REG.sync.register('zhishao-remind-sync');
        triggerSWCheck();
      }catch(e){}
      toast('已添加出门提醒（云端同步），到点前会弹系统通知');
      refreshUserData();
    }catch(e){
      let rems = localRems(); rems.unshift({time,from,to,ts:Date.now()});
      saveLocalRems(rems.slice(0,8)); toast('已添加本地提醒（云端同步暂不可用）'); renderRemList(rems);
    }
  }
  async function removeReminder(r){
    const dev = deviceId();
    if(r.id){ try{ await del(`/api/user/reminders/${r.id}?deviceId=${encodeURIComponent(dev)}`); }catch(e){} }
    let rems = localRems().filter(x=>x.id!==r.id && !(x.time===r.time && x.from===r.from && x.to===r.to));
    saveLocalRems(rems); renderRemList(rems);
  }
  // 提醒弹窗检查：进入「出门前 10 分钟」窗口即弹（当日只弹一次，状态云端+本地双记）
  // 用区间判断而非"分钟严格相等"：浏览器后台会被节流，严格相等会错过那一分钟导致提醒永不触发。
  setInterval(()=>{
    try{
      const rems = localRems();
      const now = new Date();
      const cur = now.getHours()*60+now.getMinutes();
      // 本地日期（不能用 toISOString，UTC 在北京凌晨会算成前一天）
      const today = now.getFullYear()+'-'+String(now.getMonth()+1).padStart(2,'0')+'-'+String(now.getDate()).padStart(2,'0');
      let dirty = false;
      rems.forEach(r=>{
        const time = r.time||r.leaveTime;
        if(!time || !/^\d{1,2}:\d{2}$/.test(time)) return;
        const [h,m] = time.split(':').map(Number);
        const t = h*60+m;
        // 已标记当天弹过则跳过
        if(r.firedDate===today) return;
        // 窗口：t-10 <= 当前分钟 < t。仅为 0 点后出门也可由"当天"兜底。
        const winStart = t-10;
        const inWindow = winStart <= 0 ? (cur >= 0 && cur < t) : (cur >= winStart && cur < t);
        if(inWindow){
          fireReminder('出门提醒', `${r.from} → ${r.to}，最晚 ${time} 出门，还有 10 分钟！`);
          r.firedDate = today; dirty = true;
          if(r.id){ const dev = deviceId(); post(`/api/user/reminders/${r.id}/fired?deviceId=${encodeURIComponent(dev)}`).catch(()=>{}); }
        }
      });
      if(dirty) saveLocalRems(rems);
    }catch(e){}
  }, 30000);   // 30 秒检查一次，进一步降低被节流错过窗口的概率

  /* 出行偏好：safe=末班车安全优先 / fast=用时最短 / transfer=换乘最少 / crowd=避开拥挤 */
  const PREF_LABEL = {safe:'末班车安全优先', fast:'用时最短', transfer:'换乘最少', crowd:'避开拥挤'};
  let PREF = (()=>{ try{ return localStorage.getItem('zhishao.pref.mode') || 'safe'; }catch(e){ return 'safe'; } })();
  let CUR = null;   // 当前规划上下文：{res, p}

  /* 规划模式：daily=日常出行（首班/最近班/票价）/ last=末班规划（最晚可达） */
  let PLAN_MODE = (()=>{ try{ return localStorage.getItem('zhishao.plan.mode') || 'daily'; }catch(e){ return 'daily'; } })();
  function applyPlanMode(m, rerun){
    PLAN_MODE = m;
    try{ localStorage.setItem('zhishao.plan.mode', m); }catch(e){}
    $$('#planModeSwitch .mode-btn').forEach(b=>b.classList.toggle('on', b.dataset.m===m));
    const isDaily = m==='daily';
    $('#prefRow').classList.toggle('hidden', isDaily);
    $('#planSubtitle').textContent = isDaily
      ? '地铁 · 日常出行 · 首班 / 最近班 / 票价一站看全'
      : '地铁 · 末班车优先 · 给你能真正坐完的方案';
    $('#planAtLabel').textContent = isDaily ? '出发时刻（默认当前）' : '期望最早出发（可选）';
    $('#planAtTime').placeholder = isDaily ? '如 08:30' : '如 22:30';
    $('#searchBtn').textContent = isDaily ? '查日常路线' : '规划末班路线';
    if(rerun && $('#from').value.trim() && $('#to').value.trim()) search();
    else if(rerun) $('#planResult').innerHTML = '';
  }
  $$('#planModeSwitch .mode-btn').forEach(b=>b.addEventListener('click', ()=>applyPlanMode(b.dataset.m, true)));

  /* ================= 真实查询：路线规划 ================= */
  function sameLine(a,b){
    const la = stationLines[a]||[], lb = stationLines[b]||[];
    return la.filter(x=>lb.includes(x));
  }
  function collectParams(){
    let from = $('#from').value.trim(), to = $('#to').value.trim();
    if(!from || !to){ toast('请填写出发站和目的站'); return null; }
    // 站名容错：别名/简称/后缀归一化，写回输入框让用户看到实际查询的站名
    const cf=canonicalStation(from), ct=canonicalStation(to);
    if(cf!==from){ $('#from').value=cf; from=cf; }
    if(ct!==to){ $('#to').value=ct; to=ct; }
    if(from===to){ toast('出发站与目的站不能相同'); return null; }
    if(stationsLoaded && (!stationLines[from] || !stationLines[to])){ toast('站名不在当前线网数据中，请从下拉提示中选择'); return null; }
    try{ localStorage.setItem('zhishao.recentOD', JSON.stringify({from,to})); }catch(e){}
    const p = {from,to};
    if($('#date').value) p.date = $('#date').value;
    if($('#calendar').value && $('#calendar').value!=='auto') p.calendar = $('#calendar').value;
    if($('#walkSlow').checked) p.transferWalk = 'slow';
    const at = ($('#planAtTime') && $('#planAtTime').value || '').trim();
    if(at) p.atTime = at;
    return p;
  }
  function applyPref(p, rerun){
    PREF = p;
    $$('#prefRow .pref').forEach(x=>x.classList.toggle('on', x.dataset.p===p));
    try{ localStorage.setItem('zhishao.pref.mode', p); }catch(e){}
    if(!rerun) return;
    const hasOD = $('#from').value.trim() && $('#to').value.trim();
    if(hasOD) search();
    else toast('已切换为「' + (PREF_LABEL[p]||p) + '」，填好起终点后即可按此偏好规划');
  }

  async function search(){
    const p = collectParams(); if(!p) return;
    pushRecent(p.from, p.to);
    currentPlan = p;
    const btn = $('#searchBtn');
    btn.disabled = true; btn.textContent = '规划中…';
    try{
      if(PLAN_MODE==='daily'){
        // 日常出行：首班/最近班/车次表/票价一站看全
        const res = await get('/api/daily/plan?'+new URLSearchParams(p), 90000);
        renderDaily(res, p);
      }else{
        // 末班规划：一次请求拿到全部可行方案 + 按偏好排序 + 推荐方案详情，
        // 偏好只改变排序，候选集与安全校验完全同源（不会推荐坐不上的车）
        const q = Object.assign({}, p, {mode: PREF, deviceId: deviceId()});
        const res = await get('/api/plan/options?'+new URLSearchParams(q), 90000);
        renderPlan(res, p);
      }
      loadSuccessRate(p); // S1：完成路线规划后加载赶车成功率（内部自带降级）
      // F13 修复：查询成功后把 OD/日期写回地址栏，结果可分享、刷新可复现
      try{
        const u=new URL(location.href);
        u.searchParams.set('from', p.from); u.searchParams.set('to', p.to);
        if(p.date) u.searchParams.set('date', p.date); else u.searchParams.delete('date');
        history.replaceState(null,'',u.pathname+u.search);
      }catch(_e){}
      // 缓存本次查询结果（离线兜底）
      const host=$('#planResult'); if(host) OFFLINE.saveQuery(p, host.innerHTML);
      $('#planResult').scrollIntoView({behavior:'smooth', block:'start'});
    }catch(e){
      // 离线兜底：网络失败时展示上次缓存的结果
      const cached=OFFLINE.loadQuery();
      if(!OFFLINE.online() && cached){
        const host=$('#planResult');
        if(host) host.innerHTML='<div class="alert warn"><div>当前无网络，显示上次查询结果（'+new Date(cached.at).toLocaleString('zh-CN')+'）</div></div>'+cached.html;
        toast('已显示上次缓存结果');
      }else{
        const host=$('#planResult');
        if(host) host.innerHTML=errorCard(e, '规划失败', ()=>search());
        toast(friendlyMsg(e, '规划失败'));
      }
    }finally{
      btn.disabled = false; btn.textContent = PLAN_MODE==='daily' ? '查日常路线' : '规划末班路线';
    }
  }

  /* ---------- 结果渲染（真实数据） ---------- */
  function riskBadge(level){
    const m = ({LOW:['ok','低风险'],MEDIUM:['warn','中风险'],HIGH:['risk','高风险'],UNKNOWN:['muted','未知']})[level]||['muted',level||'—'];
    return `<span class="badge ${m[0]}">${esc(m[1])}</span>`;
  }
  /* F8 修复：错误人话化 + 结果区重试入口（不直出 HTTP 500 等技术信息） */
  function friendlyMsg(e, fallback){
    const raw = String((e && e.message) || e || '').trim();
    if(/401|unauthorized|登录|token/i.test(raw)) return '登录状态已失效，请重新登录后再试';
    if(/403|forbidden|权限/i.test(raw)) return '没有权限执行该操作';
    if(/404|not found|不存在/i.test(raw)) return '请求的资料暂时不存在，请检查站点或日期';
    if(/429|too many|频繁/i.test(raw)) return '操作太频繁，请稍后再试';
    if(/5\d\d|HTTP\s*5|timeout|超时|aborted|失败/i.test(raw)) return '服务暂时不可用，请稍后重试';
    return raw || fallback || '操作未完成，请稍后重试';
  }
  function errorCard(e, label, retry){
    const id = 'retry-' + Math.random().toString(36).slice(2, 9);
    setTimeout(()=>{
      const b = document.getElementById(id);
      if(b && typeof retry === 'function') b.addEventListener('click', retry);
    }, 0);
    return `<div class="card pad"><div class="alert risk"><div>
      <b>${esc(label||'加载失败')}</b>
      <div class="note" style="margin-top:4px">${esc(friendlyMsg(e))}</div>
      <button class="btn ghost sm" id="${id}" type="button" style="margin-top:8px">重试</button>
    </div></div></div>`;
  }
  /* F15 修复：机器可读的数据分级契约，所有 basis 标签统一走这里 */
  const BASIS_CODES = {
    REAL:{code:'REAL',label:'REAL 实测',cls:'info'},
    REAL_LIVE:{code:'REAL',label:'REAL_LIVE 实时',cls:'info'},
    DERIVED:{code:'DERIVED',label:'DERIVED 推导',cls:'muted'},
    ESTIMATED:{code:'ESTIMATED',label:'ESTIMATED 估算',cls:'warn'},
    SIMULATED:{code:'SIMULATED',label:'SIMULATED 推演',cls:'warn'}
  };
  function basisInfo(b){
    const raw = String(b||'').toUpperCase();
    return BASIS_CODES[raw] || {code:'UNKNOWN',label:raw||'UNKNOWN',cls:'muted'};
  }
  window.__zhishaoBasis = { codes:BASIS_CODES, normalize:basisInfo, code:b=>basisInfo(b).code, label:b=>basisInfo(b).label };
  function basisText(b){ return ({TYPE_NON_SERVICE:'运营类型',LABEL:'运营标签',MODEL:'模型推断',UNKNOWN:'未知'})[b]||''; }
  function coverageBadge(src){
    if(!src) return '';
    return String(src).toUpperCase()==='REAL' ? '<span class="badge info">实测时刻表</span>' : '<span class="badge muted">估算时刻表</span>';
  }
  function lineBadge(line){
    if(!line) return '';
    return `<span class="badge line" style="border-left:4px solid ${esc(line.color||'#2C445F')}">${esc(line.num)}${line.dataCoverage?` · ${line.dataCoverage==='REAL'?'实测':'估算'}`:''}</span>`;
  }
  function srcTag(src){
    if(!src) return '';
    const b = basisInfo(src);
    return `<span class="badge ${b.cls}" data-basis="${esc(String(src).toUpperCase())}" data-basis-code="${esc(b.code)}" title="数据来源分级：${esc(b.label)}">${esc(b.label)}</span>`;
  }
  function confBadge(c){
    if(!c) return '';
    const m = ({high:['ok','官方实测'],medium:['warn','部分推算'],low:['warn','推算时刻'],unknown:['muted','来源未知']})[c.level]||['muted','来源未知'];
    const code = c.level==='high'?'REAL':(c.level==='medium'?'DERIVED':(c.level==='low'?'ESTIMATED':'UNKNOWN'));
    return `<span class="badge ${m[0]}" data-basis-code="${code}" title="${esc(c.note||'')}">${m[1]}</span>`;
  }
  function trustBanner(c){
    if(!c) return '';
    const guard = num(c.guardMinutes||0);
    if(c.level==='high') return `<div class="alert ok" style="margin-bottom:14px"><div><b>✓ 官方时刻</b> —— 参与判定的车次均为官方实测时刻表，可按页面时间安排出行；站内显示屏若有临时调整，以其为准。</div></div>`;
    if(c.level==='medium') return `<div class="alert warn" style="margin-bottom:14px"><div><b>◐ 部分推算</b> —— ${num(c.realCount)} 趟为官方实测、其余按运营规律推算。建议比页面时间<b>提前 5 分钟</b>到站，进站后看一眼站台屏幕的当日实际发车时间。</div></div>`;
    if(c.level==='low') return `<div class="alert warn" style="margin-bottom:14px"><div>
      <b>◐ 推算时刻 · 请留余量</b><br/>
      这趟车不在官方公布的末班时刻里，时间由运行图推算（参与判定的 ${num(c.derivedCount+c.estimatedCount)} 趟车均无官方实测锚点）。<br/>
      <span style="display:inline-block;margin-top:6px">建议这样做：</span>
      <ol style="margin:4px 0 0 18px;padding:0;line-height:1.9">
        <li>比页面显示的出门时间再<b>提前 ${guard||5} 分钟</b>，别卡点；</li>
        <li>到站后以<b>站台屏幕 / 车站广播</b>的实际发车时间为准；</li>
        <li>赶时间就选列表里标<b>「官方」</b>的方案，或直接用「末班车安全」页反推。</li>
      </ol></div></div>`;
    return `<div class="alert muted" style="margin-bottom:14px"><div><b>时刻来源未知</b> —— 缺少数据来源信息，建议以车站公告为准并预留充足时间。</div></div>`;
  }
  function confFooter(d){
    const c = d && d.confidence; if(!c) return '';
    const ver = (window.__dq && window.__dq.datasetVersion) || '—';
    // F16 修复：信任信息收敛为一条页脚，上方 trustBanner 已完整解释，不再重复 confBadge/note
    return `<div class="card pad" style="margin-top:14px">
      <div class="conf-card">
        <span class="badge muted" data-basis-code="MIXED">实测 ${num(c.realCount)} · 推导 ${num(c.derivedCount)} · 估算 ${num(c.estimatedCount)}</span>
        ${d.dataBasis?srcTag(d.dataBasis):''}
        <span class="note">依据 ${esc(ver)} 版时刻表 · 以车站公告为准</span>
      </div>
    </div>`;
  }
  function favBar(){
    if(!currentPlan) return '';
    return `<div style="display:flex;gap:8px;margin-top:14px;flex-wrap:wrap">
      <button class="btn ghost sm" id="favBtn">收藏此路线</button>
      <button class="btn ghost sm" id="toLastBtn">反推最晚出门</button>
      <button class="btn ghost sm" id="shareBtn">复制分享链接</button></div>`;
  }
  /* ===== 乘车结果回流：把"赶上了/没赶上"的真实结果回传，用于效果验证与模型校准 ===== */
  let FB_CTX = null;   // 当前可反馈的查询上下文 {from,to,result?,tripId?,pBoard?,queryDate?}
  function feedbackBar(ctx){
    if(!ctx || !ctx.from || !ctx.to) return '';
    return `<div class="card pad" id="fbBar" style="margin-top:14px;border-left:3px solid var(--brand)">
      <div class="sect-h" style="margin-bottom:6px"><h3>这次结论准吗？</h3><span>真实结果会让预测更准</span></div>
      <div class="note" style="margin-bottom:10px">实际坐完这趟车后告诉我结果，用于校准"登车概率"与效果验证。</div>
      <div style="display:flex;gap:8px;flex-wrap:wrap;align-items:center">
        <button class="btn ghost sm" id="fbCaught">赶上了</button>
        <button class="btn ghost sm" id="fbMissed">没赶上</button>
        <select id="fbReason" class="sel" style="max-width:210px" aria-label="原因（可选）">
          <option value="">原因（可选）</option>
          <option value="列车晚点">列车晚点</option>
          <option value="进站排队久">进站排队久</option>
          <option value="走错站台">走错站台</option>
          <option value="换乘没接上">换乘没接上</option>
          <option value="预测偏保守">预测偏保守</option>
          <option value="其他">其他</option>
        </select>
        <span id="fbState" class="note"></span>
      </div></div>`;
  }
  function attachFeedbackBar(containerSel, ctx){
    const host=$(containerSel); if(!host) return;
    const old=$('#fbBar'); if(old) old.remove();
    FB_CTX = Object.assign({}, ctx||{});
    host.insertAdjacentHTML('beforeend', feedbackBar(FB_CTX));
    const reason=$('#fbReason'); if(reason) reason.value='';
    const send=async result=>{
      const btn=$(result==='caught'?'#fbCaught':'#fbMissed'); if(!btn) return;
      btn.disabled=true;
      try{
        await postJson('/api/feedback', Object.assign({
          deviceId: deviceId(), from:FB_CTX.from, to:FB_CTX.to, result,
          reason: reason?reason.value:''
        }, FB_CTX.tripId?{tripId:FB_CTX.tripId}:{}, FB_CTX.pBoard!=null?{pBoard:FB_CTX.pBoard}:{},
           FB_CTX.queryDate?{queryDate:FB_CTX.queryDate}:{},
           (FB_CTX.actionNo||window.__lastActionNo)?{actionNo:FB_CTX.actionNo||window.__lastActionNo}:{}), 15000);
        const st=$('#fbState'); if(st) st.textContent='✓ 已收到，谢谢！';
        toast('已记录真实结果，用于校准预测');
        ['#fbCaught','#fbMissed'].forEach(s=>{const b=$(s); if(b) b.disabled=false;});
      }catch(e){
        btn.disabled=false;
        const st=$('#fbState'); if(st) st.textContent='提交失败：'+(e.message||'请重试');
      }
    };
    const c=$('#fbCaught'); if(c) c.addEventListener('click', ()=>send('caught'));
    const m=$('#fbMissed'); if(m) m.addEventListener('click', ()=>send('missed'));
  }
  function bindPlanExtras(){
    const f=$('#favBtn'); if(f) f.addEventListener('click', ()=>addFavorite(currentPlan.from,currentPlan.to));
    const l=$('#toLastBtn'); if(l) l.addEventListener('click', ()=>{
      showView('last'); updateLastOD();
      setTimeout(()=>$('#lastResult').scrollIntoView({behavior:'smooth'}),200);
    });
    const s=$('#shareBtn'); if(s) s.addEventListener('click', async ()=>{
      const url = location.origin + '/?from=' + encodeURIComponent(currentPlan.from) + '&to=' + encodeURIComponent(currentPlan.to);
      try{ await navigator.clipboard.writeText(url); toast('链接已复制，发给朋友可直接打开这次查询'); }
      catch(e){ openModal('分享链接', `<div class="note">复制下面的链接发给朋友：</div><div class="mono" style="margin-top:8px;word-break:break-all;font-size:calc(12.5px * var(--fs-scale))">${esc(url)}</div>`); }
    });
    bindCollapse(); bindJourneyStops(); bindFallback();
  }

  /* 票价二次校准：页面先用耗时粗估渲染，随后用 /api/fare（站序×平均站距）覆盖 */
  async function hydrateFare(sel, from, to){
    try{
      const d = await get(`/api/fare?from=${encodeURIComponent(from)}&to=${encodeURIComponent(to)}`, 8000);
      if(!d || d.fee==null) return;
      $$(sel+' .fare-val').forEach(b=>{
        b.textContent = b.textContent.replace(/(\d+)\s*元/, `${d.fee} 元`);
        b.title = d.note || b.title || '';
      });
    }catch(e){ /* 保留前端估算值 */ }
  }
  /* 日常出行方案渲染：首班 / 最近班 / 分段 / 车次表 / 票价，一站看全 */
  function renderDaily(res, p){
    if(res.none || !res.nextTrain){
      $('#planResult').innerHTML = `<div class="alert warn">${esc(res.message||'当日未找到可用的日常出行方案，请调整站点或时刻。')}</div>`;
      return;
    }
    const nt = res.nextTrain, ft = res.firstTrain;
    const fare = res.fare||{}, head = res.headwayMin;
    const isCross = !res.sameLine;
    const ntb = res.nextTrainB;
    const ftb = res.firstTrainB;

    // 出发卡：最近一班（核心）
    const dep = nt.depTime, arr = (ntb||nt).arrTime;
    const totalMin = res.totalMin || nt.travelMin;
    let hero = `<div class="card pad"><div class="sect-h">现在出发 · 最近一班</div>
      <div class="hero-time" style="padding:14px 0 6px"><div class="big">${esc(dep)}</div>
        <span class="line-badge">${esc(nt.end||'')}</span></div>
      <div class="meta-grid">
        <div><span>到达 ${esc(p.to)}</span><b>${esc(arr)}</b></div>
        <div><span>全程耗时</span><b>${num(totalMin)} 分钟</b></div>
        <div><span>参考票价</span><b>${fare.fee!=null?fare.fee+' 元':'—'}</b></div>
        ${isCross?`<div><span>换乘</span><b>${esc(res.transferStation||'')} · 步行 ${num(res.transferBufferMin)} 分</b></div>`:''}
      </div>`;
    if(isCross && ntb){
      hero += `<div class="route-strip" style="margin-top:12px">
        <div class="rs-seg"><span class="rs-line">第 1 段</span> ${esc(p.from)} <b>${esc(nt.depTime)}</b> → ${esc(res.transferStation)} <b>${esc(nt.arrTime)}</b></div>
        <div class="rs-seg"><span class="rs-line">换乘</span> 步行约 ${num(res.transferBufferMin)} 分钟</div>
        <div class="rs-seg"><span class="rs-line">第 2 段</span> ${esc(res.transferStation)} <b>${esc(ntb.depTime)}</b> → ${esc(p.to)} <b>${esc(ntb.arrTime)}</b></div>
      </div>`;
    }
    hero += `<div class="note" style="margin-top:10px">${esc(p.from)} → ${esc(p.to)} · 出发时刻 ${esc(res.atTime||'当前')} 之后最近一班${head?`，全天约每 ${head} 分钟一班`:''}。</div></div>`;

    // 首班卡
    let firstCard = `<div class="card pad"><div class="sect-h">今日首班车</div>
      <div class="meta-grid">
        <div><span>首班发车</span><b>${esc(ft.depTime)}</b></div>
        <div><span>到达 ${esc(p.to)}</span><b>${esc((ftb||ft).arrTime)}</b></div>
        <div><span>全天可用车次</span><b>${num(res.rideCount)} 班</b></div>
      </div></div>`;

    // 车次表（当天可用车次，滚动）
    const rides = res.rides||[];
    let rideList = '';
    if(rides.length){
      rideList = `<div class="card pad"><div class="sect-h">今日可用车次（发车时刻 · 点击展开沿途停靠）</div>
        <div id="dailyRides">${rides.slice(0,24).map((r,i)=>`
          <div class="hot-row" data-ride="${i}" style="cursor:pointer"><div>
            <b>${esc(r.depTime)}</b> 发 · ${esc(r.arrTime)} 到 · ${num(r.travelMin)} 分 · ${esc(r.end||'')}
            <span class="note" style="margin-left:6px">${esc(r.typeText||'')}</span>
          </div></div>`).join('')}</div>
        <div id="dailyRideDetail"></div>
        ${rides.length>24?`<div class="note" style="margin-top:6px">仅显示前 24 班，全天共 ${rides.length} 班。</div>`:''}
      </div>`;
    }

    // 收藏 + 票价说明
    const favBarHtml = `<div class="fav-bar"><button class="btn ghost sm" id="dFavBtn">收藏此路线</button>
      <button class="btn ghost sm" id="dShareBtn">复制分享</button></div>`;
    const fareNote = fare.note ? `<div class="note" style="margin-top:8px">${esc(fare.note)}${fare.source==='AMAP'?'（高德真实票价）':''}</div>` : '';

    $('#planResult').innerHTML = `
      <div class="alert ok"><b>日常出行方案</b> · 按 ${esc(res.atTime||'当前')} 出发推荐最近一班；末班车可达性请用「末班规划」模式。</div>
      ${hero}${firstCard}${rideList}${fareNote}${favBarHtml}`;
    $('#planResult').scrollIntoView({behavior:'smooth', block:'start'});

    // 绑定：车次展开沿途停靠
    $$('#dailyRides [data-ride]').forEach(row=>row.addEventListener('click', ()=>{
      const r = rides[+row.dataset.ride];
      const stops = (r&&r.stops)||[];
      $('#dailyRideDetail').innerHTML = `<div class="note" style="margin-top:8px"><b>${esc(r.depTime)} 车沿途停靠</b>（${p.from} → ${p.to}）：<br/>`
        + stops.filter(s=>s.isFrom||s.isTo||s.isTransfer).map(s=>`${esc(s.name)} ${esc(s.time)}`).join(' · ')
        + `</div>`;
    }));
    $('#dFavBtn').addEventListener('click', ()=>addFavorite(p.from, p.to));
    $('#dShareBtn').addEventListener('click', ()=>{
      const u = location.origin+location.pathname+'?from='+encodeURIComponent(p.from)+'&to='+encodeURIComponent(p.to);
      if(navigator.clipboard) navigator.clipboard.writeText(u).then(()=>toast('分享链接已复制')).catch(()=>toast(u));
      else toast(u);
    });
  }

  function renderPlan(res, p){
    const kind = res.detailKind || 'NONE';
    const detail = Object.assign({}, res.detail || {}, {from:p.from, to:p.to});
    const hasResult = (kind==='LAST' && !!detail.last) || (kind==='JOURNEY' && !!detail.best);
    // F9 修复：无结果时给出明确空态与重试，而不是空白结果区
    let main = hasResult ? '' : `<div class="card pad" id="planEmpty">
      <div class="sect-h" style="margin-bottom:8px"><h3>没有找到可赶上的方案</h3><span>可以换站点/日期再试</span></div>
      <div class="note">${esc(res.message||'当前条件下没有可用方案。请确认站名、出发日期与时刻，或换一个目的地。')}</div>
      <button class="btn ghost sm" id="emptyRetryBtn" type="button" style="margin-top:10px">重新规划</button>
    </div>`;
    if(hasResult && kind==='LAST') main = renderLast(detail);
    else if(hasResult && kind==='JOURNEY') main = renderJourney(detail, true);
    CUR = {res, p, sel: res.recommended};
    const fb = hasResult ? '' : fbEntry({from:p.from, to:p.to,
      ...(res.calendarInfo && res.calendarInfo.date ? {date:res.calendarInfo.date} : {})});
    const conf = detail.confidence || res.confidence;
    $('#planResult').innerHTML =
      (hasResult ? trustBanner(conf) : '') +
      (res.options && res.options.length ? optionsPanel(res) : '') +
      `<div id="detailBox">${main}</div>` +
      (hasResult ? favBar() : '') + fb + confFooter(detail);
    bindPlanExtras();
    bindOptionRows();
    const er=$('#emptyRetryBtn'); if(er) er.addEventListener('click', ()=>search());
    if(hasResult){
      const lt=(detail.last)||(detail.best&&detail.best.trip)||{};
      attachFeedbackBar('#planResult', {
        from:p.from, to:p.to,
        tripId: lt.tripId || detail.tripId || null,
        pBoard: lt.pBoard != null ? lt.pBoard : null,
        queryDate: (res.calendarInfo && res.calendarInfo.date) || p.date || null
      });
    }
    hydrateFare('#planResult', p.from, p.to);
    if(hasResult){
      const selOpt=(res.options||[]).find(o=>o.id===CUR.sel)||{};
      CUR.detailSegs = detail.segs || [];
      renderRouteMap(p.from, p.to, selOpt.via || (detail.best && detail.best.transferStation) || '', CUR.detailSegs);
    }
  }

  /* ---------- 方案对比面板（四种偏好共用同一份候选集） ---------- */
  function optionsPanel(res){
    const opts = res.options || [];
    const sev = o => (o.crowd && o.crowd.severity) || 'low';
    const rows = opts.map(o=>{
      const name = o.transferCount===0 ? '直达' : esc(o.transferStation||'—') + ' 换乘';
      const hot = (o.tags||[]).filter(t=>['最快','最不挤','最晚出发'].includes(t))
        .map(t=>`<span class="badge info">${esc(t)}</span>`).join('');
      return `<div class="opt-row ${o.id===CUR.sel?'sel':''} ${(o.missed||o.overLimit)?'missed':''}" data-opt="${esc(o.id)}">
        <div>
          <div class="opt-name">${name}
            ${o.recommended?'<span class="badge ok">推荐</span>':''}
            ${o.personalized?'<span class="badge info" title="已按「我的」页保存的权重排序">个性化</span>':''}
            ${o.missed?'<span class="badge muted">已错过</span>':''}
            ${o.overLimit?`<span class="badge muted" title="${esc(o.excludeReason||'')}">绕行较久</span>`:''}${hot}
          </div>
          <div class="opt-sub">${esc(o.latestDeparture||'—')} 出发 → ${esc(o.arriveDestination||'—')} 到达 ·
            ${o.transferCount===0?'不换乘':o.transferCount+' 次换乘'}${o.vsFastest?` · 比最快慢 ${num(o.vsFastest)} 分钟`:''}</div>
        </div>
        <div class="opt-metrics">
          <div><b>${num(o.totalMin)}</b><span>全程/分钟</span></div>
          <div><b class="crowd-${sev(o)}">${esc(o.crowdLevel||'—')}</b><span>拥挤度 ${num(o.crowdIndex)}</span></div>
          <div><b>${esc(o.latestDeparture||'—')}</b><span>最晚出发</span></div>
        </div>
      </div>`;
    }).join('');
    const catchN = opts.filter(o=>o.catchable).length;
    const title = `${esc(res.modeLabel||'')} · ${catchN} 个可赶上的方案`
      + (opts.length>catchN ? `（共 ${opts.length} 个候选）` : '');
    const alert = res.none
      ? `<div class="alert risk" style="margin-bottom:10px"><div><b>没有能赶上你期望时刻的方案</b><br/>${esc(res.message||'')}</div></div>`
      : '';
    return `<div class="card pad opt-panel">
      <div class="opt-head">
        <div>
          <div class="opt-title">${title}</div>
          <div class="opt-reason">${esc(res.recommendReason || res.message || '')}</div>
        </div>
        <button class="btn ghost sm" id="optHelp">偏好怎么算的？</button>
      </div>
      ${alert}
      <div class="opt-list">${rows}</div>
      <div class="note" style="margin-top:10px">所有方案都已通过车次级载客校验（只含真正能到目的站的载客列车）；
        拥挤度为客流规律推演值（SIMULATED），非实时车厢载重。<b>点任意一行</b>可查看该方案的完整分段与停靠核对。</div>
    </div>`;
  }

  function bindOptionRows(){
    $$('.opt-row').forEach(el=>el.addEventListener('click', ()=>pickOption(el.dataset.opt)));
    const h = $('#optHelp'); if(h) h.addEventListener('click', openPrefHelp);
  }

  /* 切换方案：换乘站作为 via 传给后端，分段/时刻与该方案完全同源 */
  async function pickOption(id){
    if(!CUR || !CUR.res) return;
    const opt = (CUR.res.options||[]).find(o=>o.id===id);
    if(!opt) return;
    CUR.sel = id;
    $$('.opt-row').forEach(el=>el.classList.toggle('sel', el.dataset.opt===id));
    // 切方案时线路图也要跟着刷新（含点回推荐方案）
    if(opt.recommended || CUR.res.sameLine){
      renderRouteMap(CUR.p.from, CUR.p.to, opt.via || '', CUR.detailSegs||[]);
      return;   // 详情已经是它 / 同线只有一个方案
    }
    const box = $('#detailBox'); if(!box) return;
    box.innerHTML = '<div class="card pad"><div class="note">正在加载该方案的分段详情…</div></div>';
    try{
      const params = {from:CUR.p.from, to:CUR.p.to};
      ['date','calendar','transferWalk'].forEach(k=>{ if(CUR.p[k]) params[k]=CUR.p[k]; });
      if(opt.via) params.via = opt.via;
      const d = await get('/api/journey?'+new URLSearchParams(params), 90000);
      box.innerHTML = renderJourney(Object.assign({}, d, {from:CUR.p.from, to:CUR.p.to}), true);
      bindCollapse(); bindJourneyStops(); bindFallback();
      hydrateFare('#detailBox', CUR.p.from, CUR.p.to);
      CUR.detailSegs = d.segs || [];
      renderRouteMap(CUR.p.from, CUR.p.to, opt.via || (d.best && d.best.transferStation) || '', CUR.detailSegs);
    }catch(e){
      box.innerHTML = errorCard(e, '方案详情加载失败', ()=>pickOption(id));
    }
  }

  function openPrefHelp(){
    openModal('四种出行偏好怎么算', `<div style="font-size:calc(13px * var(--fs-scale));line-height:1.85">
      <b>前提：安全不可让渡</b><br/>
      四种偏好都只在<b>已通过车次级载客校验</b>的候选方案里排序——回库车、调试车、半路折返的区间车
      永远不会因为"更快"或"更空"被推荐出来。<br/><br/>
      <b>末班车安全优先</b>：按最晚可出发时间倒序。能多晚出门就多晚出门，是深夜场景的默认口径。<br/>
      <b>用时最短</b>：按全程耗时（含换乘步行缓冲）升序，同耗时取更晚出发。<br/>
      <b>换乘最少</b>：按换乘次数升序，同次数内取用时最短。<br/>
      <b>避开拥挤</b>：按全程平均拥挤度升序，同时给出最挤的一段在哪个站。深夜时段整体客流低，
      各方案差异常常只有 1–2 分，此时会明确提示并按用时兜底，而不是假装排序有意义。<br/><br/>
      <span class="mock-flag">数据分级</span> 时刻/耗时/换乘次数来自时刻表校验（REAL），拥挤度为
      确定性推演（SIMULATED），接入 AFC 客流后自动替换。
    </div>`);
  }

  let fbArgs = null;
  function fbEntry(args, hint){
    fbArgs = args||null;
    return `<div class="card pad" style="margin-top:14px">
      <div class="sect-h" style="margin-bottom:8px"><h3>赶不上怎么办</h3>
      <button class="btn ghost sm" id="fbBtn">看看还有什么办法</button></div>
      <div class="note" style="margin-bottom:8px">${esc(hint||'压缩余量、换邻近站、打车估算——没有数据支撑的方案会直接说明算不了')}</div>
      <div id="fbBox"></div></div>`;
  }
  function bindFallback(){ const b=$('#fbBtn'); if(b) b.addEventListener('click', runFallback); }
  async function runFallback(){
    const b=$('#fbBtn'), box=$('#fbBox'); if(!b||!box||!fbArgs) return;
    b.disabled=true; b.textContent='计算中…';
    box.innerHTML='<div class="note">正在按末班时刻、站间里程与步行假设重算…</div>';
    try{ box.innerHTML = renderFallback(await get('/api/fallback?'+new URLSearchParams(fbArgs), 90000)); }
    catch(e){ box.innerHTML = errorCard(e, '兜底方案计算失败', ()=>runFallback()); }
    finally{ b.disabled=false; b.textContent='看看还有什么办法'; }
  }
  const FB_LABEL = {EARLIER_TRIP:'压缩余量',NEIGHBOR_STOP:'邻近站',PARTIAL_TAXI:'地铁+打车',TAXI_ESTIMATE:'打车估算',UNAVAILABLE:'暂无数据'};
  function renderFallback(d){
    if(!d) return '';
    if(d.status==='FEASIBLE') return `<div class="alert ok"><div><b>其实还赶得上</b><br/>${esc(d.message||'')}</div></div>`;
    const rows = (d.options||[]).map(o=>{
      const dt = o.detail||{}; let main;
      if(o.type==='EARLIER_TRIP'){
        main = `<span class="mono">${esc(dt.tripId||'')}</span> ${esc(dt.boardTime||'')} 发车 · 最晚 <b>${esc(dt.mustLeaveBy||'')}</b> 出门 · 步行压到 ${num(dt.walkTight)} 分钟`;
      }else if(o.type==='NEIGHBOR_STOP'){
        main = dt.reason ? esc(dt.reason) : `该站末班 ${esc(dt.boardTime||'')} · 多走 ${num(dt.walkExtraMinutes)} 分钟 · 需 ${esc(dt.mustLeaveBy||'')} 前出门 · 净收益 ${num(dt.netGainMinutes)} 分钟`;
      }else if(o.type==='PARTIAL_TAXI'){
        main = dt.reason ? esc(dt.reason) : `${esc(dt.lineNum||'')} ${esc(dt.boardTime||'')} 发车 → ${esc(dt.railTo||'')}（${esc(dt.arriveTransfer||'')} 到）· 再打车 ${num(dt.taxiDistanceKm)} km ≈ ${num((dt.taxiMinutesRange||[])[0])}–${num((dt.taxiMinutesRange||[])[1])} 分钟 · 需 ${esc(dt.mustLeaveBy||'')} 前出门`;
      }else if(o.type==='TAXI_ESTIMATE'){
        main = dt.reason ? esc(dt.reason) : `${num(dt.distanceKm)} km · 约 ${num((dt.minutesRange||[])[0])}–${num((dt.minutesRange||[])[1])} 分钟`;
      }else{ main = esc(dt.reason||''); }
      const flag = o.feasible?'<span class="badge ok">现在可行</span>':'<span class="badge muted">仅供参考</span>';
      const basis = (o.basis==='REAL'||o.basis==='DERIVED'||o.basis==='ESTIMATED')?srcTag(o.basis):'';
      let mapLink='';
      if(o.type==='NEIGHBOR_STOP' && dt.stopName){
        mapLink = `<a class="map-link" target="_blank" rel="noopener" href="https://uri.amap.com/search?keyword=${encodeURIComponent('成都地铁 '+dt.stopName)}">在高德地图查看「${esc(dt.stopName)}」位置</a>`;
      }else if((o.type==='TAXI_ESTIMATE'||o.type==='PARTIAL_TAXI') && (dt.taxiTo||dt.to||dt.from)){
        const dest = dt.taxiTo||dt.to||dt.from;
        mapLink = `<a class="map-link" target="_blank" rel="noopener" href="https://uri.amap.com/search?keyword=${encodeURIComponent(dest)}">在高德地图查看目的地「${esc(dest)}」</a>`;
      }
      const taxiNote = ((o.type==='TAXI_ESTIMATE'||o.type==='PARTIAL_TAXI') && !dt.reason)
        ? `<div class="note" style="margin-top:4px">口径：按站序里程 × 夜间经验车速折算的粗估区间，非平台实时报价；等车与绕行时间未计入。</div>`:'';
      return `<div class="trap" style="align-items:flex-start">
        <div style="flex:0 0 84px"><b>${esc(FB_LABEL[o.type]||o.type)}</b></div>
        <div style="flex:1">
          <div style="display:flex;gap:8px;flex-wrap:wrap;align-items:center"><b>${esc(o.title||'')}</b>${flag}${basis}</div>
          <div class="note" style="margin-top:4px">${main}</div>
          ${dt.note?`<div class="note" style="margin-top:4px">${esc(dt.note)}</div>`:''}
          ${mapLink?`<div style="margin-top:5px">${mapLink}</div>`:''}${taxiNote}
        </div></div>`;
    }).join('');
    const nb = MOCK.nightBus(fbArgs&&fbArgs.from||'');
    const nightBusHtml = d.status==='MISSED' ? `<div class="trap" style="align-items:flex-start">
      <div style="flex:0 0 84px"><b>夜班公交</b></div>
      <div style="flex:1"><div style="display:flex;gap:8px;flex-wrap:wrap;align-items:center"><b>${esc(nb.line)}</b><span class="badge muted">模拟参考</span></div>
      <div class="note" style="margin-top:4px">${esc(nb.to)} · 约 ${nb.wait} 分钟一班 · ${esc(nb.note)}</div></div></div>`:'';
    return `<div class="alert ${d.status==='MISSED'?'risk':'warn'}" style="margin-bottom:12px"><div><b>${esc(d.message||'')}</b></div></div>`
      + rows + nightBusHtml
      + `<div class="note" style="margin-top:10px">${esc(d.disclaimer||'以上为推算建议，实际以运营方公告与现场为准')}</div>`;
  }

  /* ---------- 末班车反推 ---------- */
  function updateLastOD(){
    const f=$('#from').value.trim(), t=$('#to').value.trim();
    $('#lastOD').textContent = (f&&t) ? `${f} → ${t}` : '未设置起终点';
  }
  async function latest(){
    const from=$('#from').value.trim(), to=$('#to').value.trim();
    if(!from||!to){ toast('请先在路线规划里填写出发站和目的站'); showView('plan'); return; }
    if(from===to) return toast('出发站与目的站不能相同');
    const at = ($('#atTime').value||'').trim();
    if(at && !/^\d{1,2}:\d{2}$/.test(at)) return toast('期望时刻格式应为 HH:MM，例如 23:55');
    const btn=$('#latestBtn'); btn.disabled=true; const old=btn.textContent; btn.textContent='反推中…';
    const p={from,to};
    p.deviceId=deviceId();
    if($('#date').value) p.date=$('#date').value;
    if($('#calendar').value && $('#calendar').value!=='auto') p.calendar=$('#calendar').value;
    if(at) p.time=at;
    const walk=parseInt($('#walkMin').value,10), buf=parseInt($('#bufMin').value,10);
    if(!isNaN(walk)) p.walk=walk;
    if(!isNaN(buf)) p.buffer=buf;
    try{
      const d = await get('/api/latest-departure?'+new URLSearchParams(p), 90000);
      $('#lastResult').innerHTML = renderLatest(d, from, to);
      loadSuccessRate({from, to, date:p.date, calendar:p.calendar, atTime:at||undefined}); // S1：末班车查询后加载成功率
      hydrateFare('#lastResult', from, to);
      startLeaveTimer(d && d.times && d.times.latestLeaveHome, d && d.calendarInfo && d.calendarInfo.date);
      bindPlanExtras();
      bindLastExtras();
      if(d && d.lastTrip){
        attachFeedbackBar('#lastResult', {
          from: from, to: to,
          tripId: d.lastTrip.tripId || null,
          pBoard: (d.times && d.times.pBoard) != null ? d.times.pBoard : null,
          queryDate: (d.calendarInfo && d.calendarInfo.date) || $('#date').value || null
        });
      }
      $('#lastResult').scrollIntoView({behavior:'smooth', block:'start'});
    }catch(e){
      toast(e.message||'反推失败');
    }finally{ btn.disabled=false; btn.textContent=old; }
  }

  let leaveTimerH=null;
  // F2 修复：倒计时必须认乘车日期；非当天不演倒计时，跨日由 Date 相减处理
  function startLeaveTimer(timeStr, dateStr){
    if(leaveTimerH){ clearInterval(leaveTimerH); leaveTimerH=null; }
    const el=$('#leaveTimer'); if(!el||!timeStr||!/^\d{1,2}:\d{2}$/.test(timeStr)) return;
    const m=/^(\d{1,2}):(\d{2})$/.exec(timeStr);
    const hh=+m[1], mm=+m[2];
    if(hh>23||mm>59){ el.textContent='建议出门时间格式异常：'+timeStr; return; }
    // 有日期：以该日期为基准构造目标时刻；无日期则退化为今天
    let base;
    if(dateStr && /^\d{4}-\d{2}-\d{2}$/.test(dateStr)){
      const [y,mo,da]=dateStr.split('-').map(Number);
      base=new Date(y, mo-1, da);
    }else{
      base=new Date();
    }
    // 非乘车当天：明确不演倒计时，避免制造毫无意义的紧迫感
    if(localDateStr(base)!==localDateStr(new Date())){
      el.classList.remove('over');
      el.textContent='查询日期为 '+dateStr+'，倒计时仅在乘车当天显示';
      return;
    }
    const target=new Date(base.getFullYear(), base.getMonth(), base.getDate(), hh, mm);
    const tick=()=>{
      const rest=target - new Date(); // 毫秒差，跨日由 Date 自动处理
      if(rest<=0){
        el.classList.add('over');
        el.textContent='已过建议出门时间——若仍在途中，请看下方「赶不上怎么办」';
        clearInterval(leaveTimerH); leaveTimerH=null; return;
      }
      const mins=Math.floor(rest/60000), secs=Math.floor((rest%60000)/1000);
      el.classList.remove('over');
      el.textContent='⏳ 距最晚出门 '+timeStr+' 还有 '+mins+' 分 '+String(secs).padStart(2,'0')+' 秒';
    };
    tick(); leaveTimerH=setInterval(tick,1000);
  }

  function renderLatest(x, from, to){
    x=x||{};
    window.__lastLeave = (x.times && x.times.latestLeaveHome) || '';
    const fbArgsObj=(()=>{
      const a={from: x.from||from, to: x.to||to};
      if(x.assumedWalk!=null) a.walk=x.assumedWalk;
      if(x.assumedBuffer!=null) a.buffer=x.assumedBuffer;
      if(x.queriedAt) a.time=x.queriedAt;
      if(x.calendarInfo&&x.calendarInfo.date) a.date=x.calendarInfo.date;
      return a;
    })();
    if(!x||!x.lastTrip){
      const next = x&&x.nextServiceDate?`<br/>下一有服务的日期：<b>${esc(x.nextServiceDate)}</b>`:'';
      return `<div class="card pad"><div class="alert risk"><div><b>${esc((x&&x.message)||'当日该方向已无载客车次')}</b>${next}</div></div></div>`
        + fbEntry(fbArgsObj) + confFooter(x);
    }
    const t=x.times||{}, lt=x.lastTrip;
    const slack=(x.slackMinutes==null)?null:Number(x.slackMinutes);
    const rows=(x.steps||[]).map(s=>{
      const label=({WALK:'步行到站',WAIT:'安检与候车',RIDE:'乘车',TRANSFER:'站内换乘'})[s.type]||s.type;
      let detail;
      if(s.type==='RIDE') detail=`${s.routeNum||''} ${s.tripId||''} ${s.depTime||''} → ${s.arrTime||''}`;
      else if(s.type==='TRANSFER') detail=`${s.station||''} · 约 ${s.minutes} 分钟`;
      else detail=`${s.from||''}${s.to?(' → '+s.to):''} · ${s.minutes} 分钟`;
      return `<div class="trap"><div style="flex:0 0 88px"><b>${esc(label)}</b></div><div style="flex:1">${esc(detail)}</div></div>`;
    }).join('');
    return `${trustBanner(x.confidence)}
      <div class="result-grid">
        <div class="card">
          <div class="hero-time">
            <div class="big">${esc(t.latestLeaveHome||'—')}<small>最晚出门</small></div>
            <div style="flex:1">
              <div style="display:flex;gap:8px;flex-wrap:wrap;margin-bottom:6px">
                <span class="badge ${x.feasibleNow?'ok':'risk'}">${x.feasibleNow?'现在出发来得及':'已赶不上'}</span>
                ${srcTag(lt.dataBasis)}
              </div>
              <div class="meta-grid">
                <div class="meta">最晚上车<b>${esc(t.latestBoard||'—')}</b></div>
                <div class="meta">最晚到站<b>${esc(t.latestArriveStation||'—')}</b></div>
                <div class="meta">推荐车次<b class="mono">${esc(lt.tripId||'—')}</b></div>
                <div class="meta">预计到达<b>${esc(lt.arriveTime||'—')}</b></div>
              </div>
              ${slack!=null?`<div class="prob"><div class="lbl"><span>${slack>=0?'还能磨蹭':'已超出建议出门时间'}</span><span>${Math.abs(slack)} 分钟</span></div>
                <div class="bar"><i style="width:${Math.max(2,Math.min(100,Math.abs(slack)))}%"></i></div></div>`:''}
            </div>
          </div>
        </div>
        <div class="card pad">
          <div style="display:flex;gap:10px;flex-wrap:wrap">
            <span class="badge muted">步行 ${esc((x.assumptions||{}).walk)} 分钟</span>
            <span class="badge muted">实际余量 ${esc(x.effectiveBuffer)} 分钟</span>
            ${x.guardMinutes?`<span class="badge warn">推算时刻 · 已含 ${esc(x.guardMinutes)} 分钟余量</span>`:''}
            ${lt.transferCount?`<span class="badge line">换乘 ${esc(lt.transferCount)} 次</span>`:''}
          </div>
          ${Number(x.personalBufferMinutes)>0?`<div class="note" style="margin-top:10px">🧍 个人缓冲：为你多留了 <b>${num(x.personalBufferMinutes)}</b> 分钟${x.feasibleNow && x.feasibleWithoutPersonalBuffer===false?'，正是这几分钟让这一班从「赶不上」变成「来得及」':''}。<span style="color:#64748b">${esc(x.personalBufferNote||'')}</span></div>`:''}
          <div class="alert ${x.feasibleNow?'ok':'risk'}" style="margin-top:12px"><div>${esc(
            x.feasibleNow?`现在出门，${t.latestLeaveHome} 之前离开即可赶上 ${t.latestBoard} 的 ${lt.tripId}`:(x.message||'已赶不上当日末班车')
          )}</div></div>
          ${x.feasibleNow?`<div class="leave-timer" id="leaveTimer">正在计算倒计时…</div>
            <button class="btn ghost sm" style="margin-top:10px" id="remBtn">添加出门提醒</button>`:''}
          ${x.searchNote?`<div class="note" style="margin-top:10px">${esc(x.searchNote)}</div>`:''}
          <div class="note" style="margin-top:10px">${esc(x.disclaimer||'以上时刻为推算建议，实际以车站公告为准')}</div>
        </div>
      </div>
      <div class="card pad" style="margin-top:14px">
        <div class="sect-h" style="margin-bottom:6px"><h3>从出门到上车的每一步</h3><span>时刻均由末班车反推</span></div>
        ${rows}
      </div>
      ${x.feasibleNow?'':fbEntry(fbArgsObj)}
      ${confFooter(x)}`;
  }
  function bindLastExtras(){
    const r=$('#remBtn'); if(r) r.addEventListener('click', ()=>{
      addReminder(window.__lastLeave||'', currentPlan?currentPlan.from:'', currentPlan?currentPlan.to:'');
    });
  }

  /* ---------- 动态登车窗口：融合进末班车安全页 ---------- */
  let bwTimerH=null, bwSeconds=0;
  async function boardWindow(){
    const from=$('#from').value.trim(), to=$('#to').value.trim();
    if(!from||!to){ toast('请先在路线规划里填写出发站和目的站'); showView('plan'); return; }
    const at=($('#atTime').value||'').trim();
    if(at && !/^\d{1,2}:\d{2}$/.test(at)) return toast('期望时刻格式应为 HH:MM，例如 23:55');
    const p={from,to};
    if($('#date').value) p.date=$('#date').value;
    if($('#calendar').value && $('#calendar').value!=='auto') p.calendar=$('#calendar').value;
    if(at) p.time=at;
    const walk=parseInt($('#walkMin').value,10), buf=parseInt($('#bufMin').value,10);
    if(!isNaN(walk)) p.walk=walk;
    if(!isNaN(buf)) p.buffer=buf;
    const prof=$('#bwProfile').value;
    if(prof!=='normal') p.profile=prof;
    const delay=parseInt($('#bwDelay').value,10), crowd=parseInt($('#bwCrowd').value,10);
    if(!isNaN(delay)&&delay>0) p.delay=delay;
    if(!isNaN(crowd)) p.crowd=crowd;
    const btn=$('#bwBtn'); btn.disabled=true; const old=btn.textContent; btn.textContent='计算中…';
    try{
      const d=await get('/api/boarding-window?'+new URLSearchParams(p), 90000);
      $('#bwResult').innerHTML=renderBoardWindow(d);
      bindBwExtras();
      loadBwActions();
      bwSeconds=d.actionSeconds||0;
      if(bwTimerH){ clearInterval(bwTimerH); bwTimerH=null; }
      if(d.status==='OK'){
        const el=$('#bwTimer');
        bwTimerH=setInterval(()=>{
          if(bwSeconds>0) bwSeconds--;
          if(el){
            if(bwSeconds<=0){
              el.textContent='行动窗口已耗尽，正在为你计算兜底方案…'; el.classList.add('over');
              clearInterval(bwTimerH); bwTimerH=null;
              // 真正的闭环：窗口耗尽后自动重算一次，拿回赶不上的兜底方案，无需用户再点按钮
              const now=new Date();
              const hh=String(now.getHours()).padStart(2,'0'), mm=String(now.getMinutes()).padStart(2,'0');
              $('#atTime').value=hh+':'+mm;
              boardWindow();
            }
            else el.textContent='剩余可行动 '+Math.floor(bwSeconds/60)+' 分 '+String(bwSeconds%60).padStart(2,'0')+' 秒';
          }
        },1000);
      }
      $('#bwResult').scrollIntoView({behavior:'smooth',block:'start'});
    }catch(e){ toast(e.message||'登车窗口计算失败'); }
    finally{ btn.disabled=false; btn.textContent=old; }
  }
  function renderBoardWindow(d){
    d=d||{};
    window.__bwCtx={from:d.from||'',to:d.to||'',tripId:d.tripId||'',pBoardPct:d.pBoardPct};
    const pct=d.pBoardPct||0;
    const ok=d.status==='OK';
    const pcls=pct>=70?'ok':pct>=40?'warn':'risk';
    const bcls=ok?'line':'risk';
    const levelText={high:'高把握',medium:'中等',low:'低把握',none:'无把握'}[d.level]||d.level||'';
    const opts=(d.fallbackOptions||[]).map(o=>{
      const dd=o.detail||{}; let detail='';
      if(o.type==='TAXI_ESTIMATE') detail=`里程约 ${esc(dd.distanceKm)} km · 车程 ${(dd.minutesRange||[]).join('–')} 分钟`;
      else if(o.type==='NEIGHBOR_STOP') detail=`多走 ${dd.walkExtraMinutes} 分钟，净收益 ${dd.netGainMinutes} 分钟`;
      else detail=dd.text||dd.reason||'';
      return `<div class="trap"><div style="flex:0 0 118px"><b>${esc(o.title)}</b></div><div style="flex:1">${esc(detail)} <span class="tag">${esc(o.basis||'NONE')}</span></div></div>`;
    }).join('') || '<div class="note">暂无兜底方案</div>';
    const basis=d.dataBasis||{};
    return `<div class="card pad" style="margin-top:14px">
      <div class="sect-h" style="margin-bottom:10px"><h3>我的登车窗口</h3><span>个人化推演 · 真实时刻 + 模拟扰动</span></div>
      <div class="result-grid">
        <div class="card">
          <div class="hero-time">
            <div class="big">${pct}<small>登车概率 %</small></div>
            <div style="flex:1">
              <div style="display:flex;gap:8px;flex-wrap:wrap;margin-bottom:6px">
                <span class="badge ${bcls}">${ok?'可登车':'已错过'}</span>
                <span class="badge ${pcls}">${esc(levelText)}</span>
                <span class="badge muted">${esc(d.profile||'normal')}</span>
              </div>
              <div class="prob"><div class="lbl"><span>推演登车概率</span><span>${pct}%</span></div>
                <div class="bar"><i style="width:${pct}%"></i></div></div>
              <div class="meta-grid">
                <div class="meta">发车时刻<b>${esc(d.latestBoard||'—')}</b></div>
                <div class="meta">最晚出门<b>${esc(d.leaveHome||'—')}</b></div>
                <div class="meta">站台拥挤<b>${esc(d.crowd??'—')} / 100</b></div>
                <div class="meta">模拟延误<b>${esc(d.delayMinutes??0)} 分钟</b></div>
              </div>
            </div>
          </div>
        </div>
        <div class="card pad">
          <div class="alert ${ok?'info':'risk'}"><div>${esc(d.decision||'暂无决策建议')}</div></div>
          ${ok?`<div class="leave-timer" id="bwTimer">剩余可行动 ${Math.floor((d.actionSeconds||0)/60)} 分 ${String((d.actionSeconds||0)%60).padStart(2,'0')} 秒</div>`:''}
          <div style="display:flex;gap:8px;flex-wrap:wrap;margin-top:10px">
            <button class="btn ghost sm bw-act" data-act="taxi">一键叫车</button>
            <button class="btn ghost sm bw-act" data-act="staff">通知站务</button>
            <button class="btn ghost sm bw-act" data-act="push">推送乘客</button>
          </div>
          <div class="note" style="margin-top:10px">数据口径：时刻 ${esc(basis.time||'—')} · 车次 ${esc(basis.trip||'—')} · 概率 ${esc(basis.serviceProb||'—')} · 拥挤 ${esc(basis.crowd||'—')} · 延误 ${esc(basis.delay||'—')}</div>
          <div class="note">${esc(d.disclaimer||'登车概率为推演值，非官方承诺')}</div>
        </div>
      </div>
      <div class="card pad" style="margin-top:14px">
        <div class="sect-h" style="margin-bottom:6px"><h3>赶不上时：可执行闭环</h3><span>${esc(d.fallbackMessage||'预案预加载，错过后自动启用')}</span></div>
        ${opts}
        <div class="note" id="bwLog" style="margin-top:10px"></div>
        <div class="sect-h" style="margin:14px 0 6px"><h3>动作流水</h3><span>真实写入 MySQL · 可追溯</span></div>
        <div id="bwActionList"><div class="note">加载中…</div></div>
      </div>
    </div>`;
  }
  function bindBwExtras(){
    $$('#bwResult .bw-act').forEach(b=>b.addEventListener('click',async()=>{
      const act=b.dataset.act;
      const ctx=window.__bwCtx||{};
      const label={taxi:'一键叫车',staff:'通知站务',push:'推送乘客'}[act]||'动作';
      b.disabled=true; const old=b.textContent; b.textContent='受理中…';
      try{
        const body={
          actionType:act, deviceId:deviceId(),
          from:ctx.from||'', to:ctx.to||'', tripId:ctx.tripId||'',
          pBoard:ctx.pBoardPct!=null?ctx.pBoardPct:null,
          detail:label+'：'+(ctx.from||'')+' → '+(ctx.to||'')
        };
        const r=await fetch('/api/boarding-window/action',{
          method:'POST',
          headers:Object.assign(authHeaders(),{'Content-Type':'application/json'}),
          body:JSON.stringify(body)
        });
        const j=await r.json().catch(()=>({}));
        if(!r.ok || (j.code!=null && j.code!==0)) throw new Error(j.msg||('HTTP '+r.status));
        const d=j.data||{};
        if(d.actionNo) window.__lastActionNo=d.actionNo;
        const log=$('#bwLog');
        if(log) log.innerHTML='<span class="badge ok" style="font-size:calc(10px * var(--fs-scale))">已受理</span> '
          +esc(label)+' 流水号 <b class="mono">'+esc(d.actionNo||'—')+'</b> · '
          +esc(d.acceptedAt||'')+' · '+esc(d.status||'');
        toast(label+'已受理，流水号 '+(d.actionNo||'—'));
        loadBwActions();
      }catch(e){
        toast(label+'失败：'+(e.message||'请稍后重试'));
      }finally{ b.disabled=false; b.textContent=old; }
    }));
  }
  async function loadBwActions(){
    const box=$('#bwActionList'); if(!box) return;
    try{
      const list=await get('/api/boarding-window/actions?deviceId='+encodeURIComponent(deviceId())+'&limit=10', 8000);
      if(!list||!list.length){ box.innerHTML='<div class="note">暂无动作记录</div>'; return; }
      const ST={ACCEPTED:['warn','已受理'],COMPLETED:['ok','已完成'],FEEDBACK:['info','已反馈']};
      box.innerHTML=list.map(a=>{
        const s=ST[a.status]||['muted',esc(a.status||'—')];
        const btn=a.status==='ACCEPTED'
          ? `<button class="btn ghost sm bw-done" data-no="${esc(a.actionNo)}" type="button" style="margin-left:8px">标记已完成</button>`:'';
        return `<div class="trap"><div style="flex:0 0 150px"><b class="mono">${esc(a.actionNo)}</b></div>
          <div style="flex:1">${esc(a.actionType)} · ${esc(a.from)} → ${esc(a.to)} · ${esc(a.createdAt)}
            <span class="badge ${s[0]}" data-action-status="${esc(a.status||'')}">${s[1]}</span>${btn}
            ${a.feedbackResult?`<span class="note"> · 反馈 ${esc(a.feedbackResult)}</span>`:''}
          </div></div>`;
      }).join('');
      $$('#bwActionList .bw-done').forEach(b=>b.addEventListener('click', async ()=>{
        b.disabled=true;
        try{
          await putJson('/api/boarding-window/action/'+encodeURIComponent(b.dataset.no)+'/status',
            {status:'COMPLETED', deviceId:deviceId()});
          toast('已标记为完成'); loadBwActions();
        }catch(e){ toast('状态更新失败：'+friendlyMsg(e)); b.disabled=false; }
      }));
    }catch(e){ box.innerHTML=errorCard(e, '动作流水加载失败', ()=>loadBwActions()); }
  }

  /* ---------- 单段 / 换乘结果 ---------- */
  function tlHtml(stops){
    return stops.map(s=>`<div class="tl-item ${s.isFrom?'from':''} ${s.isTo?'to':''} ${s.isTransfer?'tr':''}" data-station="${esc(s.name)}" title="查看该站设施与出口">
      <span class="t">${esc(s.time||s.depTime||'')}</span><span class="d"></span>
      <span class="name">${esc(s.name)}</span>
      ${s.isFrom?'<span class="tag">上车</span>':''}
      ${s.isTo?'<span class="tag">下车</span>':''}
      ${s.isTransfer?'<span class="tag tr">换乘站</span>':''}
      ${s.isTerminal?'<span class="tag">终点</span>':''}
    </div>`).join('');
  }
  // 点击时间轴上的站点 → 直接看该站出口、设施、拥挤度
  document.addEventListener('click', e=>{
    const it = e.target.closest && e.target.closest('.tl-item[data-station]');
    if(it){
      const st = it.getAttribute('data-station');
      $('#aroundStation').value = st;
      showView('around'); renderAround(st);
    }
  });
  function renderLast(d){
    if(d.none||!d.last) return `<div class="card pad"><div class="alert risk"><div><b>今日该方向已无满足条件的车次</b><br/>建议调整出发时间，或改用其他线路。</div></div></div>`;
    const last=d.last, traps=d.traps||[];
    const mins = t => { const p=String(t||'00:00').split(':'); return (parseInt(p[0],10)||0)*60 + (parseInt(p[1],10)||0); };
    // 模型返回的 nonService 含次日清晨回库车，与「看着更晚」的语境无关，这里只保留深夜时段并按时间排序
    const non=(d.nonService||[])
      .filter(t=>{ const v=mins(t.depTime); return v>=21*60 || v<5*60; })
      .sort((a,b)=>mins(a.depTime)-mins(b.depTime));
    const stops=last.stops||[];
    const fi=stops.findIndex(s=>s.isFrom), ti=stops.findIndex(s=>s.isTo);
    const js=(fi>=0&&ti>=fi)?stops.slice(fi,ti+1):stops;
    currentStops=js;
    const risk=d.warnCount>0?'MEDIUM':last.riskLevel;
    const nonHtml = non.length?`
      <div class="card pad" style="margin-top:14px">
        <div class="sect-h" style="margin-bottom:6px"><h3>这些车次看着更晚，但坐不上</h3><span class="badge risk">${non.length} 个</span></div>
        ${non.slice(0,5).map(t=>`
          <div class="trap"><div style="flex:0 0 92px"><b>${esc(t.depTime)}</b><div class="id">${esc(t.tripId)}</div></div>
          <div style="flex:1"><div>${esc(t.typeText)} · 终点「${esc(t.end)}」</div><div class="why">${esc(t.reason||'')}</div></div>
          <div class="p">${pct(t.serviceProb,2)}</div></div>`).join('')}
        ${non.length>5?`<div class="note" style="margin-top:8px">另有 ${non.length-5} 个未展开。</div>`:''}
      </div>`:'';
    const trapHtml = traps.length?`
      <div class="card pad" style="margin-top:14px">
        <div class="sect-h" style="margin-bottom:6px"><h3>折返车告警</h3><span class="badge warn">${traps.length} 个</span></div>
        ${traps.map(t=>`<div class="trap"><div style="flex:0 0 92px"><b>${esc(t.depTime||'—')}</b><div class="id">${esc(t.tripId||'')}</div></div>
        <div style="flex:1"><div>终点「${esc(t.end||'—')}」</div><div class="why">${esc(t.reason||'区间车 / 支线车，不到目标站')}</div></div>
        ${riskBadge(t.riskLevel||'MEDIUM')}</div>`).join('')}
      </div>`:'';
    const fare = MOCK.fareOf(d.from||'', d.to||'', last.travelMin);
    return `
      <div class="result-grid">
        <div class="card">
          <div class="hero-time">
            <div class="big">${esc(last.depTime)}<small>最晚发车</small></div>
            <div style="flex:1">
              <div style="display:flex;gap:8px;flex-wrap:wrap;margin-bottom:6px">
                ${lineBadge(d.line)}<span class="badge ${last.type==='full'?'ok':'warn'}">${esc(last.typeText||last.type||'')}</span>
                ${riskBadge(risk)}${coverageBadge(last.dataSource||(d.line&&d.line.dataCoverage))}
              </div>
              <div class="meta-grid">
                <div class="meta">到达目的站<b>${esc(last.arrTime)}</b></div>
                <div class="meta">全程耗时<b>${num(last.travelMin)} 分钟</b></div>
                <div class="meta">票价估算<b class="fare-val" title="${esc(fare.note||'')}">${fare.fee} 元</b></div>
                <div class="meta">列车终点<b>${esc(last.end)}</b></div>
              </div>
              <div class="prob"><div class="lbl"><span>可载客概率（模型判定）</span><span>${pct(last.serviceProb,2)}</span></div>
              <div class="bar"><i style="width:${Math.max(2,Math.min(100,(last.serviceProb||0)*100))}%"></i></div></div>
            </div>
          </div>
        </div>
        <div class="card pad">
          <div style="display:flex;gap:10px;flex-wrap:wrap">
            <span class="badge muted">可达车次 ${num(d.reachableCount)}</span>
            <span class="badge muted">已过滤不可乘车次 ${num(d.nonServiceCount)}</span>
            ${d.trapCount?`<span class="badge warn">折返车 ${num(d.trapCount)}</span>`:''}
          </div>
          <div class="alert ${d.warnCount>0?'risk':'ok'}" style="margin-top:12px">
            <div><b>${d.warnCount>0?'该方向存在风险车次':'推荐车次已通过列车级校验'}</b><br/>
            ${d.warnCount>0?'请以推荐车次为准，勿乘坐更晚的回库 / 区间车次。':'该车次停靠序列包含目的站，且未被模型判为非载客，可放心乘坐。'}</div>
          </div>
          ${d.next?`<div style="margin-top:12px" class="note">次日首班参考：<b>${esc(d.next.depTime)}</b>（${esc(d.next.typeText||'')}）</div>`:''}
        </div>
      </div>
      <div class="card pad" style="margin-top:14px">
        <div class="sect-h" style="margin-bottom:4px"><h3>沿途停靠核对</h3><button class="btn ghost sm" id="toggleStops">展开全部 ${js.length} 站</button></div>
        <div id="tlBox"><div id="timeline">${tlHtml(js.slice(0,8))}</div></div>
      </div>
      ${trapHtml}${nonHtml}`;
  }
  function bindCollapse(){
    const btn=$('#toggleStops'); if(!btn) return;
    btn.setAttribute('data-full','0');
    btn.addEventListener('click', ()=>{
      const tl=$('#timeline'); const full=btn.getAttribute('data-full')==='1';
      if(full){ tl.innerHTML=tlHtml(currentStops.slice(0,8)); btn.textContent='展开全部 '+currentStops.length+' 站'; btn.setAttribute('data-full','0'); }
      else{ tl.innerHTML=tlHtml(currentStops); btn.textContent='收起'; btn.setAttribute('data-full','1'); }
    });
  }
  /* 跨线换乘：每段「沿途停靠核对」的展开/收起（与同线 toggleStops 同口径） */
  function bindJourneyStops(){
    $$('.j-toggle-stops').forEach(btn=>{
      if(btn.dataset.bound==='1') return;
      btn.dataset.bound='1';
      btn.addEventListener('click', ()=>{
        const i=btn.dataset.seg;
        const box=$('.j-stops[data-seg="'+i+'"]');
        const stops=(window.__journeyStops||{})[i]||[];
        if(!box||!stops.length) return;
        const full=box.getAttribute('data-full')==='1';
        box.innerHTML=tlHtml(full?stops.slice(0,8):stops);
        box.setAttribute('data-full',full?'0':'1');
        btn.textContent=full?('展开全部 '+stops.length+' 站'):'收起';
      });
    });
  }
/* ============ 线路规划 · 换乘标注（零依赖 SVG 线路图） ============
     用后端 journey 返回的真实分段站点序列 + 内置站点坐标绘制线路图：
     按线路官方色画走向、标注起点/终点/换乘站，任何部署环境都能稳定显示。 */
  const STATION_COORDS = {"一品天下":[30.681,104.035],"三元":[30.705,104.128],"三官堂":[30.648,104.108],"三岔":[30.205,104.475],"世纪城":[30.573,104.075],"东光":[30.628,104.118],"东坡路":[30.654,104.032],"东大路":[30.645,104.105],"中医大省医院":[30.665,104.038],"九兴大道":[30.63,104.038],"九江北":[30.585,103.965],"二仙桥":[30.688,104.113],"人民公园":[30.658,104.058],"人民北路":[30.69,104.072],"倪家桥":[30.621,104.062],"净居寺":[30.632,104.115],"凤溪河":[30.685,103.988],"前锋路":[30.676,104.083],"北站西二路":[30.694,104.07],"华兴":[30.632,104.13],"华西坝":[30.641,104.062],"双桥路":[30.647,104.118],"双流机场2航站楼东":[30.578,103.95],"双流西站":[30.575,103.925],"四川师大":[30.621,104.112],"回龙":[30.515,104.055],"培风":[30.662,104.012],"天府商务区":[30.552,104.072],"天府广场":[30.657,104.066],"天府机场1号2号航站楼":[30.315,104.435],"天府机场北":[30.325,104.44],"天府站":[30.425,104.19],"太平园":[30.616,104.038],"娇子立交":[30.623,104.128],"孵化园":[30.585,104.065],"小南街":[30.661,104.05],"市一医院":[30.63,104.052],"市二医院":[30.674,104.083],"怡心湖":[30.548,104.025],"惠王陵":[30.662,104.145],"成都东客站":[30.64,104.14],"成都西站":[30.672,104.015],"文化宫":[30.673,104.028],"新南门":[30.642,104.075],"春熙路":[30.656,104.082],"机投桥":[30.65,104.01],"槐树店":[30.665,104.105],"武青南路":[30.633,104.015],"洞子口":[30.702,104.038],"海昌路":[30.585,104.095],"火车北站":[30.699,104.075],"火车南站":[30.598,104.065],"牛王庙":[30.646,104.1],"犀浦":[30.748,103.985],"玉双路":[30.671,104.093],"珠江路":[30.545,104.055],"理工大学":[30.681,104.128],"琉璃场":[30.615,104.122],"省体育馆":[30.631,104.06],"省骨科医院":[30.677,104.05],"神仙树":[30.623,104.048],"福田":[30.265,104.43],"红星桥":[30.68,104.078],"红牌楼":[30.615,104.048],"羊犀立交":[30.682,104.025],"西北桥":[30.69,104.048],"西南交大":[30.69,104.04],"西博城":[30.508,104.075],"金府":[30.7,104.03],"金石路":[30.632,104.155],"金融城东":[30.59,104.09],"锦城大道":[30.595,104.055],"青羊宫":[30.665,104.048],"韦家碾":[30.712,104.055],"驷马桥":[30.7,104.085],"骡马市":[30.671,104.066],"高升桥":[30.615,104.04],"高朋大道":[30.615,104.028],"龙桥路":[30.565,104.035],"龙港":[30.51,104.115],"龙爪堰":[30.64,104.02],"科学城":[30.545,104.06],"五根松":[30.51,104.07],"华阳":[30.55,104.075],"成都医学院":[30.8,104.18],"双流机场1航站楼":[30.578,103.948],"万盛":[30.7,103.865],"西河":[30.73,104.18],"华桂路":[30.79,104.06],"兰家沟":[30.5,103.98],"望丛祠":[30.815,103.875],"黄田坝":[30.69,103.945],"新平":[30.52,103.87],"瓦窑滩":[30.72,104.29],"龙安":[30.7,104.33],"石佛":[30.76,104.05],"蜀鑫路":[30.72,103.99],"龙泉驿火车站南":[30.56,104.27],"龙泉驿":[30.555,104.265],"金星":[30.45,103.92],"高洪":[30.64,103.9],"资阳北站":[30.12,104.64],"宽窄巷子":[30.664,104.055],"文殊院":[30.679,104.068],"太升南路":[30.673,104.075],"磨子桥":[30.637,104.078],"锦江宾馆":[30.649,104.062],"东大街":[30.653,104.09],"牛市口":[30.646,104.1],"万年场":[30.652,104.122]};
  const LINE_COLORS = {'1':'#222A8C','2':'#EB5A35','3':'#D5006A','4':'#00AA58','5':'#a23e92','6':'#BE7331','7':'#6DC6D6','8':'#A6C214','9':'#F1AD17','10':'#0050A3','13':'#CAAC1C','17':'#87E0AA','18':'#006268','19':'#93A0FE','27':'#0097CE','30':'#F97695','S3':'#9d9d9e'};
  let routeMapSeq=0;

  /* BUG-10 修复：线路配色以 /api/routes 数据库中的 color 为唯一权威，
     覆盖前端旧硬编码表，避免首页/线路图/首末班表跨页配色不一致。 */
  async function loadRouteColors(){
    try{
      const d = await get('/api/routes', 12000);
      (d && d.lines || []).forEach(function(l){
        if(!l || !l.color) return;
        const key = String(l.id||'').replace(/^l/i,'').toUpperCase()
          || String(l.num||'').replace(/[^0-9S]/gi,'').toUpperCase();
        if(key) LINE_COLORS[key] = l.color;
      });
      if(typeof FIRSTLAST_DATA !== 'undefined'){
        FIRSTLAST_DATA.forEach(function(x){
          const key = String(x.k||'').replace(/^l/i,'').toUpperCase();
          if(LINE_COLORS[key]) x.c = LINE_COLORS[key];
        });
      }
      window.__zhishaoRouteColors = LINE_COLORS;
    }catch(e){ /* 接口不可达时保留内置兜底配色 */ }
  }

  function stationLL(name){
    if(STATION_COORDS[name]) return STATION_COORDS[name];
    // 未知站：城区中心附近的小偏移（稳定、绝不离群）
    let h=0; for(let i=0;i<name.length;i++) h=(h*31+name.charCodeAt(i))>>>0;
    return [30.657 + ((h%200)-100)/100000, 104.066 + (((h>>8)%200)-100)/100000];
  }
  function lineKeyOf(line){
    const id=(line&&(line.id||line.lineId))||'';
    const m=String(id).match(/(?:^|[^0-9])(\d+|S3)(?:[^0-9]|$)/i);
    if(m) return m[1].toUpperCase();
    const num=(line&&(line.num||line.lineNum))||'';
    const m2=String(num).match(/(\d+|S3)/i); return m2?m2[1].toUpperCase():'x';
  }

  function renderSvgRoute(from, to, via, segs, el, foot){
    const seq=++routeMapSeq;
    const legs=[];
    (segs||[]).forEach(s=>{
      const seg=s.seg||{}, line=seg.line||{}, key=lineKeyOf(line), color=LINE_COLORS[key]||'#5B5BD6';
      const all=(seg.last&&seg.last.stops)?seg.last.stops:[];
      let i0=all.findIndex(x=>x.isFrom), i1=all.findIndex(x=>x.isTo);
      if(i0<0) i0=all.findIndex(x=>x.name===seg.from);
      if(i1<0) i1=all.findIndex(x=>x.name===seg.to);
      if(i1<i0){const t=i0;i0=i1;i1=t;}
      let names=[];
      if(i0>=0 && i1>=i0) names=all.slice(i0,i1+1).map(x=>x.name);
      if(!names.length) names=[seg.from,seg.to].filter(Boolean);
      legs.push({key,color,name:line.num||line.lineNum||(key+'号线'),from:seg.from,to:seg.to,names});
    });
    if(!legs.length){ el.innerHTML='<div class="rm-loading">该方案暂无可绘制的分段数据</div>'; return; }

    const ptsMap=new Map();
    const addStop=(nm,ll)=>{ if(!nm) return; if(!ptsMap.has(nm)) ptsMap.set(nm,{name:nm,ll,xy:null}); };
    // 先按线路段收集；段内无精确坐标的站用前后已知站线性插值，避免离群点拉扯线路
    legs.forEach(lg=>{
      const ns=(lg.names||[]).slice();
      const known=ns.map(n=>STATION_COORDS[n]||null);
      ns.forEach((n,i)=>{
        if(known[i]) return;
        let prev=-1,next=-1;
        for(let k=i-1;k>=0;k--) if(known[k]){prev=k;break;}
        for(let k=i+1;k<ns.length;k++) if(known[k]){next=k;break;}
        let ll;
        if(prev>=0&&next>=0){ const t=(i-prev)/(next-prev),a=known[prev],b=known[next]; ll=[a[0]+(b[0]-a[0])*t, a[1]+(b[1]-a[1])*t]; }
        else if(prev>=0) ll=known[prev].slice();
        else if(next>=0) ll=known[next].slice();
        else ll=stationLL(n);
        addStop(n,ll);
      });
      ns.forEach((n,i)=>{ if(known[i]) addStop(n,known[i]); });
    });
    legs.forEach(lg=>{ addStop(lg.from,ptsMap.get(lg.from)?.ll||stationLL(lg.from)); addStop(lg.to,ptsMap.get(lg.to)?.ll||stationLL(lg.to)); });
    const all=[...ptsMap.values()];
    const lats=all.map(p=>p.ll[0]), lngs=all.map(p=>p.ll[1]);
    let minLat=Math.min(...lats), maxLat=Math.max(...lats), minLng=Math.min(...lngs), maxLng=Math.max(...lngs);
    if(maxLat-minLat<0.0001) maxLat=minLat+0.0001; if(maxLng-minLng<0.0001) maxLng=minLng+0.0001;
    const W=760,H=360,padX=72,padY=72;
    const sx=x=>padX+(x-minLng)/(maxLng-minLng)*(W-2*padX);
    const sy=y=>H-padY-(y-minLat)/(maxLat-minLat)*(H-2*padY);
    all.forEach(p=>{ p.xy=[sx(p.ll[1]),sy(p.ll[0])]; });

    const transfers=new Set();
    for(let i=0;i<legs.length-1;i++){ const t=legs[i].to||legs[i+1].from; if(t) transfers.add(t); }
    if(via) transfers.add(via);

    let paths='', dots='', labels='';
    legs.forEach(lg=>{
      const xy=(lg.names||[]).map(n=>{const p=ptsMap.get(n);return p&&p.xy;}).filter(Boolean);
      if(xy.length>1){
        const pts=xy.map(p=>p.join(',')).join(' ');
        paths+=`<polyline points="${pts}" fill="none" stroke="#ffffff" stroke-width="11" stroke-linecap="round" stroke-linejoin="round"/>`;
        paths+=`<polyline points="${pts}" fill="none" stroke="${lg.color}" stroke-width="6" stroke-linecap="round" stroke-linejoin="round"/>`;
      }
    });
    all.forEach(p=>{
      const x=p.xy[0],y=p.xy[1];
      const isStart=p.name===from, isEnd=p.name===to, isTr=transfers.has(p.name)&&!isStart&&!isEnd;
      if(isStart||isEnd){
        const bg=isStart?'#1f9d55':'#d64545', txt=isStart?'起':'终';
        dots+=`<circle cx="${x}" cy="${y}" r="15" fill="${bg}" stroke="#fff" stroke-width="3"/><text x="${x}" y="${y+4.5}" font-size="12" font-weight="700" fill="#fff" text-anchor="middle">${txt}</text>`;
      }else if(isTr){
        dots+=`<circle cx="${x}" cy="${y}" r="14" fill="#fff" stroke="#F59E0B" stroke-width="3"/><circle cx="${x}" cy="${y}" r="10" fill="#F59E0B"/><text x="${x}" y="${y+4}" font-size="11" font-weight="700" fill="#fff" text-anchor="middle">换</text>`;
      }else{
        dots+=`<circle cx="${x}" cy="${y}" r="5" fill="#fff" stroke="#8990a5" stroke-width="2.5"/>`;
      }
      if(isStart||isEnd||isTr){
        const dy = y > H*0.62 ? (isTr?26:24) : -(isTr?22:20);
        const ly=y+dy, lbl=isTr?esc(p.name)+' · 换乘':esc(p.name);
        labels+=`<text x="${x}" y="${ly}" font-size="11.5" font-weight="700" fill="${isTr?'#b26b00':'#3a3f5c'}" text-anchor="middle" stroke="#fff" stroke-width="3" paint-order="stroke">${lbl}</text>`;
      }
    });
    let legend='',seenK={};
    legs.forEach(lg=>{ if(seenK[lg.key])return; seenK[lg.key]=1; legend+=`<span style="display:inline-flex;align-items:center;margin-right:14px;font-size:calc(11px * var(--fs-scale));color:var(--muted)"><i style="display:inline-block;width:16px;height:4px;border-radius:3px;background:${lg.color};margin-right:5px"></i>${esc(lg.name)}</span>`; });
    legend+=`<span style="display:inline-flex;align-items:center;font-size:calc(11px * var(--fs-scale));color:var(--muted)"><i style="display:inline-block;width:11px;height:11px;border-radius:50%;background:#F59E0B;margin-right:5px"></i>换乘站</span>`;

    el.innerHTML=`<div style="padding:6px 4px 0">
      <div style="display:flex;flex-wrap:wrap;gap:6px 0;margin-bottom:6px">${legend}</div>
      <svg viewBox="0 0 ${W} ${H}" style="width:100%;height:auto;display:block;background:linear-gradient(180deg,#f8f9fd,#eef1f8);border-radius:10px" role="img" aria-label="地铁路线规划图">
        <defs><pattern id="grid" width="28" height="28" patternUnits="userSpaceOnUse"><path d="M28 0H0V28" fill="none" stroke="#e3e7f2" stroke-width="0.7"/></pattern></defs>
        <rect x="0" y="0" width="${W}" height="${H}" fill="url(#grid)"/>
        ${paths}${dots}${labels}
      </svg></div>`;
    const lineNames=legs.map(l=>l.name).filter(Boolean).join(' → ');
    if(foot) foot.innerHTML=`<b>路线：</b>${esc(from)} → ${esc(to)}${via?`（经 ${esc(via)} 换乘）`:''} · ${esc(lineNames)}。按线路官方色绘制，站点取自该车次真实停靠序列；橙色「换」为换乘站。本站位图为示意图，非测绘坐标。`;
    return seq;
  }

  /* ---- 真实地图（高德 JS API 底图 + 后端分段站点序列绘制线路） ----
     底图与线路叠加使用高德地图；线路数据来自系统 journey 接口（真实停靠序列），
     不依赖浏览器端公交规划服务。Key 由后端 /api/config/amap 从环境变量 AMAP_JS_KEY 下发，
     本地可在设置里覆盖（localStorage），源码不硬编码密钥。 */
  let amapSdkLoaded=false, amapSdkLoading=null, realMap=null, realOverlays=[], realSeq=0;
  let serverAmapKey='', serverAmapKeyLoaded=false, serverAmapKeyLoading=null;
  async function resolveAmapKey(){
    const local=(localStorage.getItem('zhishao.amapKey')||'').trim();
    if(local) return local;
    if(serverAmapKeyLoaded) return serverAmapKey;
    if(!serverAmapKeyLoading){
      serverAmapKeyLoading = get('/api/config/amap', 5000)
        .then(d=>{ serverAmapKey = (d && d.jsKey) ? String(d.jsKey) : ''; })
        .catch(()=>{ serverAmapKey=''; })
        .finally(()=>{ serverAmapKeyLoaded=true; serverAmapKeyLoading=null; });
    }
    await serverAmapKeyLoading;
    return serverAmapKey;
  }

  function loadAMapSDK(key){
    if(amapSdkLoaded && typeof AMap!=='undefined') return Promise.resolve(true);
    if(amapSdkLoading) return amapSdkLoading;
    amapSdkLoading=new Promise((resolve,reject)=>{
      if(typeof AMap!=='undefined'){ amapSdkLoaded=true; return resolve(true); }
      const s=document.createElement('script');
      s.charset='utf-8';
      s.src='https://webapi.amap.com/maps?v=2.0&key='+encodeURIComponent(key);
      s.onload=()=>{ amapSdkLoaded=true; resolve(true); };
      s.onerror=()=>{ amapSdkLoading=null; reject(new Error('地图 SDK 加载失败，请检查网络')); };
      document.head.appendChild(s);
    });
    return amapSdkLoading;
  }
  function svgURI(s){ return 'data:image/svg+xml;charset=utf-8,'+encodeURIComponent(s); }
  function amapIcon(text,bg){
    return new AMap.Icon({ size:new AMap.Size(30,30), image:svgURI(`<svg xmlns="http://www.w3.org/2000/svg" width="30" height="30"><circle cx="15" cy="15" r="13" fill="${bg}" stroke="#fff" stroke-width="2.5"/><text x="15" y="19.5" font-size="12" font-weight="700" fill="#fff" text-anchor="middle">${text}</text></svg>`), imageSize:new AMap.Size(30,30) });
  }
  function amapTransferIcon(){
    return new AMap.Icon({ size:new AMap.Size(36,36), image:svgURI(`<svg xmlns="http://www.w3.org/2000/svg" width="36" height="36"><circle cx="18" cy="18" r="16" fill="#fff" stroke="#F59E0B" stroke-width="3"/><circle cx="18" cy="18" r="12" fill="#F59E0B"/><text x="18" y="23" font-size="13" font-weight="700" fill="#fff" text-anchor="middle">换</text></svg>`), imageSize:new AMap.Size(36,36) });
  }
  function amapPos(name){ const c=STATION_COORDS[name]||stationLL(name); return [c[1],c[0]]; } // [lng,lat]

  function renderAMap(from, to, via, segs, el, foot, key){
    const seq=++realSeq;
    return loadAMapSDK(key).then(()=>{
      if(seq!==realSeq) return false;
      // 先销毁旧实例
      if(realMap){ try{realMap.destroy();}catch(e){} realMap=null; }
      realOverlays=[];
      el.innerHTML='';
      const holder=document.createElement('div');
      holder.style.cssText='width:100%;height:360px;border-radius:10px;overflow:hidden';
      el.appendChild(holder);

      const first=amapPos(from);
      realMap=new AMap.Map(holder,{zoom:12,center:first,viewMode:'2D'});
      const allPath=[];
      const transfers=new Set();
      const legs=[];
      (segs||[]).forEach((s,si)=>{
        const seg=s.seg||{}, line=seg.line||{}, lk=lineKeyOf(line), color=LINE_COLORS[lk]||'#5B5BD6';
        const stops=(seg.last&&seg.last.stops)||[];
        let i0=stops.findIndex(x=>x.isFrom), i1=stops.findIndex(x=>x.isTo);
        if(i0<0) i0=stops.findIndex(x=>x.name===seg.from);
        if(i1<0) i1=stops.findIndex(x=>x.name===seg.to);
        if(i1<i0){const t=i0;i0=i1;i1=t;}
        let ns = (i0>=0&&i1>=i0)? stops.slice(i0,i1+1).map(x=>x.name) : [seg.from,seg.to].filter(Boolean);
        if(!ns.length) ns=[seg.from,seg.to].filter(Boolean);
        const path=ns.map(n=>amapPos(n));
        if(path.length>1){
          const pl=new AMap.Polyline({path, strokeColor:color, strokeWeight:6, strokeOpacity:0.92, strokeStyle:'solid', lineJoin:'round', zIndex:10});
          realMap.add(pl); realOverlays.push(pl);
          const plWhite=new AMap.Polyline({path, strokeColor:'#ffffff', strokeWeight:10, strokeOpacity:0.9, lineJoin:'round', zIndex:9});
          realMap.add(plWhite); realOverlays.push(plWhite);
          path.forEach(p=>allPath.push(p));
        }
        legs.push({name:line.num||line.lineNum||(lk+'号线')});
        if(si<segs.length-1){ const t=seg.to||(segs[si+1].seg&&segs[si+1].seg.from); if(t) transfers.add(t); }
      });
      if(via) transfers.add(via);

      // 站点标记：起终点 + 换乘站 + 普通小圆点
      const seen=new Set();
      (segs||[]).forEach(s=>{
        const seg=s.seg||{}, lk=lineKeyOf(seg.line||{}), stops=(seg.last&&seg.last.stops)||[];
        let i0=stops.findIndex(x=>x.isFrom), i1=stops.findIndex(x=>x.isTo);
        if(i0<0) i0=stops.findIndex(x=>x.name===seg.from);
        if(i1<0) i1=stops.findIndex(x=>x.name===seg.to);
        if(i1<i0){const t=i0;i0=i1;i1=t;}
        const ns=(i0>=0&&i1>=i0)? stops.slice(i0,i1+1).map(x=>x.name):[seg.from,seg.to].filter(Boolean);
        ns.forEach(n=>{
          if(!n||seen.has(n)) return; seen.add(n);
          let icon=null, iw=14, ih=14, label='';
          if(n===from){ icon=amapIcon('起','#1f9d55'); iw=30; ih=30; label=from; }
          else if(n===to){ icon=amapIcon('终','#d64545'); iw=30; ih=30; label=to; }
          else if(transfers.has(n)){ icon=amapTransferIcon(); iw=36; ih=36; label=n+' · 换乘'; }
          else{
            const dot=svgURI(`<svg xmlns="http://www.w3.org/2000/svg" width="14" height="14"><circle cx="7" cy="7" r="5.5" fill="${LINE_COLORS[lk]||'#5B5BD6'}" stroke="#fff" stroke-width="2"/></svg>`);
            icon=new AMap.Icon({size:new AMap.Size(14,14),image:dot,imageSize:new AMap.Size(14,14)});
          }
          const mk=new AMap.Marker({position:amapPos(n), icon:icon, offset:new AMap.Pixel(-(iw/2), -(ih/2)), title:n, zIndex:20});
          realMap.add(mk); realOverlays.push(mk);
          if(label){
            const tx=new AMap.Text({text:label, position:amapPos(n), offset:new AMap.Pixel(0,-24), style:{'font-size':'12px','font-weight':'700','color':transfers.has(n)?'#a86600':'#33405e','background-color':'rgba(255,255,255,.85)','border':'none','border-radius':'4px','padding':'1px 5px'}});
            realMap.add(tx); realOverlays.push(tx);
          }
        });
      });

      // 缩放到线路范围：算好中心与级别，延迟设置（容器需先完成布局）
      const thisSeq=seq;
      let minLng=180,maxLng=-180,minLat=90,maxLat=-90;
      allPath.forEach(p=>{ if(p[0]<minLng)minLng=p[0]; if(p[0]>maxLng)maxLng=p[0]; if(p[1]<minLat)minLat=p[1]; if(p[1]>maxLat)maxLat=p[1]; });
      const centerLL=[(minLng+maxLng)/2,(minLat+maxLat)/2];
      const applyZoom=()=>{
        if(thisSeq!==realSeq || !realMap) return;
        try{ realMap.setZoomAndCenter(13, centerLL); }catch(e){}
      };
      setTimeout(applyZoom,150);
      setTimeout(applyZoom,600); // setFitView/布局可能异步覆盖，二次校正
      const lineNames=legs.map(l=>l.name).filter(Boolean).join(' → ');
      if(foot) foot.innerHTML=`<b>路线：</b>${esc(from)} → ${esc(to)}${via?`（经 ${esc(via)} 换乘）`:''} · ${esc(lineNames)}。<span class="badge ok" style="font-size:calc(10px * var(--fs-scale))">真实地图</span> 高德地图真实底图，站点取自该车次真实停靠序列；橙色「换」为换乘站。`;
      return true;
    });
  }

  async function renderRouteMap(from, to, via, segs){
    const el=$('#routeMap'), foot=$('#routeMapFoot'); if(!el) return;
    if(CUR) CUR.mapArgs={from,to,via,segs};
    const key=await resolveAmapKey();
    if(!key){ renderSvgRoute(from,to,via,segs,el,foot); return; }
    el.innerHTML='<div class="rm-loading">正在加载真实地图…</div>';
    renderAMap(from,to,via,segs,el,foot,key).then(ok=>{
      if(!ok) renderSvgRoute(from,to,via,segs,el,foot);
    }).catch(e=>{
      renderSvgRoute(from,to,via,segs,el,foot);
      if(foot) foot.innerHTML+=' <span style="color:#d64545">（真实地图加载失败：'+esc(e.message||'未知错误')+'，已切换为示意图）</span>';
    });
  }

  /* 真实地图设置弹窗 */
  async function openMapKeySetting(){
    const cur=await resolveAmapKey();
    openModal('真实地图设置', `<div style="font-size:calc(13px * var(--fs-scale));line-height:1.8">
      <p style="margin:0 0 10px">线路规划使用后端环境变量下发的高德地图 Key 显示<b>真实地图底图</b>与线路（和原型一致），并随方案切换联动。如需更换，可填入你自己的高德 Key。</p>
      <div class="note" style="margin-bottom:8px">申请高德 Key：<a href="https://console.amap.com/dev/key/app" target="_blank" rel="noopener">高德开放平台控制台 → 应用管理 → 创建应用 → 添加 Key</a>，服务平台勾选「Web端(JS API)」，复制 Key 粘贴到下方。</div>
      <input id="amapKeyInput" class="inp" style="width:100%;padding:9px 11px;border:1px solid var(--line);border-radius:9px;font-size:calc(13px * var(--fs-scale))" placeholder="高德地图 Key" value="${esc(cur)}" />
      <div style="display:flex;gap:8px;margin-top:12px;justify-content:flex-end">
        <button class="btn ghost sm" id="amapKeyReset">恢复默认</button>
        <button class="btn sm" id="amapKeySave">保存并应用</button>
      </div>
      <div class="note" style="margin-top:10px">Key 仅保存在本机浏览器（localStorage），不会上传到服务器。真实地图服务由高德提供，请遵守其使用配额与条款。</div>
    </div>`);
    $('#amapKeySave').addEventListener('click',()=>{
      const v=($('#amapKeyInput').value||'').trim();
      if(v && v!==serverAmapKey) localStorage.setItem('zhishao.amapKey',v); else localStorage.removeItem('zhishao.amapKey');
      $('#modalMask').classList.add('hidden');
      amapSdkLoaded=false; amapSdkLoading=null;
      const args=CUR&&CUR.mapArgs;
      if(args) renderRouteMap(args.from,args.to,args.via,args.segs);
      else if(typeof toast==='function') toast('地图设置已保存');
    });
    $('#amapKeyReset').addEventListener('click',()=>{ localStorage.removeItem('zhishao.amapKey'); $('#amapKeyInput').value=serverAmapKey; amapSdkLoaded=false; amapSdkLoading=null; if(typeof toast==='function') toast('已恢复默认 Key'); });
  }

/* ============ 首末班时刻 · 全网时刻表（本地真实数据，无需接口） ============ */
  const FIRSTLAST_DATA = [{"k":"l1","n":"1号线","c":"#222A8C","d":[{"to":"科学城","first":"06:10:00","last":"22:50:00"},{"to":"韦家碾","first":"06:10:00","last":"22:50:00"},{"to":"五根松","first":"06:15:00","last":"23:00:00"},{"to":"韦家碾（支线）","first":"06:15:00","last":"23:00:00"}]},{"k":"l2","n":"2号线","c":"#EB5A35","d":[{"to":"龙泉驿","first":"06:10:00","last":"23:00:00"},{"to":"犀浦","first":"06:10:00","last":"23:00:00"}]},{"k":"l3","n":"3号线","c":"#D5006A","d":[{"to":"成都医学院","first":"06:00:00","last":"22:50:00"},{"to":"双流西站","first":"06:10:00","last":"22:50:00"}]},{"k":"l4","n":"4号线","c":"#00AA58","d":[{"to":"西河","first":"06:10:00","last":"23:00:00"},{"to":"万盛","first":"06:10:00","last":"23:00:00"}]},{"k":"l5","n":"5号线","c":"#a23e92","d":[{"to":"华桂路","first":"06:10:00","last":"22:50:00"},{"to":"回龙","first":"06:10:00","last":"22:50:00"}]},{"k":"l6","n":"6号线","c":"#BE7331","d":[{"to":"兰家沟","first":"06:10:00","last":"22:30:00"},{"to":"望丛祠","first":"06:10:00","last":"22:30:00"}]},{"k":"l7","n":"7号线","c":"#6DC6D6","d":[{"to":"北站西二路","first":"06:18:00","last":"23:59:00"},{"to":"火车北站","first":"06:17:00","last":"23:21:00"}]},{"k":"l8","n":"8号线","c":"#A6C214","d":[{"to":"龙港","first":"06:00:00","last":"23:00:00"},{"to":"桂龙路","first":"06:00:00","last":"23:00:00"}]},{"k":"l9","n":"9号线","c":"#F1AD17","d":[{"to":"金融城东","first":"06:10:00","last":"23:00:00"},{"to":"黄田坝","first":"06:10:00","last":"23:00:00"}]},{"k":"l10","n":"10号线","c":"#0050A3","d":[{"to":"太平园","first":"06:00:00","last":"22:40:00"},{"to":"新平","first":"06:00:00","last":"23:10:00"}]},{"k":"l13","n":"13号线","c":"#CAAC1C","d":[{"to":"瓦窑滩","first":"06:10:00","last":"22:50:00"},{"to":"龙安","first":"06:10:00","last":"23:00:00"}]},{"k":"l17","n":"17号线","c":"#87E0AA","d":[{"to":"九江北","first":"06:10:00","last":"23:00:00"},{"to":"高洪","first":"06:10:00","last":"23:00:00"}]},{"k":"l18","n":"18号线","c":"#006268","d":[{"to":"天府机场北","first":"06:00:00","last":"23:30:00"},{"to":"火车南站","first":"06:00:00","last":"23:30:00"}]},{"k":"l19","n":"19号线","c":"#93A0FE","d":[{"to":"金星","first":"06:05:00","last":"23:25:00"},{"to":"天府机场北","first":"06:00:00","last":"23:00:00"},{"to":"双流机场2航站楼东","first":"06:05:00","last":"23:35:00"}]},{"k":"l27","n":"27号线","c":"#0097CE","d":[{"to":"石佛","first":"06:10:00","last":"23:00:00"},{"to":"蜀鑫路","first":"06:10:00","last":"22:40:00"}]},{"k":"l30","n":"30号线","c":"#F97695","d":[{"to":"双流机场2航站楼东","first":"06:10:00","last":"23:10:00"},{"to":"龙泉驿火车站南","first":"06:10:00","last":"23:10:00"}]},{"k":"s3","n":"S3线","c":"#9d9d9e","d":[{"to":"资阳北站","first":"06:30:00","last":"22:00:00"},{"to":"福田","first":"06:30:00","last":"22:00:00"}]}];
  function openFirstLastAll(preselect){
    const totalDirs=FIRSTLAST_DATA.reduce((n,l)=>n+l.d.length,0);
    const chips=FIRSTLAST_DATA.map(l=>`<button class="fl-chip ${preselect===l.k?'on':''}" data-fl="${l.k}"><span class="dot" style="background:${l.c}"></span>${esc(l.n)}</button>`).join('');
    const renderList=(key)=>{
      const list=key==='all'?FIRSTLAST_DATA:FIRSTLAST_DATA.filter(l=>l.k===key);
      return list.map(l=>`<div class="fl-card">
        <div class="fl-hd"><span class="bar" style="background:${l.c}"></span><b style="color:${l.c}">${esc(l.n)}</b><span class="cnt">${l.d.length} 个方向</span></div>
        ${l.d.map(x=>`<div class="fl-row"><span class="to">开往 ${esc(x.to)}</span><span class="t">首班 <b>${x.first}</b></span><span class="t">末班 <b>${x.last}</b></span></div>`).join('')}
      </div>`).join('');
    };
    openModal('首末班时刻 · 成都地铁全网', `
      <div class="fl-head">
        <div class="fl-stats"><span class="stat"><b>${FIRSTLAST_DATA.length}</b> 条线路</span><span class="stat"><b>${totalDirs}</b> 个运行方向</span><span class="badge ok" style="font-size:calc(10px * var(--fs-scale))">REAL 官方时刻</span></div>
        <div class="fl-search"><input id="flSearch" placeholder="搜索线路 / 方向（如 4号线、机场）" /></div>
        <div class="fl-chips"><button class="fl-chip ${!preselect||preselect==='all'?'on':''}" data-fl="all">全部线路</button>${chips}</div>
      </div>
      <div class="fl-grid" id="flGrid">${renderList(preselect||'all')}</div>
      <div class="fl-foot"><span class="badge ok" style="font-size:calc(10px * var(--fs-scale))">REAL</span> 时刻来自成都轨道集团官方时刻表及公开时刻数据，为各方向始发站的首班 / 末班发车时间（仅载客车次，按当日运行图口径）。环线、支线及机场线按实际运行方向分别列出；末班跨零点时刻已折算为当日 24 小时制。赶时间请以「末班车安全」页的单车次判定为准。</div>
      <div style="margin-top:12px;text-align:center"><button class="btn ghost sm" id="flByStation">改按车站查询首末班</button></div>`);
    // 线路筛选
    document.querySelectorAll('.fl-chip').forEach(c=>c.addEventListener('click',()=>{
      document.querySelectorAll('.fl-chip').forEach(x=>x.classList.remove('on')); c.classList.add('on');
      const key=c.dataset.fl;
      if($('#flSearch')) $('#flSearch').value='';  // 点线路筛选时清空搜索，二者互斥
      $('#flGrid').innerHTML=filterFL(key,'');
    }));
    // 搜索：按线路名或方向名过滤
    const filterFL=(key,q)=>{
      let list=key==='all'?FIRSTLAST_DATA:FIRSTLAST_DATA.filter(l=>l.k===key);
      if(q){
        const s=q.toLowerCase();
        list=list.map(l=>{
          const lineHit=l.n.toLowerCase().includes(s);           // 线路名命中（如 "4号线"）
          if(lineHit) return l;                                   // 显示该线全部方向
          const dirs=l.d.filter(x=>x.to.toLowerCase().includes(s)); // 仅方向名命中
          return dirs.length ? Object.assign({},l,{d:dirs}) : null;
        }).filter(Boolean);
      }
      return list.map(l=>`<div class="fl-card">
        <div class="fl-hd"><span class="bar" style="background:${l.c}"></span><b style="color:${l.c}">${esc(l.n)}</b><span class="cnt">${l.d.length} 个方向</span></div>
        ${l.d.map(x=>`<div class="fl-row"><span class="to">开往 ${esc(x.to)}</span><span class="t">首班 <b>${x.first}</b></span><span class="t">末班 <b>${x.last}</b></span></div>`).join('')}
      </div>`).join('') || '<div class="note" style="grid-column:1/-1;padding:24px;text-align:center">没有匹配的线路或方向</div>';
    };
    const si=$('#flSearch');
    if(si) si.addEventListener('input',()=>{
      // 输入搜索词时自动切回“全部线路”，避免单线路筛选干扰全网搜索
      if(si.value.trim()){
        const allChip=document.querySelector('.fl-chip[data-fl="all"]');
        if(allChip && !(allChip.classList.contains('on'))){
          document.querySelectorAll('.fl-chip').forEach(x=>x.classList.remove('on'));
          allChip.classList.add('on');
        }
      }
      $('#flGrid').innerHTML=filterFL('all',si.value.trim());
    });
    // 切回按站查询
    $('#flByStation').addEventListener('click',()=>{
      const st=$('#from').value.trim()||'天府广场';
      openModal('首末班时刻 · '+st+'站','<div class="note">查询中…</div>');
      get('/api/station/info?name='+encodeURIComponent(st),10000).then(info=>{
        const rows=(info.firstLast||[]).map(l=>`<tr><td style="padding:8px 4px;border-bottom:1px solid var(--line)"><b>${esc(l.lineNum)}</b></td>
          <td style="padding:8px 4px;border-bottom:1px solid var(--line)">开往 ${esc(l.headsign)}</td>
          <td style="padding:8px 4px;border-bottom:1px solid var(--line)">首班 ${esc(l.firstDep)}</td>
          <td style="padding:8px 4px;border-bottom:1px solid var(--line)">末班 ${esc(l.lastDep)}</td></tr>`).join('');
        openModal('首末班时刻 · '+st+'站', `<table style="width:100%;border-collapse:collapse;font-size:calc(13px * var(--fs-scale))">${rows||'<tr><td class="note">该站暂无载客车次时刻</td></tr>'}</table>
          <div class="note" style="margin-top:10px"><span class="badge ok" style="font-size:calc(10px * var(--fs-scale))">REAL</span> 时刻来自官方时刻表（仅载客车次，按当日运行图口径）。赶时间请以「末班车安全」页的单车次判定为准。</div>
          <div style="margin-top:12px;text-align:center"><button class="btn ghost sm" id="flAllBtn">查看全网首末班时刻表</button></div>`);
        $('#flAllBtn').addEventListener('click',()=>openFirstLastAll());
      }).catch(e=>openModal('首末班时刻','<div class="note">查询失败：'+esc(e.message||'')+'</div>'));
    });
  }

  function renderJourney(d, hideAlts){
    const best=d.best, tr=d.transfer||{}, segs=d.segs||[];
    if(!best) return `<div class="card pad"><div class="alert risk"><div><b>今日已无可行换乘方案</b><br/>目标线路末班车已过，或换乘接续时间不足。</div></div></div>`;
    const segCards=segs.map((s,i)=>{
      const seg=s.seg||{}, l=seg.line||{}, last=seg.last||{};
      const stops=last.stops||[];
      const stopsHtml=stops.length
        ? `<div class="card pad" style="margin-top:10px;box-shadow:none;border:1px dashed var(--line)">
             <div class="sect-h" style="margin-bottom:4px"><h3>沿途停靠核对 · ${esc(seg.from||'')} → ${esc(seg.to||'')}</h3>
               <button class="btn ghost sm j-toggle-stops" data-seg="${i}" type="button">展开全部 ${stops.length} 站</button></div>
             <div class="j-stops" data-seg="${i}" data-full="0">${tlHtml(stops.slice(0,8))}</div>
           </div>`
        : '';
      // 缓存完整站点序列，供展开/收起使用（与同线 renderLast 的 currentStops 口径一致）
      (window.__journeyStops=window.__journeyStops||{})[i]=stops;
      return `<div class="seg-card">
        <div class="seg-top"><div class="seg-route">${esc(seg.from)} → ${esc(seg.to)}</div>${lineBadge(l)}</div>
        <div class="note" style="margin-top:4px">${esc(s.label||('第'+(i+1)+'段'))} · 车次 <span class="mono">${esc(last.tripId||'—')}</span> · ${esc(last.typeText||'')} · 终点 ${esc(last.end||'—')}</div>
        <div class="seg-times">
          <div>发车<b>${esc(last.depTime||'—')}</b></div>
          <div>到达<b>${esc(last.arrTime||'—')}</b></div>
          <div>耗时<b>${num(last.travelMin)} 分钟</b></div>
          <div>可载客概率<b>${pct(last.serviceProb,2)}</b></div>
        </div>${stopsHtml}</div>`;
    }).join('');
    const legsText=a=>(a.legs||[a.firstLeg,a.secondLeg,a.thirdLeg].filter(Boolean)).join(' ／ ');
    const alts=(d.alternatives||[]).map(a=>`
      <div class="hot-row"><div><b>${esc(a.transferStation)}</b> 换乘<br/><span>${esc(legsText(a))}</span></div>
      <div style="text-align:right"><b>${esc(a.latestDeparture)}</b><br/><span>${num(a.totalMin)} 分钟 · 富余 ${num(a.slackMin)} 分</span></div></div>`).join('');
    const fare = MOCK.fareOf(d.from||'', d.to||'', best.totalMin);
    return `
      <div class="result-grid">
        <div class="card">
          <div class="hero-time">
            <div class="big">${esc(best.latestDeparture)}<small>最晚出发</small></div>
            <div style="flex:1">
              <div style="display:flex;gap:8px;flex-wrap:wrap;margin-bottom:6px">
                <span class="badge line">${esc(best.transferStation||tr.station)} 换乘</span>
                <span class="badge ok">方案可行</span>
                <span class="badge muted">富余 ${num(best.slackMin)} 分钟</span>
              </div>
              <div class="meta-grid">
                <div class="meta">到达换乘站<b>${esc(best.arriveTransfer)}</b></div>
                <div class="meta">换乘发车<b>${esc(best.departTransfer)}</b></div>
                <div class="meta">到达目的站<b>${esc(best.arriveDestination)}</b></div>
                <div class="meta">全程 / 票价<b class="fare-val" title="${esc(fare.note||'')}">${num(best.totalMin)} 分钟 · ${fare.fee} 元</b></div>
              </div>
            </div>
          </div>
          <div style="padding:0 22px 18px"><div class="alert info">${esc(best.advice||'')}</div></div>
        </div>
        <div class="card pad">
          <div style="display:flex;gap:8px;flex-wrap:wrap;margin-bottom:10px">
            <span class="badge muted">候选换乘站 ${num(d.candidateTransferStations)}</span>
            <span class="badge info">步行缓冲 ${num(tr.walkBufferMin||best.walkBufferMin)} 分钟</span>
          </div>
          <div class="note">${esc(tr.note||'换乘站由同名站关系自动识别，接续时间取自换乘表。')}</div>
          ${tr.transferTimeDetail?`<div class="note" style="margin-top:6px">换乘约 <b>${num(tr.transferTimeDetail.total)}</b> 分钟（${esc(tr.transferTimeDetail.explain||'')}）</div>`:''}
          ${segs.some(s=>s.seg&&s.seg.last&&s.seg.last.type!=='full')?`<div class="alert warn" style="margin-top:12px"><div>其中一段为非全程车，已在分段卡片标注终点，请按推荐车次乘坐。</div></div>`:''}
        </div>
      </div>
      <div class="card pad route-map-card">
        <div class="rm-head">
          <h3 style="font-size:calc(16px * var(--fs-scale));font-weight:800;letter-spacing:-.3px;margin:0">线路规划 · 换乘标注</h3>
          <button class="btn ghost sm" id="mapKeyBtn" style="margin-left:auto" title="配置腾讯地图 Key 以显示真实地图">真实地图设置</button>
          <div class="rm-legend">
            <span><i style="background:#222A8C"></i>1号线</span>
            <span><i style="background:#EB5A35"></i>2号线</span>
            <span><i style="background:#D5006A"></i>3号线</span>
            <span><i style="background:#00AA58"></i>4号线</span>
            <span><i style="background:#F59E0B;height:9px;width:9px;border-radius:50%"></i>换乘站</span>
          </div>
        </div>
        <div id="routeMap"><div class="rm-loading">正在规划地铁路线…</div></div>
        <div class="rm-foot" id="routeMapFoot">按线路官方色绘制，站点取自该车次真实停靠序列；橙色「换」为换乘站。</div>
      </div>
      <div class="card pad" style="margin-top:14px">
        <div class="sect-h" style="margin-bottom:10px"><h3>分段方案</h3><span>目标车次锁定后，反推起点线路最晚可乘车次</span></div>
        ${segCards}
      </div>
      ${(alts && !hideAlts)?`<div class="card pad" style="margin-top:14px"><div class="sect-h" style="margin-bottom:4px"><h3>备选换乘方案</h3><span>按最晚出发时间排序</span></div>${alts}</div>`:''}`;
  }

  /* ================= AI 问答 ================= */
  let SID = sessionStorage.getItem('zhishao.chat.sid')||'';

  /* ---- 自定义云端大模型（OpenAI 兼容 /chat/completions）----
     设计边界：默认不配置时，系统行为与原来完全一致（后端规则解析）。
     配置后，前端先让自定义模型做「意图解析」得到 from/to/time 等槽位，
     再把这些槽位作为表单参数交给后端 /api/ai/chat —— 可达性结论仍由
     后端列车级算法给出，语言模型只负责听懂人话，不编造车次时刻。 */
  var LLM_KEY='zhishao.chat.llm.v1';
  var LLM_PRESETS={
    deepseek:{name:'DeepSeek',endpoint:'https://api.deepseek.com/chat/completions',model:'deepseek-chat'},
    zhipu:{name:'智谱 GLM',endpoint:'https://open.bigmodel.cn/api/paas/v4/chat/completions',model:'glm-4-flash'},
    qwen:{name:'通义千问',endpoint:'https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions',model:'qwen-plus'},
    kimi:{name:'Kimi',endpoint:'https://api.moonshot.cn/v1/chat/completions',model:'moonshot-v1-8k'},
    openai:{name:'OpenAI',endpoint:'https://api.openai.com/v1/chat/completions',model:'gpt-4o-mini'},
    custom:{name:'自定义',endpoint:'',model:''}
  };
  var LLM_SYS='你是城市轨道交通出行问答的意图解析器。只输出一个 JSON，字段 kind/from/to/time。'
    +'kind 取值 LAST_TRAIN(末班车)、JOURNEY(换乘)、TRAP(坑人车次)、TRIP_DETAIL(车次明细)、RISK_REPORT(运营风险周报)、MODEL_INFO(模型指标)、HELP、UNKNOWN。'
    +'from/to 填成都地铁正式站名（去掉「站」「地铁站」后缀），time 用 HH:MM。'
    +'多轮对话中若本句省略站名或时间，可从历史继承，但不要编造历史里没出现过的站名。'
    +'不要输出解释文字，不要判断可达性，只输出 JSON。';
  function llmCfg(){
    try{var c=JSON.parse(localStorage.getItem(LLM_KEY)||'null');return c&&c.enabled?c:null}catch(e){return null}
  }
  function llmSave(c){localStorage.setItem(LLM_KEY,JSON.stringify(c));refreshEngineLabel()}
  function llmClear(){localStorage.removeItem(LLM_KEY);refreshEngineLabel()}
  function refreshEngineLabel(){
    var el=$('#chatEngineLabel'); if(!el) return;
    var c=llmCfg();
    el.innerHTML='记住最近 8 轮对话 · 会追问'
      +(c?'<span class="engine-tag custom">⚙ '+esc(c.label||'自定义大模型')+'</span>'
         :'<span class="engine-tag">系统默认</span>');
  }
  function openLlmSetting(){
    var c=llmCfg()||{enabled:false,preset:'deepseek',endpoint:'',model:'',key:'',label:''};
    var presets=Object.keys(LLM_PRESETS).map(function(k){
      return '<button type="button" class="pst'+((c.preset||'deepseek')===k?' on':'')+'" data-p="'+k+'">'+LLM_PRESETS[k].name+'</button>';
    }).join('');
    openModal('接入云端大模型',
      '<div class="note" style="margin-bottom:12px">默认不用配置，系统走内置规则解析。填入你自己的云端大模型后，它会负责<b>听懂提问</b>（意图解析）；末班车可达性等结论仍由智哨的真实算法给出，模型不会编造车次。密钥只保存在本浏览器，不上传服务器。</div>'
      +'<div class="llm-presets" id="llmPresets">'+presets+'</div>'
      +'<div class="llm-field"><label>接口地址（OpenAI 兼容 /chat/completions）</label><input id="llmEndpoint" placeholder="https://api.deepseek.com/chat/completions" value="'+esc(c.endpoint||'')+'"/></div>'
      +'<div class="llm-field"><label>模型名称</label><input id="llmModel" placeholder="deepseek-chat" value="'+esc(c.model||'')+'"/></div>'
      +'<div class="llm-field"><label>API Key</label><input id="llmKey" type="password" placeholder="sk-..." value="'+esc(c.key||'')+'"/><small>仅存于本机浏览器 localStorage，不会写入代码或服务器。</small></div>'
      +'<div class="llm-row">'
      +'  <button class="btn sm" id="llmTest">测试连接</button>'
      +'  <button class="btn ghost sm" id="llmSave">保存并启用</button>'
      +'  <button class="btn ghost sm" id="llmDisable">恢复默认</button>'
      +'  <span class="llm-status" id="llmStatus"></span>'
      +'</div>'
      +'<div class="note" style="margin-top:14px">支持任何提供 OpenAI 兼容 Chat Completions 接口的服务：DeepSeek、智谱、通义、Kimi、OpenAI、本地 Ollama、自建网关等。响应需兼容 <span class="mono">choices[0].message.content</span>。</div>'
    );
    var box=$('#modalMask .modal'); if(box) box.classList.add('lf-modal');
    function setStatus(msg,ok){var s=$('#llmStatus');s.textContent=msg;s.className='llm-status '+(ok?'ok':'err')}
    $$('#llmPresets .pst').forEach(function(b){b.addEventListener('click',function(){
      $$('#llmPresets .pst').forEach(function(x){x.classList.remove('on')});b.classList.add('on');
      var p=LLM_PRESETS[b.dataset.p];
      $('#llmEndpoint').value=p.endpoint; $('#llmModel').value=p.model;
      if(b.dataset.p!=='custom'){ $('#llmEndpoint').readOnly=true; } else { $('#llmEndpoint').readOnly=false; }
    })});
    // 初始只读状态跟随已有预设
    if(c.preset&&c.preset!=='custom') $('#llmEndpoint').readOnly=true;
    function collect(){
      var preset=($('#llmPresets .pst.on')||{}).dataset?($('#llmPresets .pst.on').dataset.p):'custom';
      return {enabled:true,preset:preset,endpoint:$('#llmEndpoint').value.trim(),model:$('#llmModel').value.trim(),key:$('#llmKey').value.trim(),label:(LLM_PRESETS[preset]||{}).name||'自定义'};
    }
    $('#llmSave').addEventListener('click',function(){
      var v=collect();
      if(!v.endpoint||!v.model){setStatus('请填写接口地址和模型名称',false);return}
      llmSave(v);setStatus('已启用：'+v.label,true);
      addMsg('已接入 '+(v.label||'自定义大模型')+'（'+v.model+'）。你的提问会先由它听懂，再由智哨真实算法核对可达性。','bot');
      $('#modalMask').classList.add('hidden');
    });
    $('#llmDisable').addEventListener('click',function(){
      llmClear();setStatus('已恢复系统默认（规则解析）',true);refreshEngineLabel();
    });
    $('#llmTest').addEventListener('click',async function(){
      var v=collect(),btn=this;
      if(!v.endpoint||!v.model){setStatus('请先填接口地址和模型名称',false);return}
      btn.disabled=true;setStatus('测试中…',true);
      try{
        var r=await fetch(v.endpoint,{method:'POST',headers:{'Content-Type':'application/json','Authorization':'Bearer '+v.key},
          body:JSON.stringify({model:v.model,messages:[{role:'user',content:'只回复 OK 两个字母'}],temperature:0,max_tokens:8})});
        var t=await r.text();
        if(!r.ok) throw new Error('HTTP '+r.status+' '+t.slice(0,120));
        setStatus('连接成功（'+r.status+'），可以保存',true);
      }catch(e){ setStatus('连接失败：'+(e.message||'请检查地址/密钥/网络/CORS'),false); }
      finally{ btn.disabled=false; }
    });
  }

  /** 用自定义大模型把自然语言解析成槽位；失败返回 null（调用方回退原路径） */
  async function parseWithLlm(question,history){
    var c=llmCfg(); if(!c) return null;
    var msgs=[{role:'system',content:LLM_SYS}];
    (history||[]).slice(-6).forEach(function(t){
      msgs.push({role:'user',content:t.q||''});
      msgs.push({role:'assistant',content:JSON.stringify({kind:t.kind||'UNKNOWN',from:t.from||null,to:t.to||null,time:t.time||null})});
    });
    msgs.push({role:'user',content:question});
    var r=await fetch(c.endpoint,{method:'POST',headers:{'Content-Type':'application/json','Authorization':'Bearer '+(c.key||'')},
      body:JSON.stringify({model:c.model,messages:msgs,temperature:0,response_format:{type:'json_object'}})});
    if(!r.ok) throw new Error('大模型 HTTP '+r.status);
    var j=await r.json();
    var txt=(((j.choices||[])[0]||{}).message||{}).content||'';
    txt=String(txt).replace(/^```(?:json)?/i,'').replace(/```$/,'').trim();
    var s=JSON.parse(txt);
    return s&&typeof s==='object'?s:null;
  }

  async function askOne(){
    const q=$('#askInput').value.trim();
    const box=$('#askResult'), btn=$('#askBtn');
    if(!q){ box.innerHTML='<div class="note" style="margin-top:10px">请先输入你的出行问题，例如「从春熙路到犀浦末班车几点」。</div>'; $('#askInput').focus(); return; }
    btn.disabled=true;
    box.innerHTML='<div class="ask-result">想一下…正在解析你的问题</div>';
    const p={q}; if(SID) p.sid=SID;
    var usedCustom=false;
    try{
      if(llmCfg()){
        try{
          var slots=await parseWithLlm(q,CHAT_HISTORY);
          if(slots){ usedCustom=true;
            if(slots.from) p.from=slots.from; if(slots.to) p.to=slots.to;
            if(slots.date) p.date=slots.date; if(slots.calendar) p.calendar=slots.calendar;
          }
        }catch(le){ /* 自定义模型失败，回退系统默认 */ }
      }
      const d = await chatPost(p, 45000);
      const c=d.context||{};
      if(c.sessionId){ SID=c.sessionId; sessionStorage.setItem('zhishao.chat.sid',SID); }
      const tags=[];
      if(usedCustom) tags.push('⚙ 自定义模型解析');
      else if(d.engine) tags.push(d.engine);
      if(d.intent&&d.intent.kind&&d.intent.kind!=='UNKNOWN') tags.push('意图 '+d.intent.kind);
      (d.interfacesUsed||[]).forEach(x=>tags.push(x));
      const answer=(d.needClarify&&d.intent&&d.intent.clarify)?d.intent.clarify:(d.answer||'暂时无法给出结论，可去「路线规划」按站名精确查询。');
      box.innerHTML=`<div class="ask-result"><div>${esc(answer)}</div>
        ${tags.length?`<div class="ask-tags">${tags.map(t=>`<b>${esc(t)}</b>`).join('')}</div>`:''}
        <div class="note" style="margin-top:8px">还想继续？<a id="askOpenChat" style="cursor:pointer;text-decoration:underline">打开对话抽屉</a>，或 <a data-go="plan" style="cursor:pointer;text-decoration:underline">去路线规划 ›</a></div></div>`;
      // 首页问一问与右侧 AI 助手抽屉共享同一会话（SID），这里把本轮问答同步写入抽屉记录，
      // 避免"首页问过、打开抽屉却看不到"的割裂感。
      addMsg(q,'me');
      const askNote=(c.mode&&c.mode!=='NEW'&&c.note)?c.note:'';
      addMsg(answer,'bot',tags,askNote);
      const askU=d.understood||{};
      CHAT_HISTORY.push({q:q,kind:(d.intent&&d.intent.kind)||'',from:askU.from||'',to:askU.to||'',time:askU.time||''});
      const oc=$('#askOpenChat'); if(oc) oc.addEventListener('click', ()=>openChat(true));
      const gp=box.querySelector('[data-go]'); if(gp) gp.addEventListener('click', ()=>showView('plan'));
    }catch(e){
      box.innerHTML=`<div class="ask-result">问答暂不可用：${esc(e.message||'')}<br/>可去「路线规划」按站名精确查询。</div>`;
    }finally{ btn.disabled=false; }
  }
  var __chatPrevFocus=null;
  function openChat(open){
    const c=$('#chat');
    if(open){
      __chatPrevFocus=document.activeElement;
      c.classList.remove('hidden'); c.setAttribute('aria-hidden','false');
      $('#chatInput').focus();
    } else {
      c.classList.add('hidden'); c.setAttribute('aria-hidden','true');
      if(__chatPrevFocus && typeof __chatPrevFocus.focus==='function') __chatPrevFocus.focus();
    }
  }
  function addMsg(text, who, tags, note){
    const div=document.createElement('div'); div.className='msg '+who;
    if(note){ const n=document.createElement('div'); n.className='note'; n.textContent=note; div.appendChild(n); }
    div.appendChild(document.createTextNode(text));
    if(tags&&tags.length){ const t=document.createElement('div'); t.className='tags'; tags.forEach(x=>{const b=document.createElement('b'); b.textContent=x; t.appendChild(b);}); div.appendChild(t); }
    $('#chatBody').appendChild(div); $('#chatBody').scrollTop=$('#chatBody').scrollHeight;
    return div;
  }
  var CHAT_HISTORY=[];
  async function sendChat(){
    const q=$('#chatInput').value.trim(); if(!q) return;
    $('#chatInput').value='';
    addMsg(q,'me');
    const loading=addMsg('想一下…','bot');
    const p={q}; if(SID) p.sid=SID;
    var usedCustom=false;
    try{
      // 若已接入自定义云端模型：先让它听懂提问、提取槽位，再交给后端真实算法核对
      if(llmCfg()){
        try{
          var slots=await parseWithLlm(q,CHAT_HISTORY);
          if(slots){
            usedCustom=true;
            if(slots.from) p.from=slots.from;
            if(slots.to) p.to=slots.to;
            if(slots.date) p.date=slots.date;
            if(slots.calendar) p.calendar=slots.calendar;
          }
        }catch(le){
          addMsg('（自定义大模型未响应，已自动回退系统默认解析：'+(le.message||'')+'）','bot');
        }
      }
      const d=await chatPost(p,45000);
      loading.remove();
      const c=d.context||{};
      if(c.sessionId){ SID=c.sessionId; sessionStorage.setItem('zhishao.chat.sid',SID); }
      const tags=[];
      if(usedCustom) tags.push('⚙ 自定义模型解析');
      else if(d.engine) tags.push(d.engine);
      if(d.intent&&d.intent.kind) tags.push('意图 '+d.intent.kind);
      if(d.intent&&d.intent.confidence!=null) tags.push('置信度 '+(d.intent.confidence*100).toFixed(0)+'%');
      (d.interfacesUsed||[]).forEach(x=>tags.push(x));
      if(c.mode==='CONTINUE') tags.push('记忆 · 第'+(c.turn||1)+'轮');
      const note=(c.mode&&c.mode!=='NEW'&&c.note)?c.note:'';
      if(d.needClarify&&d.intent&&d.intent.clarify) addMsg(d.intent.clarify,'bot',tags,note);
      else addMsg(d.answer||'暂时无法给出结论，可去路线规划精确查询。','bot',tags,note);
      // 记录本轮供多轮解析继承（槽位以后端回显为准，更可靠）
      var u=d.understood||{};
      CHAT_HISTORY.push({q:q,kind:(d.intent&&d.intent.kind)||'',from:u.from||'',to:u.to||'',time:u.time||''});
    }catch(e){
      loading.remove();
      addMsg('问答服务暂不可用：'+e.message,'bot');
    }
  }

  /* ================= 启动 ================= */
  async function boot(){
    initTheme();
    initOffline();   // 弱网兜底：横幅+离线监听+缓存站点表
    initBackgroundReminder();   // 后台提醒：注册 SW + 通知权限 + 周期同步
    applyPref(PREF, false);
    applyPlanMode(PLAN_MODE, false);
    loadCurrentUser();   // 恢复登录态（异步）
    renderGreet(); renderNotices(); renderTips(); renderRecents();
    // F1 修复：按本地时区取今天，避免 toISOString() 在 UTC+8 的 00:00-07:59 回退一天
    $('#date').value = localDateStr(new Date());
    try{
      const saved = JSON.parse(localStorage.getItem('zhishao.recentOD')||'null');
      if(saved&&saved.from&&saved.to){ $('#from').value=saved.from; $('#to').value=saved.to; }
    }catch(e){}
    try{
      if(localStorage.getItem('zhishao.pref.slow')==='1') $('#walkSlow').checked=true;
    }catch(e){}
    updateLastOD();
    // F14 修复：健康检查由一次性改为 30s 轮询 + 页面重新可见时立即重探
    async function pollHealth(){
      try{
        await get('/api/health',8000);
        $('#statusDot').classList.remove('off');
        $('#statusText').textContent='服务在线';
      }catch(e){
        $('#statusDot').classList.add('off');
        $('#statusText').textContent='后端未连接';
      }
    }
    await pollHealth();
    if(!window.__healthTimer){
      window.__healthTimer = setInterval(pollHealth, 30000);
      document.addEventListener('visibilitychange', ()=>{ if(!document.hidden) pollHealth(); });
    }
    /* 真实运营状态：按当前时刻计算，失败降级为通用文案 */
    try{
      const s = await get('/api/service/status', 8000);
      if(s && s.chip){
        $('#svcChip').textContent = s.chip;
        $('#svcChip').title = (s.detail||'') + (s.basisNote?'\n'+s.basisNote:'');
      }
    }catch(e){ /* 保留 HTML 默认文案 */ }
    try{
      const s=await get('/api/stops');
      stationsLoaded=true;
      const dl=$('#stationList');
      // F5 修复：索引必须先于渲染建立，否则渲染时查 lineById 全是 undefined
      (s.lines||[]).forEach(l=>{ lineById[l.id]=l; });
      (s.stations||[]).forEach(x=>{ stationLines[x.name]=x.lines||[]; });
      dl.innerHTML=(s.stations||[]).map(x=>`<option value="${esc(x.name)}"></option>`).join('');
      setupStationPicker((s.stations||[]).map(x=>x.name));
    }catch(e){ console.warn('stops failed',e); }
    loadRouteColors(); // 异步覆盖线路配色，不阻塞首屏
    loadHot();
    try{ window.__dq = await get('/api/data/quality', 20000); }catch(e){}
    const up=new URLSearchParams(location.search);
    if(up.get('from')&&up.get('to')){
      $('#from').value=up.get('from'); $('#to').value=up.get('to');
      showView('plan'); setTimeout(search,400);
    }
  }

  /* ================= 事件 ================= */
  $('#searchBtn').addEventListener('click', search);
  ['from','to'].forEach(id=>onEnter($('#'+id), search));
  $('#from').addEventListener('change', updateLastOD);
  $('#to').addEventListener('change', updateLastOD);
  const swapAct=()=>{ const a=$('#from').value,b=$('#to').value; $('#from').value=b; $('#to').value=a; updateLastOD(); };
  $('#swap').addEventListener('click', swapAct);
  $('#swap').addEventListener('keydown', e=>{ if(e.key==='Enter'||e.key===' '){ e.preventDefault(); swapAct(); } });
  $('#latestBtn').addEventListener('click', latest);
  $('#bwBtn').addEventListener('click', boardWindow);
  $$('#prefRow .pref').forEach(p=>p.addEventListener('click', ()=>applyPref(p.dataset.p, true)));
  const advAct=()=>{
    const row=$('#advRow'), link=$('#advToggle');
    const willShow=row.classList.contains('hidden');
    row.classList.toggle('hidden',!willShow);
    link.textContent=willShow?'收起更多选项（日期 / 运行图 / 步行速度）':'更多选项（日期 / 运行图 / 步行速度）';
    link.setAttribute('aria-expanded', willShow?'true':'false');
    localStorage.setItem('zhishao.adv', willShow?'1':'0');
  };
  $('#advToggle').addEventListener('click', advAct);
  $('#advToggle').addEventListener('keydown', e=>{ if(e.key==='Enter'||e.key===' '){ e.preventDefault(); advAct(); } });
  if(localStorage.getItem('zhishao.adv')==='1'){ $('#advRow').classList.remove('hidden'); $('#advToggle').textContent='收起更多选项（日期 / 运行图 / 步行速度）'; }
  $('#fab').addEventListener('click', ()=>openChat($('#chat').classList.contains('hidden')));
  $('#chatClose').addEventListener('click', ()=>openChat(false));
  // O9 无障碍：Esc 关闭聊天抽屉并还原焦点
  document.addEventListener('keydown', e=>{
    if(e.key==='Escape' && !$('#chat').classList.contains('hidden')){ openChat(false); }
  });
  $('#chatNew').addEventListener('click', ()=>{ SID=''; CHAT_HISTORY=[]; sessionStorage.removeItem('zhishao.chat.sid'); $('#chatBody').innerHTML='<div class="msg bot">已开始新对话。</div>'; $('#chatInput').focus(); });
  $('#chatModelBtn').addEventListener('click',openLlmSetting);
  refreshEngineLabel();
  $('#chatSend').addEventListener('click', sendChat);
  onEnter($('#chatInput'), sendChat);
  $('#askBtn').addEventListener('click', askOne);
  onEnter($('#askInput'), askOne);
  $('#prefSlow').addEventListener('change', e=>{ $('#walkSlow').checked=e.target.checked; localStorage.setItem('zhishao.pref.slow', e.target.checked?'1':'0'); });
  $('#footAbout').addEventListener('click', ()=>{ showView('me'); });
  bindLastExtras();

  /* ============================================================
     S1 / C1 / C2 / C3 / D1 / D2 / D3 增强层
     所有新增接口调用一律 try/catch：失败仅显示"暂不可用"，绝不白屏
     ============================================================ */
  const SCD={ prefKey:'zhishao.settings.preferences', pinKey:'zhishao.favPins', orderKey:'zhishao.favOrder', tf:'all' };
  function scUnavailable(box,msg){ if(box) box.innerHTML='<div class="note">'+esc(msg||'该模块暂不可用，请稍后重试。')+'</div>'; }
  function scNowHHMM(){ const d=new Date(),p=n=>String(n).padStart(2,'0'); return p(d.getHours())+':'+p(d.getMinutes()); }
  function scDefaultOD(){
    let f='',t='';
    try{ const o=JSON.parse(localStorage.getItem('zhishao.recentOD')||'null'); if(o){f=o.from||'';t=o.to||'';} }catch(e){}
    return { from:f||($('#from')?$('#from').value.trim():'')||'春熙路', to:t||($('#to')?$('#to').value.trim():'')||'犀浦' };
  }
  async function putJson(url, body, t=10000){
    const ctl=new AbortController(); const to=setTimeout(()=>ctl.abort(),t);
    try{
      const r=await fetch(url,{method:'PUT',signal:ctl.signal,headers:Object.assign({'Content-Type':'application/json'},authHeaders()),body:JSON.stringify(body)});
      const j=await r.json().catch(()=>({}));
      if(!r.ok || (j.code!=null && j.code!==0)) throw new Error(j.msg||('请求失败 HTTP '+r.status));
      return j.data!==undefined?j.data:j;
    }finally{ clearTimeout(to); }
  }

  /* ---------- S1 赶车成功率 ---------- */
  let scLoading=false;
  async function loadSuccessRate(p){
    if(scLoading) return;
    const from=(p&&p.from)||'', to=(p&&p.to)||'';
    if(!from||!to) return;
    const body={ from, to,
      date:(p&&p.date)||localDateStr(),
      calendar:(p&&p.calendar && p.calendar!=='auto')?p.calendar:'WKD',
      atTime:(p&&p.atTime)||scNowHHMM(),
      deviceId:deviceId() };
    const box=$('#successBody'); if(!box) return;
    scLoading=true;
    box.innerHTML='<div class="note">正在计算赶车成功率…</div>';
    try{
      const d=await postJson('/api/predict/success-rate', body, 12000);
      renderSuccessRate(d, from, to);
    }catch(e){
      scUnavailable(box,'成功率预测暂不可用（接口未上线或网络异常）。可先按路线规划结果安排出行。');
    }finally{ scLoading=false; }
  }
  function scGaugeSVG(prob){
    const R=80, C=Math.PI*R, off=C*(1-prob);
    return '<svg viewBox="0 0 200 108" aria-hidden="true">'
      +'<path d="M 20 100 A 80 80 0 0 1 180 100" fill="none" stroke="var(--track)" stroke-width="14" stroke-linecap="round"/>'
      +'<path d="M 20 100 A 80 80 0 0 1 180 100" fill="none" stroke="var(--lv-color,var(--brand))" stroke-width="14" stroke-linecap="round" stroke-dasharray="'+C.toFixed(1)+'" stroke-dashoffset="'+off.toFixed(1)+'"/>'
      +'<circle cx="100" cy="100" r="5" fill="var(--card)" stroke="var(--lv-color,var(--brand))" stroke-width="3"/></svg>';
  }
  function renderSuccessRate(d, from, to){
    const box=$('#successBody'); if(!box) return;
    if(!d || d.probability==null){ scUnavailable(box); return; }
    const prob=Math.max(0,Math.min(1,Number(d.probability)||0));
    const level=d.level||'low';
    const color=level==='high'?'var(--ok)':(level==='medium'?'var(--warn)':'var(--risk)');
    const lvLabel=d.levelLabel||(level==='high'?'稳妥':level==='medium'?'注意':'高风险');
    const conf=Math.max(0,Math.min(1,Number(d.confidence)||0));
    const card=$('#successCard'); if(card) card.style.setProperty('--lv-color',color);
    const factors=(d.factors||[]).slice(0,5).map(f=>{
      const neg=String(f.impact||'').toLowerCase()==='negative';
      return '<span class="sc-factor '+(neg?'neg':'pos')+'" title="'+esc(f.detail||'')+'"><i aria-hidden="true">'+(neg?'−':'+')+'</i>'+esc(f.label||'')+' <b>'+esc(f.detail||'')+'</b></span>';
    }).join('');
    box.innerHTML='<div class="sc-body">'
      +'<div class="sc-gauge" role="img" aria-label="赶上概率 '+(prob*100).toFixed(0)+'%">'+scGaugeSVG(prob)
      +'<div class="gval"><b style="color:'+color+'">'+(prob*100).toFixed(0)+'%</b><span class="glabel" style="color:'+color+';background:color-mix(in srgb,'+color+' 14%,transparent)">'+esc(lvLabel)+'</span></div></div>'
      +'<div class="sc-meta">'
      +'<div class="sc-od">'+esc(from)+' → '+esc(to)+(d.atTime?(' · '+esc(d.atTime)):'')+'</div>'
      +'<div class="sc-advice">'+esc(d.advice||'')+'</div>'
      +(d.optimalDeparture?('<div class="sc-opt">建议最晚出发 <b>'+esc(d.optimalDeparture)+'</b></div>'):'')
      +'<div class="sc-conf"><div class="sc-conf-lbl"><span>模型置信度</span><b>'+pct(conf,0)+'</b></div><div class="bar"><i style="width:'+(conf*100).toFixed(1)+'%;background:var(--brand-grad)"></i></div></div>'
      +(factors?('<div class="sc-factors">'+factors+'</div>'):'')
      +'<div class="sc-foot"><span class="note">'+esc(d.basisNote||'')+(d.modelVersion?(' · 模型 '+esc(d.modelVersion)):'')+(d.coldStart?' · 规则冷启动':'')+'</span>'
      +'<div class="sc-fb"><button class="btn ghost sm" data-sc-fb="caught" aria-label="反馈赶上了末班车">赶上了</button><button class="btn ghost sm" data-sc-fb="missed" aria-label="反馈没赶上末班车">没赶上</button><span class="note" id="scFbState"></span></div></div>'
      +'</div></div>';
    $$('#successBody [data-sc-fb]').forEach(b=>b.addEventListener('click',()=>scFeedback(b.dataset.scFb)));
  }
  async function scFeedback(result){
    const st=$('#scFbState'); if(st) st.textContent='提交中…';
    try{
      const od=scDefaultOD();
      await postJson('/api/feedback',{deviceId:deviceId(),from:od.from,to:od.to,result,reason:'来自成功率仪表盘'},12000);
      if(st) st.textContent='✓ 已收到';
      toast('已记录，谢谢！你的反馈会让预测更准');
    }catch(e){
      if(st) st.textContent='暂不可用';
      toast('反馈暂不可用，请稍后重试');
    }
  }
  async function showModelStatus(){
    openModal('预测模型状态','<div class="note">加载中…</div>');
    try{
      const d=await get('/api/predict/model-status',10000);
      if(!d){ scUnavailable($('#mBody')); return; }
      const row=(k,v)=>'<div class="fav-row"><span>'+esc(k)+'</span><b>'+esc(v)+'</b></div>';
      openModal('预测模型状态',
        row('模型版本',d.version||'—')+row('算法',d.algorithm||'—')
        +row('AUC',d.auc==null?'—':d.auc)+row('ECE（校准误差）',d.ece==null?'—':d.ece)
        +row('训练样本',num(d.sampleCount)+' 条')+row('训练时间',d.trainedAt||'—')
        +row('样本来源',num(d.realSamples)+' 条真实反馈 + '+num(d.derivedSamples)+' 条 GTFS 派生')
        +row('评估方式',d.evalMethod||'—')
        +row('运行模式',d.coldStart?'规则基线冷启动':'已启用训练模型')
        +'<div class="note" style="margin-top:10px">'+(d.basisNote?esc(d.basisNote):(d.lastUpdated?esc('最后更新：'+d.lastUpdated):''))+'</div>');
    }catch(e){
      openModal('预测模型状态','<div class="note">模型状态暂不可用（接口可能尚未上线）。</div>');
    }
  }

  /* ---------- C1 出行档案 ---------- */
  const TL_META={
    query:['查询','var(--brand)','var(--brand-soft)','⌕'],
    action:['动作','var(--warn)','var(--warn-bg)','↗'],
    feedback:['反馈','var(--ok)','var(--ok-bg)','✓']
  };
  let TL_ITEMS=[];
  function statBox(label,val,sub){ return '<div class="stat-box"><b>'+esc(val)+'</b><span>'+esc(label)+'</span>'+(sub?('<i>'+esc(sub)+'</i>'):'')+'</div>'; }
  /** O3 个人准确率与数据飞轮：预测概率 vs 实际赶上率分档对比 */
  function renderPersonalAccuracy(acc){
    if(!acc) return '';
    const buckets=acc.buckets||[];
    let rows='<div class="note" style="margin-top:10px">'+(acc.basisNote||'')+'</div>';
    if(buckets.length){
      rows+='<div class="acc-buckets" style="margin-top:8px;display:grid;gap:6px">'
        +buckets.map(b=>'<div class="acc-row" style="display:flex;justify-content:space-between;align-items:center;padding:7px 10px;border-radius:8px;background:var(--line-2);font-size:calc(12.5px * var(--fs-scale))">'
          +'<span>'+esc(b.bucket)+'</span>'
          +'<span>预测 <b>'+num(b.avgPredicted)+'%</b> · 实际 <b>'+num(b.actualRate)+'%</b> ('+num(b.cnt)+'条)</span>'
          +'</div>').join('')
        +'</div>';
    }
    return '<div class="acc-card" style="margin-top:14px;padding:12px 14px;border-radius:12px;border:1px solid var(--line)">'
      +'<div style="font-weight:700;font-size:calc(13.5px * var(--fs-scale))">🎯 我的预测准确率 <span class="badge muted">REAL 本人反馈</span></div>'
      +rows+'</div>';
  }
  async function loadProfileSummary(){
    const box=$('#profileSummary'); if(!box) return;
    try{
      const d=await get('/api/profile/summary?deviceId='+encodeURIComponent(deviceId()),10000);
      if(!d){ scUnavailable(box); return; }
      box.innerHTML='<div class="stat-grid">'
        +statBox('查询次数',num(d.queryCount))
        +statBox('闭环动作',num(d.actionCount))
        +statBox('反馈次数',num(d.feedbackCount))
        +statBox('赶上率',d.caughtRate==null?'—':pct(d.caughtRate,0),d.joinDays!=null?('加入 '+num(d.joinDays)+' 天'):'')
        +'</div>' + renderPersonalAccuracy(d.accuracy);
    }catch(e){ scUnavailable(box,'出行统计暂不可用（接口可能尚未上线）。'); }
  }
  async function loadProfileTimeline(type){
    const box=$('#timelineList'); if(!box) return;
    box.innerHTML='<div class="note">加载中…</div>';
    try{
      const d=await get('/api/profile/timeline?deviceId='+encodeURIComponent(deviceId())+'&limit=50',10000);
      const items=(d&&d.items)||[];
      TL_ITEMS=items.slice().sort((a,b)=>String(b.time||'').localeCompare(String(a.time||'')));
      SCD.tf=type||'all'; fillTimelineFilters(); renderTimeline();
    }catch(e){ scUnavailable(box,'出行时间线暂不可用（接口可能尚未上线）。'); }
  }
  /** C1 筛选选项：从真实记录里提取日期与线路 */
  function fillTimelineFilters(){
    const ds=$('#tlDateFilter'), ls=$('#tlLineFilter'); if(!ds||!ls) return;
    const dates=[...new Set(TL_ITEMS.map(x=>String(x.time||'').slice(0,10)).filter(Boolean))].sort().reverse();
    const lines=[...new Set(TL_ITEMS.map(x=>lineOfTimeline(x)).filter(Boolean))].sort();
    const keepD=ds.value, keepL=ls.value;
    ds.innerHTML='<option value="all">全部日期</option>'+dates.map(d=>'<option value="'+esc(d)+'">'+esc(d)+'</option>').join('');
    ls.innerHTML='<option value="all">全部线路</option>'+lines.map(l=>'<option value="'+esc(l)+'">'+esc(l)+'</option>').join('');
    if(dates.indexOf(keepD)>=0) ds.value=keepD;
    if(lines.indexOf(keepL)>=0) ls.value=keepL;
  }
  function lineOfTimeline(it){
    const s=String(it.detail||'')+' '+String(it.title||'');
    const m=s.match(/(\d{1,2}号线|S3线|[LS]\d{1,2})/); return m?m[1]:'';
  }
  function renderTimeline(){
    const box=$('#timelineList'); if(!box) return;
    const dateVal=($('#tlDateFilter')&&$('#tlDateFilter').value)||'all';
    const lineVal=($('#tlLineFilter')&&$('#tlLineFilter').value)||'all';
    let arr=SCD.tf==='all'?TL_ITEMS.slice():TL_ITEMS.filter(x=>x.type===SCD.tf);
    if(dateVal!=='all') arr=arr.filter(x=>String(x.time||'').slice(0,10)===dateVal);
    if(lineVal!=='all') arr=arr.filter(x=>lineOfTimeline(x)===lineVal);
    if(!arr.length){ box.innerHTML='<div class="note">当前筛选下暂无记录。可重置筛选或查一次车留下足迹。</div>'; return; }
    box.innerHTML=arr.map((it,i)=>{
      const m=TL_META[it.type]||['记录','var(--muted)','var(--bg)','•'];
      return '<div class="tl-row tl-detail-btn" data-tl="'+i+'" role="button" tabindex="0" aria-label="回看 '+esc(it.title||m[0])+' 的详情" style="cursor:pointer">'
        +'<span class="tl-ic" style="color:'+m[1]+';background:'+m[2]+'" aria-hidden="true">'+m[3]+'</span>'
        +'<span class="tl-main"><b>'+esc(it.title||m[0])+'</b><span class="note">'+esc(it.detail||'')+'</span></span>'
        +'<span class="tl-time mono">'+esc(it.time||'')+'</span></div>';
    }).join('');
    $$('#timelineList [data-tl]').forEach(el=>{
      const act=()=>{ const it=arr[+el.dataset.tl]; if(!it) return;
        openModal('行程详情 · '+esc(it.title||'记录'),
          '<div class="note">时间：'+esc(it.time||'—')+'<br/>类型：'+esc(it.type||'—')+'<br/>详情：'+esc(it.detail||'—')+'</div>'
          +(it.refId?'<div class="note">业务编号：<b class="mono">'+esc(it.refId)+'</b></div>':''));
      };
      el.addEventListener('click',act);
      el.addEventListener('keydown',e=>{ if(e.key==='Enter'||e.key===' '){ e.preventDefault(); act(); } });
    });
  }

  /* ---------- C2 常用路线横滑卡片 ---------- */
  function favKey(f){ return (f.from||f.from_station)+'|'+(f.to||f.to_station); }
  function renderQuickFavs(favs){
    const box=$('#quickFavStrip'); if(!box) return;
    const arr=favs||[];
    if(!arr.length){ box.innerHTML='<div class="note">暂无收藏。路线规划结果页可「收藏此路线」。</div>'; return; }
    let pins=[]; try{ pins=JSON.parse(localStorage.getItem(SCD.pinKey)||'[]'); }catch(e){}
    let order=[]; try{ order=JSON.parse(localStorage.getItem(SCD.orderKey)||'[]'); }catch(e){}
    const sorted=arr.slice().sort((a,b)=>{
      const pa=pins.indexOf(favKey(a)), pb=pins.indexOf(favKey(b));
      if(pa>=0||pb>=0) return (pa<0?999:pa)-(pb<0?999:pb);  // 置顶优先
      const oa=order.indexOf(favKey(a)), ob=order.indexOf(favKey(b));
      if(oa>=0||ob>=0) return (oa<0?999:oa)-(ob<0?999:ob);  // 用户拖拽顺序次之
      return 0;
    });
    box.innerHTML=sorted.map((f,i)=>{
      const k=favKey(f), pinned=pins.indexOf(k)>=0;
      return '<div class="fav-tile" role="listitem" draggable="true" data-favkey="'+esc(k)+'" aria-label="可拖拽排序：'+esc(f.from||f.from_station)+' 到 '+esc(f.to||f.to_station)+'">'
        +'<div class="ft-od" role="button" tabindex="0" aria-label="查询 '+esc(f.from||f.from_station)+' 到 '+esc(f.to||f.to_station)+'" data-qf="'+i+'">'+esc(f.from||f.from_station)+'<br/>→ '+esc(f.to||f.to_station)+'</div>'
        +'<div class="ft-ops"><button class="x" data-pin="'+i+'" style="color:'+(pinned?'var(--brand)':'')+'" aria-label="'+(pinned?'取消置顶':'置顶')+'">'+(pinned?'★':'☆')+'</button>'
        +'<button class="x" data-qdel="'+i+'" aria-label="删除收藏">✕</button></div></div>';
    }).join('');
    $$('#quickFavStrip [data-qf]').forEach(el=>{
      const act=()=>{ const f=sorted[+el.dataset.qf]; $('#from').value=f.from||f.from_station; $('#to').value=f.to||f.to_station; updateLastOD(); showView('plan'); setTimeout(search,350); };
      el.addEventListener('click',act);
      el.addEventListener('keydown',e=>{ if(e.key==='Enter'||e.key===' '){ e.preventDefault(); act(); } });
    });
    $$('#quickFavStrip [data-pin]').forEach(b=>b.addEventListener('click',()=>{
      const f=sorted[+b.dataset.pin], k=favKey(f);
      let pins=[]; try{ pins=JSON.parse(localStorage.getItem(SCD.pinKey)||'[]'); }catch(e){}
      pins=pins.filter(x=>x!==k); if(pins.indexOf(k)<0) pins.unshift(k);
      try{ localStorage.setItem(SCD.pinKey,JSON.stringify(pins)); }catch(e){}
      renderQuickFavs(arr); toast('已置顶常用路线');
    }));
    $$('#quickFavStrip [data-qdel]').forEach(b=>b.addEventListener('click',()=>{
      const f=sorted[+b.dataset.qdel]; removeFavorite(f);
      setTimeout(()=>renderQuickFavs(localFavs()),250);
    }));
    // C2 拖拽排序：把用户拖动后的顺序写入本地 order，置顶项仍优先
    let dragKey=null;
    $$('#quickFavStrip .fav-tile').forEach(tile=>{
      tile.addEventListener('dragstart',e=>{ dragKey=tile.dataset.favkey; e.dataTransfer.effectAllowed='move'; });
      tile.addEventListener('dragover',e=>{ e.preventDefault(); e.dataTransfer.dropEffect='move'; });
      tile.addEventListener('drop',e=>{
        e.preventDefault();
        const target=tile.dataset.favkey; if(!dragKey||!target||dragKey===target) return;
        let order=[]; try{ order=JSON.parse(localStorage.getItem(SCD.orderKey)||'[]'); }catch(err){}
        const cur=order.length?order:sorted.map(x=>favKey(x));
        const from=cur.indexOf(dragKey), to=cur.indexOf(target);
        if(from<0||to<0) return;
        cur.splice(from,1); cur.splice(to,0,dragKey);
        try{ localStorage.setItem(SCD.orderKey,JSON.stringify(cur)); }catch(err){}
        renderQuickFavs(arr); toast('已调整常用路线顺序');
      });
      tile.addEventListener('dragend',()=>{ dragKey=null; });
    });
  }

  /* ---------- C3 运营信息 ---------- */
  async function loadOpsInfo(){
    const box=$('#opsInfo'); if(!box) return;
    let weather=null, notices=null, wErr=false, nErr=false;
    try{ weather=await get('/api/weather',10000); }catch(e){ wErr=true; }
    try{ notices=await get('/api/announcements',10000); }catch(e){ nErr=true; }
    const wOk=!!(weather&&weather.text);
    const wHtml='<div class="ops-line"><span class="ops-k">天气</span><span>'+(wOk?esc(weather.text):'<span class="note">'+(wErr?'天气服务暂不可用':'暂无天气数据')+'</span>')+(wOk&&weather.basis?' <span class="badge" style="font-size:calc(10px * var(--fs-scale))">'+esc(weather.basis)+'</span>':'')+'</span></div>'
      +(wOk&&weather.basisNote?('<div class="note" style="margin-top:6px">'+esc(weather.basisNote)+'</div>'):'');
    let nHtml='';
    if(notices&&notices.length){
      const sorted=notices.slice().sort((a,b)=>String(b.date||'').localeCompare(String(a.date||'')));
      nHtml=sorted.slice(0,4).map(n=>'<div class="ops-n"><div>'+esc(n.title||'')+(n.basis==='REAL_LIVE'?' <span class="badge ok" style="font-size:calc(10px * var(--fs-scale))">实时</span>':'')+'</div><span class="note">'+esc(n.date||'')+(n.type?' · '+esc(n.type):'')+'</span></div>').join('')
        +'<button class="btn ghost sm" id="opsMore" style="margin-top:8px">查看全部公告</button>';
    }else{
      nHtml='<div class="note">'+(nErr?'公告服务暂不可用，稍后再试':'暂无最新公告')+'</div>';
    }
    box.innerHTML='<div class="ops-grid"><div>'+wHtml+'</div><div class="ops-n-list">'+nHtml+'</div></div>';
    const more=$('#opsMore'); if(more) more.addEventListener('click',openNotices);
  }

  /* ---------- C3 独立聚合页：天气 + 状态 + 公告 ---------- */
  async function loadDigest(){
    const wBox=$('#digestWeather'), sBox=$('#digestStatus'), nBox=$('#digestNotices');
    if(!wBox||!sBox||!nBox) return;
    let weather=null, notices=null, health=null;
    try{ weather=await get('/api/weather',10000); }catch(e){}
    try{ notices=await get('/api/announcements',10000); }catch(e){}
    try{ health=await get('/api/health',8000); }catch(e){}
    // 天气
    wBox.innerHTML=weather&&weather.text
      ? '<div style="font-size:calc(20px * var(--fs-scale));font-weight:800">'+esc(weather.text)+'</div>'
        +(weather.temperature!=null?'<div class="note">温度 '+esc(weather.temperature)+'℃</div>':'')
        +'<div class="note">'+esc(weather.basisNote||(weather.basis?'来源 '+weather.basis:'实况数据'))+'</div>'
      : '<div class="note">天气暂不可用（接口不可达或降级），可稍后重试。</div>';
    const wt=$('#digestWeatherTime'); if(wt) wt.textContent=weather&&weather.updatedAt?esc(weather.updatedAt):'实时';
    // 状态
    sBox.innerHTML=health&&health.ok
      ? '<div class="alert ok"><div><b>服务在线</b> · '+esc(health.service||'MetroSafePath API')+'</div></div>'
        +'<div class="note">版本 '+esc(health.version||'—')+' · 运行 '+num(health.uptimeSec)+' 秒</div>'
      : '<div class="alert risk"><div><b>服务暂不可用</b>，页面其余功能不受影响。</div></div>';
    // 公告（按日期倒序）
    if(notices&&notices.length){
      const sorted=notices.slice().sort((a,b)=>String(b.date||'').localeCompare(String(a.date||'')));
      nBox.innerHTML=sorted.map(n=>'<div class="ops-n"><div><b>'+esc(n.title||'')+'</b>'
        +(n.basis==='REAL_LIVE'?' <span class="badge ok" style="font-size:calc(10px * var(--fs-scale))">实时</span>':'')+'</div>'
        +'<span class="note">'+esc(n.date||'')+(n.type?' · '+esc(n.type):'')+'</span></div>').join('');
    }else{
      nBox.innerHTML='<div class="note">暂无公告或采集暂不可用（已降级为通用提示）。</div>';
    }
    const basis=$('#digestBasis'); if(basis) basis.textContent=(weather&&weather.basis||'REAL_LIVE')+' / 降级快照';
  }

  /* ---------- D1 偏好设置 ---------- */
  function defaultPrefs(){ return {notify:true,theme:'auto',fontSize:'normal',pace:'normal',defaultFrom:'',defaultTo:'',weights:{safety:0.4,time:0.25,transfer:0.2,crowd:0.15}}; }
  function loadPrefsLocal(){
    let p=null; try{ p=JSON.parse(localStorage.getItem(SCD.prefKey)||'null'); }catch(e){}
    if(!p) return defaultPrefs();
    const d=defaultPrefs();
    return Object.assign({},d,p,{weights:Object.assign({},d.weights,p.weights||{})});
  }
  function savePrefsLocal(p){ try{ localStorage.setItem(SCD.prefKey,JSON.stringify(p)); }catch(e){} }
  function applyFontSize(fs){
    // 只缩放文字：所有 CSS 字号已改为 calc(Npx * var(--fs-scale))，布局尺寸不受影响
    const scale=({small:0.9,normal:1,large:1.15})[fs]||1;
    document.documentElement.style.setProperty('--fs-scale',scale);
    document.documentElement.setAttribute('data-font-size',fs||'normal');
  }
  function restorePrefsLocal(){ applyFontSize(loadPrefsLocal().fontSize); }
  function fillPrefForm(p){
    const n=$('#prefNotify'); if(n) n.checked=!!p.notify;
    const f=$('#prefDefFrom'); if(f) f.value=p.defaultFrom||'';
    const t=$('#prefDefTo'); if(t) t.value=p.defaultTo||'';
    const fs=$('#prefFont'); if(fs) fs.value=p.fontSize||'normal';
    const pace=$('#prefPace'); if(pace) pace.value=p.pace||'normal';
    const w=p.weights||{};
    ['safety','time','transfer','crowd'].forEach(k=>{
      const el=$('#w-'+k), lb=$('#wv-'+k);
      const v=w[k]==null?0.3:Math.max(0,Math.min(1,Number(w[k])));
      if(el) el.value=v; if(lb) lb.textContent=v.toFixed(2);
    });
    applyFontSize(p.fontSize);
  }
  async function loadPreferences(){
    if(!$('#prefSetBody')) return;
    fillPrefForm(loadPrefsLocal());
    try{
      const d=await get('/api/settings/preferences?deviceId='+encodeURIComponent(deviceId()),10000);
      if(d&&typeof d==='object'){
        const base=defaultPrefs();
        const merged=Object.assign({},base,d,{weights:Object.assign({},base.weights,d.weights||{})});
        savePrefsLocal(merged); fillPrefForm(merged);
      }
    }catch(e){ /* 云端不可用：保留本机偏好 */ }
  }
  async function savePreferences(){
    const st=$('#prefSaveState'); if(st) st.textContent='保存中…';
    const p={ deviceId:deviceId(), notify:!!($('#prefNotify')&&$('#prefNotify').checked), theme:'auto',
      fontSize:($('#prefFont')&&$('#prefFont').value)||'normal',
      pace:($('#prefPace')&&$('#prefPace').value)||'normal',
      defaultFrom:($('#prefDefFrom')&&$('#prefDefFrom').value.trim())||'',
      defaultTo:($('#prefDefTo')&&$('#prefDefTo').value.trim())||'', weights:{} };
    ['safety','time','transfer','crowd'].forEach(k=>{ const el=$('#w-'+k); p.weights[k]=el?Number(el.value):0.3; });
    savePrefsLocal(p); applyFontSize(p.fontSize);
    try{
      await putJson('/api/settings/preferences?deviceId='+encodeURIComponent(deviceId()),p,10000);
      if(st) st.textContent='✓ 已保存';
      toast('偏好已保存');
    }catch(e){
      if(st) st.textContent='已保存到本机（云端同步暂不可用）';
      toast('偏好已保存到本机');
    }
  }

  /* ---------- D3 意见反馈 / 系统状态 ---------- */
  async function submitSystemFeedback(){
    const cat=$('#sysFbCat'), content=$('#sysFbContent'), contact=$('#sysFbContact'), st=$('#sysFbState');
    const text=(content&&content.value.trim())||'';
    if(!text){ toast('请填写反馈内容'); return; }
    const btn=$('#sysFbSubmit'); if(btn) btn.disabled=true;
    if(st) st.textContent='提交中…';
    try{
      await postJson('/api/feedback/submit',{deviceId:deviceId(),category:(cat&&cat.value)||'功能建议',content:text,contact:(contact&&contact.value.trim())||''},12000);
      if(st) st.textContent='✓ 已收到，感谢反馈';
      toast('反馈已提交');
      if(content) content.value=''; if(contact) contact.value='';
    }catch(e){
      if(st) st.textContent='提交暂不可用，请稍后重试';
      toast('反馈提交暂不可用');
    }finally{ if(btn) btn.disabled=false; }
  }
  async function loadSystemStatus(){
    const box=$('#sysStatus'); if(!box) return;
    try{
      const d=await get('/api/health',8000);
      const status=(d&&(d.status||d.state||d.health))||'UP';
      const version=(d&&(d.version||d.appVersion||d.buildVersion))||'—';
      box.innerHTML='<div class="fav-row"><span>服务健康</span><span class="badge ok">● '+esc(status)+'</span></div>'
        +'<div class="fav-row"><span>应用版本</span><b>'+esc(version)+'</b></div>'
        +'<div class="note" style="margin-top:6px">接口可达 · 状态来自实时健康检查</div>';
    }catch(e){
      box.innerHTML='<div class="fav-row"><span>服务健康</span><span class="badge risk">● 暂不可用</span></div><div class="note" style="margin-top:6px">健康检查接口暂不可达，页面其余功能不受影响。</div>';
    }
  }

  /* ---------- 汇总刷新 ---------- */
  function refreshMeExtras(){
    loadProfileSummary(); loadProfileTimeline(SCD.tf);
    renderQuickFavs(localFavs());
    loadOpsInfo(); loadPreferences(); loadSystemStatus();
  }
  function initScdFeatures(){
    restorePrefsLocal();
    const ms=$('#modelStatusBtn'); if(ms) ms.addEventListener('click',showModelStatus);
    const tt=$('#timelineToggle'); if(tt) tt.addEventListener('click',()=>{
      const wrap=$('#timelineWrap'); if(!wrap) return;
      const will=wrap.classList.contains('hidden');
      wrap.classList.toggle('hidden',!will);
      tt.textContent=will?'收起时间线':'展开时间线';
      tt.setAttribute('aria-expanded',will?'true':'false');
      if(will) loadProfileTimeline(SCD.tf);
    });
    $$('#timelineFilter .chip').forEach(b=>{
      const act=()=>{
        SCD.tf=b.dataset.t;
        $$('#timelineFilter .chip').forEach(x=>{ const on=x===b; x.classList.toggle('on',on); x.setAttribute('aria-pressed',on?'true':'false'); });
        renderTimeline();
      };
      b.addEventListener('click',act);
      b.addEventListener('keydown',e=>{ if(e.key==='Enter'||e.key===' '){ e.preventDefault(); act(); } });
    });
    // C1 日期/线路筛选 + 重置
    const tdf=$('#tlDateFilter'), tlf=$('#tlLineFilter'), trst=$('#tlResetFilter');
    if(tdf) tdf.addEventListener('change',renderTimeline);
    if(tlf) tlf.addEventListener('change',renderTimeline);
    if(trst) trst.addEventListener('click',()=>{
      if(tdf) tdf.value='all'; if(tlf) tlf.value='all';
      SCD.tf='all';
      $$('#timelineFilter .chip').forEach(x=>{ const on=x.dataset.t==='all'; x.classList.toggle('on',on); x.setAttribute('aria-pressed',on?'true':'false'); });
      renderTimeline(); toast('已重置筛选');
    });
    const ps=$('#prefSaveBtn'); if(ps) ps.addEventListener('click',savePreferences);
    // 字号即时生效：选择后立即应用并写入本地，无需等到点"保存偏好"
    const fontSel=$('#prefFont'); if(fontSel) fontSel.addEventListener('change',()=>{
      const p=loadPrefsLocal(); p.fontSize=fontSel.value||'normal';
      savePrefsLocal(p); applyFontSize(p.fontSize);
      toast('字号已切换为「'+(fontSel.options[fontSel.selectedIndex]?.text||'标准')+'」');
    });
    const pa=$('#prefApplyOD'); if(pa) pa.addEventListener('click',()=>{
      const f=$('#prefDefFrom').value.trim(), t=$('#prefDefTo').value.trim();
      if(!f||!t){ toast('请先设置默认起终点'); return; }
      $('#from').value=f; $('#to').value=t; updateLastOD(); showView('plan'); toast('已带入默认起终点');
    });
    $$('#prefWeights input[type=range], #prefSetBody input[type=range]').forEach(el=>{
      el.addEventListener('input',()=>{ const lb=$('#wv-'+el.dataset.w); if(lb) lb.textContent=Number(el.value).toFixed(2); });
    });
    const sf=$('#sysFbSubmit'); if(sf) sf.addEventListener('click',submitSystemFeedback);
  }
  initScdFeatures();

  boot();
})();
