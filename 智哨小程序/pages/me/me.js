const api = require('../../utils/api.js');
const util = require('../../utils/util.js');
const app = getApp();

Page({
  data: {
    user: null, stations: [], summary: null, caughtRate: '—',
    reminders: [], favorites: [], timeline: [], prefs: { notify: true },
    remFrom: '', remTo: '', leaveTime: '23:00', fromIdx: 0, toIdx: 0,
    remindStatus: '', fbText: ''
  },
  onLoad() {
    api.stationNames().then(list => {
      this.setData({ stations: list, remFrom: app.globalData.from, remTo: app.globalData.to }, () => this.syncIdx());
    }).catch(() => {});
    this.setData({ user: api.userInfo() });
  },
  onShow() {
    this.setData({ user: api.userInfo() });
    this.loadAll();
  },
  syncIdx() {
    const s = this.data.stations;
    this.setData({ fromIdx: Math.max(0, s.indexOf(this.data.remFrom)), toIdx: Math.max(0, s.indexOf(this.data.remTo)) });
  },
  onFrom(e) { this.setData({ remFrom: this.data.stations[e.detail.value] }); },
  onTo(e) { this.setData({ remTo: this.data.stations[e.detail.value] }); },
  onLeaveTime(e) { this.setData({ leaveTime: e.detail.value }); },
  loadAll() {
    const dev = api.deviceId();
    api.get('/api/profile/summary', { deviceId: dev }).then(d => {
      this.setData({ summary: d, caughtRate: d.caughtRate == null ? '—' : util.pct(d.caughtRate, 0) });
    }).catch(() => {});
    api.get('/api/user/reminders', { deviceId: dev }).then(d => this.setData({ reminders: d || [] })).catch(() => {});
    api.get('/api/user/favorites', { deviceId: dev }).then(d => this.setData({ favorites: d || [] })).catch(() => {});
    api.get('/api/profile/timeline', { deviceId: dev, limit: 20 }).then(d => this.setData({ timeline: (d && d.items) || [] })).catch(() => {});
    api.get('/api/settings/preferences', { deviceId: dev }).then(d => {
      if (d) this.setData({ prefs: Object.assign({ notify: true }, d) });
    }).catch(() => {});
    api.get('/api/reminders/status', { deviceId: dev }).then(d => {
      this.setData({ remindStatus: d.reachability || '' });
    }).catch(() => {});
  },
  onAuth() {
    if (this.data.user) {
      api.postQ('/api/account/logout').catch(() => {});
      api.setToken(''); api.setUserInfo(null);
      this.setData({ user: null });
      util.toast('已退出');
    } else {
      wx.navigateTo({ url: '/pages/login/login' });
    }
  },
  addReminder() {
    if (!this.data.remFrom || !this.data.remTo) { util.toast('请选择起终点'); return; }
    api.postQ('/api/user/reminders', {
      deviceId: api.deviceId(), from: this.data.remFrom, to: this.data.remTo, leaveTime: this.data.leaveTime
    }).then(() => {
      util.toast('提醒已添加', 'success');
      this.loadAll();
    }).catch(e => util.toast(util.errMsg(e)));
  },
  delReminder(e) {
    const id = e.currentTarget.dataset.id;
    api.del('/api/user/reminders/' + id, { deviceId: api.deviceId() }).then(() => {
      util.toast('已删除'); this.loadAll();
    }).catch(e => util.toast(util.errMsg(e)));
  },
  addCurrentFav() {
    api.postQ('/api/user/favorites', {
      deviceId: api.deviceId(), from: app.globalData.from, to: app.globalData.to
    }).then(() => { util.toast('已收藏', 'success'); this.loadAll(); })
      .catch(e => util.toast(util.errMsg(e)));
  },
  delFav(e) {
    const id = e.currentTarget.dataset.id;
    api.del('/api/user/favorites/' + id, { deviceId: api.deviceId() }).then(() => {
      util.toast('已删除'); this.loadAll();
    }).catch(e => util.toast(util.errMsg(e)));
  },
  useFav(e) {
    app.globalData.from = e.currentTarget.dataset.from;
    app.globalData.to = e.currentTarget.dataset.to;
    wx.switchTab({ url: '/pages/last/last' });
  },
  onNotify(e) {
    const prefs = Object.assign({}, this.data.prefs, { notify: e.detail.value });
    this.setData({ prefs });
    api.put('/api/settings/preferences', Object.assign({ deviceId: api.deviceId() }, prefs)).catch(() => {});
  },
  onFbInput(e) { this.setData({ fbText: e.detail.value }); },
  submitFeedback() {
    const content = (this.data.fbText || '').trim();
    if (!content) { util.toast('请输入意见'); return; }
    api.post('/api/feedback/submit', {
      deviceId: api.deviceId(), category: '功能建议', content
    }).then(() => { this.setData({ fbText: '' }); util.toast('已提交，感谢反馈', 'success'); })
      .catch(e => util.toast(util.errMsg(e)));
  }
});
