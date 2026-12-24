/** 通用工具 */
function pad(n) { return n < 10 ? '0' + n : '' + n; }
function today() {
  const d = new Date();
  return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate());
}
function nowTime() {
  const d = new Date();
  return pad(d.getHours()) + ':' + pad(d.getMinutes());
}
function pct(x, digits = 0) {
  if (x === null || x === undefined || isNaN(Number(x))) return '—';
  return (Number(x) * (Number(x) <= 1 ? 100 : 1)).toFixed(digits) + '%';
}
function errMsg(e) {
  return (e && e.message) || '操作失败，请稍后重试';
}
function basisTag(basis) {
  const map = {
    REAL: '实况', REAL_LIVE: '官网实时', DERIVED: '时刻表派生',
    SIMULATED: '模拟', ESTIMATED: '估算', NONE: '—'
  };
  return map[basis] || basis || '—';
}
function toast(title, icon = 'none') {
  wx.showToast({ title: String(title || '').slice(0, 30), icon, duration: 1800 });
}
module.exports = { pad, today, nowTime, pct, errMsg, basisTag, toast };
