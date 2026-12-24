/**
 * 智哨小程序 · 页面逻辑 + 真实后端联调测试
 * 用 Node 模拟 wx 环境，真实加载 9 个页面 JS，wx.request 直连 127.0.0.1:3000，
 * 验证每个页面 onLoad 后的数据拉取与字段映射是否正确（不替代微信开发者工具的渲染测试）。
 */
const fs = require('fs');
const path = require('path');
const http = require('http');
const vm = require('vm');

const BASE = 'http://127.0.0.1:3000';
const store = {};
let pageConfig = null;
const errors = [];
const calls = [];

function wxRequest(opt) {
  return new Promise((resolve, reject) => {
    const u = new URL(opt.url);
    const body = opt.data && opt.method !== 'GET' && opt.method !== 'DELETE'
      ? JSON.stringify(opt.data) : null;
    const headers = Object.assign({}, opt.header || {});
    if (body) headers['Content-Length'] = Buffer.byteLength(body);
    const req = http.request({
      hostname: u.hostname, port: u.port, path: u.pathname + u.search,
      method: opt.method || 'GET', headers
    }, res => {
      let raw = '';
      res.on('data', c => raw += c);
      res.on('end', () => {
        let data; try { data = JSON.parse(raw); } catch (e) { data = { raw: raw.slice(0, 200) }; }
        calls.push({ method: opt.method || 'GET', path: u.pathname, http: res.statusCode, code: data.code });
        resolve({ statusCode: res.statusCode, data });
      });
    });
    req.on('error', e => {
      calls.push({ method: opt.method || 'GET', path: u.pathname, http: 0, code: 'ERR' });
      opt.fail && opt.fail({ errMsg: e.message });
      resolve({ statusCode: 0, data: { code: -1, msg: e.message } });
    });
    if (body) req.write(body);
    req.end();
  });
}

const wx = {
  getStorageSync: k => store[k] || '',
  setStorageSync: (k, v) => { store[k] = v; },
  request: opt => { wxRequest(opt).then(r => opt.success && opt.success(r)); },
  showToast: () => {},
  showLoading: () => {},
  hideLoading: () => {},
  stopPullDownRefresh: () => {},
  navigateTo: () => {},
  switchTab: () => {},
  navigateBack: () => {},
  setClipboardData: opt => opt && opt.success && opt.success()
};

const app = { globalData: { version: 'MP-1.0.0', from: '春熙路', to: '犀浦', time: '22:30', stations: [] } };
// require 进来的 utils 模块在主 Node 上下文执行，需挂全局 wx / getApp
global.wx = wx;
global.getApp = () => app;

function loadPage(rel) {
  const file = path.join(__dirname, rel);
  const sandbox = {
    wx, getApp: () => app,
    Page: cfg => { pageConfig = cfg; },
    App: () => {},
    require: p => {
      if (p.startsWith('.')) return require(path.resolve(path.dirname(file), p));
      return require(p);
    },
    module: { exports: {} }, exports: {}, console,
    setTimeout, clearTimeout, Date, Math, Number, String, Object, Array, JSON, Promise, URL, encodeURIComponent, decodeURIComponent, isNaN
  };
  vm.createContext(sandbox);
  vm.runInContext(fs.readFileSync(file, 'utf8'), sandbox, { filename: file });
  return pageConfig;
}

function makePage(cfg) {
  const p = Object.assign({ data: JSON.parse(JSON.stringify(cfg.data || {})) }, cfg);
  p.setData = function (patch, cb) {
    Object.assign(this.data, patch);
    if (typeof cb === 'function') cb();
  };
  return p;
}

const sleep = ms => new Promise(r => setTimeout(r, ms));

async function main() {
  const pages = [
    ['pages/index/index.js', '首页', p => { p.onLoad(); }],
    ['pages/plan/plan.js', '路线规划', p => { p.onLoad({}); p.search(); p.calcFare(); }],
    ['pages/last/last.js', '末班车安全', p => { p.onLoad(); }],
    ['pages/around/around.js', '周边与失物', p => { p.onLoad(); p.loadStation(); }],
    ['pages/me/me.js', '我的', p => { p.onLoad(); p.onShow(); }],
    ['pages/digest/digest.js', '信息聚合', p => { p.onLoad(); }],
    ['pages/chat/chat.js', 'AI 助手', p => { p.onLoad(); p.setData({ q: '春熙路到犀浦末班车几点' }); p.send(); }],
    ['pages/login/login.js', '登录注册', p => { p.setData({ phone: '13900000001', pwd: 'Test@2026', nickname: 'T' }); }],
    ['pages/station/station.js', '站点详情', p => { p.onLoad({ name: encodeURIComponent('春熙路') }); }]
  ];

  const report = [];
  for (const [rel, name, run] of pages) {
    const cfg = loadPage(rel);
    const p = makePage(cfg);
    const before = calls.length;
    try { run(p); } catch (e) { errors.push(name + ' 运行异常: ' + e.message); }
    await sleep(1200); // 等待所有异步请求完成
    const pageCalls = calls.slice(before);
    const okCalls = pageCalls.filter(c => c.code === 0).length;
    const badCalls = pageCalls.filter(c => c.code !== 0);
    report.push({ name, calls: pageCalls.length, ok: okCalls, bad: badCalls,
      errs: errors.filter(e => e.startsWith(name)) });
    console.log(`\n[${name}] 请求 ${pageCalls.length} 次, code=0 共 ${okCalls} 次` +
      (badCalls.length ? ', 非0: ' + JSON.stringify(badCalls) : ''));
    // 打印关键 data 字段是否填充
    const keys = Object.keys(p.data).filter(k =>
      ['pred','bw','ld','fallback','options','fare','official','stInfo','summary','weather','svc','msgs','info','stations','announcements','channels','actions','reminders','favorites','timeline'].includes(k));
    for (const k of keys) {
      const v = p.data[k];
      const desc = Array.isArray(v) ? `数组 ${v.length}` : (v && typeof v === 'object' ? '对象{' + Object.keys(v).slice(0,5).join(',') + '}' : String(v).slice(0,40));
      console.log('   data.' + k + ' = ' + desc);
    }
  }
  console.log('\n================ 汇总 ================');
  console.log('总请求:', calls.length, 'code=0:', calls.filter(c=>c.code===0).length,
    '非0:', calls.filter(c=>c.code!==0).length, 'JS异常:', errors.length);
  fs.writeFileSync(path.join(__dirname, 'test_mp_result.json'),
    JSON.stringify({ generatedAt: new Date().toISOString(), summary: report, calls, errors }, null, 2), 'utf8');
  console.log('明细已写入 test_mp_result.json');
}
main().catch(e => { console.error(e); process.exit(1); });
