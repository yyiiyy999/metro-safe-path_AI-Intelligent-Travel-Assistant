const api = require('../../utils/api.js');
const util = require('../../utils/util.js');
const app = getApp();

Page({
  data: {
    stations: [], from: '', to: '', time: '22:30', fromIdx: 0, toIdx: 0,
    wxChip: '天气查询中…', svcChip: '运营状态查询中…',
    announcements: [], pred: null, predPct: '—', fbState: '',
    askQ: '', askResult: '', askIntent: '', askEngine: ''
  },
  onLoad() {
    const g = app.globalData;
    this.setData({ from: g.from, to: g.to, time: g.time }, () => this.syncIdx());
    this.loadStations();
    this.loadWeather();
    this.loadAnnouncements();
    this.loadPredict();
  },
  onShow() {
    if (app.globalData.stations.length && !this.data.stations.length) {
      this.setData({ stations: app.globalData.stations }, () => this.syncIdx());
    }
  },
  onPullDownRefresh() {
    this.loadWeather(); this.loadAnnouncements(); this.loadPredict();
    wx.stopPullDownRefresh();
  },
  syncIdx() {
    const s = this.data.stations;
    const fi = s.indexOf(this.data.from), ti = s.indexOf(this.data.to);
    this.setData({ fromIdx: fi >= 0 ? fi : 0, toIdx: ti >= 0 ? ti : 0 });
  },
  loadStations() {
    api.stationNames().then(list => {
      this.setData({ stations: list }, () => this.syncIdx());
      app.globalData.stations = list;
    }).catch(() => {});
  },
  loadWeather() {
    api.get('/api/weather').then(d => {
      this.setData({ wxChip: (d.city || '成都') + ' · ' + (d.text || '天气未知') });
    }).catch(() => this.setData({ wxChip: '天气暂不可用' }));
    api.get('/api/service/status').then(d => {
      this.setData({ svcChip: d.chip || '末班车服务在线' });
    }).catch(() => {});
  },
  loadAnnouncements() {
    api.get('/api/announcements').then(d => {
      this.setData({ announcements: (d || []).slice(0, 5) });
    }).catch(() => {});
  },
  loadPredict() {
    api.post('/api/predict/success-rate', {
      from: this.data.from, to: this.data.to, atTime: this.data.time,
      date: util.today(), deviceId: api.deviceId()
    }).then(d => {
      this.setData({ pred: d, predPct: util.pct(d.probability, 0) });
    }).catch(() => {});
  },
  onFrom(e) { this.setData({ from: this.data.stations[e.detail.value] }); },
  onTo(e) { this.setData({ to: this.data.stations[e.detail.value] }); },
  onTime(e) { this.setData({ time: e.detail.value }); },
  saveOD() {
    app.globalData.from = this.data.from;
    app.globalData.to = this.data.to;
    app.globalData.time = this.data.time;
  },
  goLast() { this.saveOD(); wx.navigateTo({ url: '/pages/last/last' }); },
  goPlan() { this.saveOD(); wx.switchTab({ url: '/pages/plan/plan' }); },
  goFare() { this.saveOD(); wx.navigateTo({ url: '/pages/plan/plan?tab=fare' }); },
  goStation() { wx.navigateTo({ url: '/pages/station/station?name=' + encodeURIComponent(this.data.from) }); },
  goDigest() { wx.navigateTo({ url: '/pages/digest/digest' }); },
  goAround() { wx.switchTab({ url: '/pages/around/around' }); },
  goMe() { wx.switchTab({ url: '/pages/me/me' }); },
  goChat() { wx.navigateTo({ url: '/pages/chat/chat' }); },
  onAskInput(e) { this.setData({ askQ: e.detail.value }); },
  doAsk() {
    const q = (this.data.askQ || '').trim();
    if (!q) { util.toast('请输入问题'); return; }
    api.get('/api/ai/chat', { q, from: this.data.from, to: this.data.to, date: util.today(), sid: 'mp-' + api.deviceId() })
      .then(d => {
        const answer = d.answer || d.text || (d.data && d.data.answer) || JSON.stringify(d).slice(0, 300);
        this.setData({
          askResult: String(answer).slice(0, 500),
          askIntent: (d.intent && d.intent.kind) || '—',
          askEngine: d.engine || '本地规则解析'
        });
      }).catch(e => util.toast(util.errMsg(e)));
  },
  feedback(e) {
    const result = e.currentTarget.dataset.result;
    api.post('/api/feedback', {
      deviceId: api.deviceId(), from: this.data.from, to: this.data.to,
      result, reason: '微信小程序回填', date: util.today()
    }).then(() => {
      this.setData({ fbState: '已记录「' + (result === 'caught' ? '赶上了' : '没赶上') + '」，将用于模型校准' });
      util.toast('感谢反馈', 'success');
    }).catch(err => util.toast(util.errMsg(err)));
  }
});
