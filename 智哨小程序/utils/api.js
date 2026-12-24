/**
 * 智哨出行 · 统一请求封装
 * 复用现有 Spring Boot 后端全部 /api 接口，返回统一 {code,data,msg} 中的 data。
 */
const { BASE_URL } = require('./config.js');

function deviceId() {
  let id = '';
  try { id = wx.getStorageSync('zhishao.deviceId') || ''; } catch (e) {}
  if (!id) {
    id = 'mp-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 8);
    try { wx.setStorageSync('zhishao.deviceId', id); } catch (e) {}
  }
  return id;
}

function token() {
  try { return wx.getStorageSync('zhishao.token') || ''; } catch (e) { return ''; }
}
function setToken(t) {
  try { wx.setStorageSync('zhishao.token', t || ''); } catch (e) {}
}
function userInfo() {
  try { return wx.getStorageSync('zhishao.user') || null; } catch (e) { return null; }
}
function setUserInfo(u) {
  try { wx.setStorageSync('zhishao.user', u || null); } catch (e) {}
}

/**
 * 统一请求
 * @param {string} method GET / POST / PUT / DELETE
 * @param {string} path   以 /api 开头
 * @param {object} params GET 查询参数或 POST/PUT body（对象）
 * @returns {Promise<any>} 成功 resolve(data)，失败 reject(Error)
 */
function request(method, path, params = {}) {
  return new Promise((resolve, reject) => {
    let url = BASE_URL + path;
    const header = { 'Content-Type': 'application/json' };
    const tk = token();
    if (tk) header['X-Auth-Token'] = tk;

    let data = undefined;
    if (method === 'GET' || method === 'DELETE') {
      const qs = Object.keys(params)
        .filter(k => params[k] !== undefined && params[k] !== null && params[k] !== '')
        .map(k => encodeURIComponent(k) + '=' + encodeURIComponent(params[k]))
        .join('&');
      if (qs) url += (url.indexOf('?') >= 0 ? '&' : '?') + qs;
    } else {
      data = params;
    }

    wx.request({
      url, method, data, header, timeout: 20000,
      success(res) {
        const body = res.data;
        if (res.statusCode >= 200 && res.statusCode < 300 && body && body.code === 0) {
          resolve(body.data);
        } else {
          const msg = (body && body.msg) || ('请求失败（HTTP ' + res.statusCode + '）');
          reject(new Error(msg));
        }
      },
      fail(err) {
        reject(new Error('无法连接后端，请检查 BASE_URL 与网络：' + (err.errMsg || '')));
      }
    });
  });
}

const get = (path, params) => request('GET', path, params);
const post = (path, body) => request('POST', path, body);
const put = (path, body) => request('PUT', path, body);
const del = (path, params) => request('DELETE', path, params);

/**
 * 以 query 参数发起 POST —— 专用于后端 @RequestParam 的 POST 接口
 * （如 /api/account/login、/api/user/reminders、/api/lf/join、/api/lf/message 等）
 */
function postQ(path, params = {}) {
  return new Promise((resolve, reject) => {
    let url = BASE_URL + path;
    const qs = Object.keys(params)
      .filter(k => params[k] !== undefined && params[k] !== null && params[k] !== '')
      .map(k => encodeURIComponent(k) + '=' + encodeURIComponent(params[k]))
      .join('&');
    if (qs) url += (url.indexOf('?') >= 0 ? '&' : '?') + qs;
    const header = {};
    const tk = token();
    if (tk) header['X-Auth-Token'] = tk;
    wx.request({
      url, method: 'POST', header, timeout: 20000,
      success(res) {
        const body = res.data;
        if (res.statusCode >= 200 && res.statusCode < 300 && body && body.code === 0) resolve(body.data);
        else reject(new Error((body && body.msg) || ('请求失败（HTTP ' + res.statusCode + '）')));
      },
      fail(err) { reject(new Error('无法连接后端：' + (err.errMsg || ''))); }
    });
  });
}

/** 站名自动补全：从 /api/stops 取全部站名，供 picker 使用 */
let _stationsCache = null;
async function stationNames() {
  if (_stationsCache && _stationsCache.length) return _stationsCache;
  const d = await get('/api/stops');
  const names = (d.stations || []).map(s => s.name).filter(Boolean);
  names.sort((a, b) => a.localeCompare(b, 'zh-Hans-CN'));
  _stationsCache = names;
  return names;
}

/** 模糊匹配站名（兼容「春熙路地铁站」等口语输入） */
function normalizeStation(input, names) {
  const s = String(input || '').trim().replace(/地铁站?$/, '').replace(/站$/, '');
  if (!s) return '';
  if (names.indexOf(s) >= 0) return s;
  const hit = names.find(n => n.indexOf(s) >= 0 || s.indexOf(n) >= 0);
  return hit || s;
}

module.exports = {
  BASE_URL, deviceId, token, setToken, userInfo, setUserInfo,
  request, get, post, postQ, put, del, stationNames, normalizeStation
};
